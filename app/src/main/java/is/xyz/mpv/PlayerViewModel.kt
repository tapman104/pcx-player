package `is`.xyz.mpv

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import android.net.Uri
import com.potato.player.BuildConfig
import `is`.xyz.mpv.feature.room.PlaybackStateEntity
import `is`.xyz.mpv.feature.room.PlaybackStateRepository
import `is`.xyz.mpv.state.VideoDisplayMode
import `is`.xyz.mpv.state.VideoDisplayState
import `is`.xyz.mpv.state.VideoTransform
import `is`.xyz.mpv.ui.UriUtils
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.UUID

// ---------------------------------------------------------------------------
// UI state
// ---------------------------------------------------------------------------

data class PlayerUiState(
    val isPlaying: Boolean? = null,
    val currentFileName: String? = null,
    val engineStatus: EngineStatus = EngineStatus.NotStarted,
    val trackState: TrackState = TrackState(),
    // FIX #5: Expose isLoadingNewFile in PlayerUiState
    val isLoadingNewFile: Boolean = false,
) {
    val isEngineReady: Boolean get() = engineStatus is EngineStatus.Ready
}

/** Ingredients PlayerActivity needs to resolve + apply orientation. Dumb data only. */
data class OrientationState(
    val mode: OrientationMode = OrientationMode.AUTO_BY_VIDEO,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoRotationDegrees: Int = 0,
    val manualOverride: OrientationMode? = null,
)

private class TrackRestoreTracker {
    // Prevents global language preferences from overriding a manual or per-video track selection.
    @Volatile
    var userSelected: Boolean = false
    // Prevents re-applying the saved track across repeated Ready/state emissions for the same loadId.
    var appliedOnReadyLoadId: Long = -1L
    // Re-applies the saved track once track-list arrives if mpv reset it during file open, without overriding manual picks.
    var confirmedAfterTracksLoadId: Long = -1L
}
private data class EngineDisplayState(
    val isReady: Boolean,
    val displayState: VideoDisplayState,
    val geometry: VideoGeometry = VideoGeometry(),
)

private data class PositionRestoreDecision(
    val hideShutter: Boolean = false,
    val seekTarget: Pair<Long, Double>? = null,
)

private data class TrackRestoreInput(
    val restoreState: PlaybackRestoreState,
    val preferredLang: String?,
    val tracks: List<Track>,
    val selectedTrackId: Int?,
)

private sealed interface PlaybackRestoreState {
    data object Idle : PlaybackRestoreState
    data class Loading(val loadId: Long, val videoPath: String) : PlaybackRestoreState
    data class Loaded(
        val loadId: Long,
        val videoPath: String,
        val saved: PlaybackStateEntity?,
    ) : PlaybackRestoreState
}

private val PlaybackRestoreState.loadIdOrNull: Long?
    get() = when (this) {
        PlaybackRestoreState.Idle -> null
        is PlaybackRestoreState.Loading -> loadId
        is PlaybackRestoreState.Loaded -> loadId
    }

private val PlaybackRestoreState.videoPathOrNull: String?
    get() = when (this) {
        PlaybackRestoreState.Idle -> null
        is PlaybackRestoreState.Loading -> videoPath
        is PlaybackRestoreState.Loaded -> videoPath
    }

internal fun matchesLanguage(trackLang: String?, targetCode: String): Boolean {
    if (trackLang.isNullOrBlank()) return false
    val cleanedTrackLang = trackLang.trim()
    if (cleanedTrackLang.equals(targetCode, ignoreCase = true)) return true
    if (cleanedTrackLang.startsWith("$targetCode-", ignoreCase = true)) return true
    val iso3 = runCatching { java.util.Locale.forLanguageTag(targetCode).isO3Language }.getOrNull()
    if (iso3 != null && cleanedTrackLang.equals(iso3, ignoreCase = true)) return true
    val trackIso2 = runCatching { java.util.Locale.forLanguageTag(cleanedTrackLang).language }.getOrNull()
    if (trackIso2 != null && trackIso2.equals(targetCode, ignoreCase = true)) return true
    return false
}

internal val SUPPORTED_SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt")
private const val EXTERNAL_SUBTITLE_CACHE_DIR = "external_subtitles"

internal sealed interface SubtitleCopyResult {
    data class Success(val file: File, val displayName: String) : SubtitleCopyResult
    data class Error(val message: String, val cause: Throwable? = null) : SubtitleCopyResult
}

internal fun extractSubtitleExtension(fileName: String): String? {
    val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
    val dotIndex = cleanName.lastIndexOf('.')
    if (dotIndex < 0 || dotIndex == cleanName.lastIndex) return null
    return cleanName.substring(dotIndex + 1).lowercase(Locale.ROOT)
}

internal fun isSupportedSubtitleExtension(extension: String?): Boolean {
    return extension != null && extension.lowercase(Locale.ROOT) in SUPPORTED_SUBTITLE_EXTENSIONS
}

internal fun buildSubtitleCacheFileName(
    extension: String,
    uniqueId: String = UUID.randomUUID().toString(),
): String = "sub_${uniqueId}.${extension.lowercase(Locale.ROOT)}"

internal fun isSubtitleFileUsable(file: File): Boolean {
    if (!file.exists() || !file.isFile || !file.canRead() || file.length() <= 0L) {
        return false
    }
    return try {
        file.inputStream().use { input ->
            val buffer = ByteArray(4096)
            val read = input.read(buffer)
            if (read <= 0) return false
            var start = 0
            if (read >= 3 &&
                (buffer[0].toInt() and 0xFF) == 0xEF &&
                (buffer[1].toInt() and 0xFF) == 0xBB &&
                (buffer[2].toInt() and 0xFF) == 0xBF
            ) {
                start = 3
            } else if (read >= 2) {
                val b0 = buffer[0].toInt() and 0xFF
                val b1 = buffer[1].toInt() and 0xFF
                if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) {
                    start = 2
                }
            }
            val hasContentByte = (start until read).any { i ->
                val b = buffer[i].toInt() and 0xFF
                b != 0x00 && b != 0x20 && b != 0x09 && b != 0x0A && b != 0x0D
            }
            hasContentByte || file.length() > read
        }
    } catch (_: Exception) {
        false
    }
}

internal fun copySubtitleStreamToCache(
    inputStream: InputStream,
    cacheRootDir: File,
    displayName: String,
): SubtitleCopyResult {
    val cleanName = displayName.substringAfterLast('/').substringAfterLast('\\').trim()
    val extension = extractSubtitleExtension(cleanName)
    if (!isSupportedSubtitleExtension(extension)) {
        return SubtitleCopyResult.Error("Unsupported subtitle format. Supported: .srt, .ass, .ssa, .vtt")
    }
    val subDir = File(cacheRootDir, EXTERNAL_SUBTITLE_CACHE_DIR)
    if (!subDir.exists() && !subDir.mkdirs() && !subDir.exists()) {
        return SubtitleCopyResult.Error("Failed to prepare subtitle cache directory")
    }
    val targetFile = File(subDir, buildSubtitleCacheFileName(extension!!))
    return try {
        var totalBytes = 0L
        FileOutputStream(targetFile).use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = inputStream.read(buffer)
                if (read == -1) break
                if (read > 0) {
                    output.write(buffer, 0, read)
                    totalBytes += read
                }
            }
            output.flush()
        }
        if (totalBytes <= 0L || !isSubtitleFileUsable(targetFile)) {
            targetFile.delete()
            SubtitleCopyResult.Error("Selected subtitle file is empty or invalid")
        } else {
            SubtitleCopyResult.Success(file = targetFile, displayName = cleanName)
        }
    } catch (e: Exception) {
        targetFile.delete()
        SubtitleCopyResult.Error("Failed to copy subtitle file", cause = e)
    }
}

// ---------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------

class PlayerViewModel(
    private val appContext: Context,
    coroutineScope: CoroutineScope? = null,
    private val preferencesRepository: UserPreferencesRepository = UserPreferencesRepository(appContext),
    private val playbackStateRepository: PlaybackStateRepository = PlaybackStateRepository(appContext),
) : ViewModel() {

    private val scope = coroutineScope ?: viewModelScope

    // -- engine is public so PlayScreen can hand it to MpvSurfaceView -------
    // MpvEngine owns pending-file management and coordinates engine/surface readiness.
    // PlayerViewModel delegates playback requests directly to MpvEngine instead of implementing
    // a second pending-file queue.
    // Threading contract: Engine lifecycle, playback, and surface operations must execute on
    // the same designated thread (currently the Android main thread / viewModelScope).
    val engine: MpvEngine = MpvEngine(appContext)

    private val _subtitleError = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val subtitleError: SharedFlow<String> = _subtitleError.asSharedFlow()

    val playbackEnded: SharedFlow<Unit> = engine.playbackEnded

    val trackState: StateFlow<TrackState> = engine.trackState

    internal var subtitleIoDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val _explicitFileName = MutableStateFlow<String?>(null)

    // Tracks per-file loading UI state between loadFile() and the first post-load mpv event (EngineStatus stays Ready across files).
    private val _isLoadingNewFile = MutableStateFlow(false)
    val isLoadingNewFile: StateFlow<Boolean> = _isLoadingNewFile.asStateFlow()

    // Dedicated visual shutter covering VideoSurface until the current load restarts playback.
    // Separate from isLoadingNewFile so PlayerActivity's keep-screen-on policy is unaffected.
    private val _isShutterVisible = MutableStateFlow(false)
    val isShutterVisible: StateFlow<Boolean> = _isShutterVisible.asStateFlow()

    @Volatile
    private var activeLoadGeneration: Long = -1L

    private val audioRestore = TrackRestoreTracker()
    private val subtitleRestore = TrackRestoreTracker()

    private val _restoreState = MutableStateFlow<PlaybackRestoreState>(PlaybackRestoreState.Idle)
    // Prevents re-seeking to the saved position on subsequent collector emissions for the same loadId.
    private var appliedPositionOnReadyLoadId: Long = -1L
    private var lastSavedPositionSec: Double? = null
    internal var nowMsProvider: () -> Long = { System.currentTimeMillis() }

    val uiState: StateFlow<PlayerUiState> = combine(
        _explicitFileName,
        engine.status,
        engine.trackState,
        _isLoadingNewFile,
    ) { explicitName, status, tracks, loadingNewFile ->
        // Precedence rule: An explicitly-set filename (e.g. from loadFile or loadUri)
        // takes precedence over mpv's reported media-title property.
        // mpv's mediaTitle is used as a fallback when explicitName is null or blank.
        val resolvedFileName = if (!explicitName.isNullOrBlank()) explicitName else tracks.mediaTitle

        PlayerUiState(
            isPlaying = tracks.isPaused?.let { !it },
            currentFileName = resolvedFileName,
            engineStatus = status,
            trackState = tracks,
            isLoadingNewFile = loadingNewFile,
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = PlayerUiState(),
    )

    // FIX #6: Gate logObserver.logMessage behind BuildConfig.DEBUG
    private val logObserver = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (BuildConfig.DEBUG) {
                Log.i("mpv-native", "[$prefix] $text".trimEnd())
            }
            AppLogger.logMpv(prefix, level, text)
        }
    }

    val playbackProgress: StateFlow<PlaybackProgress> = engine.playbackProgress

    private val _videoDisplayState = MutableStateFlow(VideoDisplayState())
    internal val videoDisplayState: StateFlow<VideoDisplayState> = _videoDisplayState.asStateFlow()

    val currentZoom: StateFlow<Float> = _videoDisplayState
        .map { it.transform.zoom }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, _videoDisplayState.value.transform.zoom)

    val displayMode: StateFlow<VideoDisplayMode> = _videoDisplayState
        .map { it.mode }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, _videoDisplayState.value.mode)

    private val _orientationOverride = MutableStateFlow<OrientationMode?>(null)

    /**
     * Combined state for PlayerActivity's orientation collector.
     * ViewModel does NOT resolve policy here — just exposes the raw ingredients.
     * OrientationController (owned by the Activity) does the resolving.
     */
    val orientationState: StateFlow<OrientationState> = combine(
        preferencesRepository.orientationMode,
        engine.videoGeometry,
        _orientationOverride,
    ) { mode, geometry, override ->
        OrientationState(
            mode = mode,
            videoWidth = geometry.width,
            videoHeight = geometry.height,
            videoRotationDegrees = geometry.rotationDegrees,
            manualOverride = override,
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = OrientationState(),
    )

    val subFontSize: StateFlow<Int> = preferencesRepository.subFontSize
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), 55)
    val subPos: StateFlow<Int> = preferencesRepository.subPos
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), 100)
    val preferredAudioLang: StateFlow<String?> = preferencesRepository.preferredAudioLang
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), null)
    val preferredSubtitleLang: StateFlow<String?> = preferencesRepository.preferredSubtitleLang
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), null)
    val decoderMode: StateFlow<DecoderMode> = preferencesRepository.decoderMode
        .stateIn(scope, SharingStarted.WhileSubscribed(5000), DecoderMode.HW_PLUS)

    init {
        AppLogger.i(TAG, "PlayerViewModel initialized")
        MPVLib.addLogObserver(logObserver)
        // Centralized collector applying video transform (zoom/pan) and display mode to MPV whenever the engine becomes Ready
        scope.launch {
            combine(engine.status, _videoDisplayState, engine.videoGeometry) { status, displayState, geometry ->
                EngineDisplayState(
                    isReady = status is EngineStatus.Ready,
                    displayState = displayState,
                    geometry = geometry,
                )
            }
                .distinctUntilChanged()
                .filter { it.isReady }
                .collect { state ->
                    engine.setVideoDisplayState(state.displayState)
                }
        }
        // Resume saved position with fast keyframe seek once initialized, and hide the shutter
        // on the first PLAYBACK_RESTART (or END_FILE/failure) for the current load generation.
        scope.launch {
            combine(
                engine.status.distinctUntilChanged { old, new ->
                    (old is EngineStatus.Ready) == (new is EngineStatus.Ready) &&
                        (old is EngineStatus.Failed) == (new is EngineStatus.Failed) &&
                        (old is EngineStatus.DestroyFailed) == (new is EngineStatus.DestroyFailed)
                },
                _restoreState,
                engine.lifecycleState,
                engine.playbackProgress.distinctUntilChanged { old, new ->
                    (old.durationSec > 0.0) == (new.durationSec > 0.0)
                },
            ) { status, restoreState, lifecycle, progress ->
                if (status is EngineStatus.Failed || status is EngineStatus.DestroyFailed) {
                    return@combine PositionRestoreDecision(hideShutter = true)
                }
                if (lifecycle.loadGeneration != activeLoadGeneration) {
                    return@combine PositionRestoreDecision()
                }
                val hideShutter = lifecycle.hasEnded || lifecycle.hasRestarted
                val loaded = restoreState as? PlaybackRestoreState.Loaded
                val saved = loaded?.saved
                val seekTarget = if (
                    status is EngineStatus.Ready &&
                    loaded != null &&
                    saved != null &&
                    shouldRestorePosition(saved.positionSec) &&
                    (lifecycle.fileLoaded || progress.durationSec > 0.0)
                ) {
                    loaded.loadId to saved.positionSec
                } else {
                    null
                }
                PositionRestoreDecision(hideShutter = hideShutter, seekTarget = seekTarget)
            }.collect { decision ->
                if (decision.hideShutter) {
                    _isShutterVisible.value = false
                }
                val (loadId, savedPositionSec) = decision.seekTarget ?: return@collect
                if (appliedPositionOnReadyLoadId != loadId) {
                    appliedPositionOnReadyLoadId = loadId
                    engine.seekToKeyframe(savedPositionSec)
                }
            }
        }
        // Periodically persist playback position only while ready and playing (zero wakeups when paused).
        scope.launch {
            uiState
                .map { it.isEngineReady && it.isPlaying == true }
                .distinctUntilChanged()
                .collectLatest { isActivelyPlaying ->
                    if (!isActivelyPlaying) return@collectLatest
                    while (true) {
                        delay(POSITION_SAVE_INTERVAL_MS)
                        saveCurrentProgress()
                    }
                }
        }
        // Clear isLoadingNewFile on the first post-load mpv event, even while engine/restore is still loading.
        scope.launch {
            engine.trackState
                .filter { it.isPaused != null || it.audioTracks.isNotEmpty() || it.subtitleTracks.isNotEmpty() }
                .collect {
                    if (_isLoadingNewFile.value) {
                        _isLoadingNewFile.value = false
                    }
                }
        }
        // alang/slang/forced reselection are hints to mpv and only work when the
        // file's own track metadata carries a matching language tag — no fallback
        // chain needed, let mpv's own selection (or the match in (B)) handle it.
        launchTrackRestore(
            preferredLangFlow = preferredAudioLang,
            tracksSelector = { it.audioTracks to it.selectedAudioId },
            savedIdSelector = { it?.audioTrackId },
            tracker = audioRestore,
            selectFn = engine::selectAudioTrack,
        )
        launchTrackRestore(
            preferredLangFlow = preferredSubtitleLang,
            tracksSelector = { it.subtitleTracks to it.selectedSubtitleId },
            savedIdSelector = { it?.subtitleTrackId },
            tracker = subtitleRestore,
            selectFn = engine::selectSubtitleTrack,
        )
        initEngine()
    }

    // Initializes MpvEngine on viewModelScope (Android main thread), fulfilling the single-thread contract.
    private fun initEngine() {
        scope.launch {
            try {
                preferencesRepository.migrateLegacyDecoderModeIfNeeded()
                val profile = preferencesRepository.playbackProfile.first()
                val decoder = preferencesRepository.decoderMode.first()
                val renderer = preferencesRepository.rendererMode.first()
                val fastDecode = preferencesRepository.fastDecode.first()
                val debanding = preferencesRepository.debanding.first()
                engine.initialize(
                    configDir = appContext.filesDir.path,
                    cacheDir  = appContext.cacheDir.path,
                    options   = MpvOptions(
                        hardwareDecoding = decoder,
                        gpuNext = renderer == RendererMode.GPU_NEXT,
                        videoScale = profile.videoScale,
                        videoDownscale = profile.videoDownscale,
                        fastDecode = fastDecode,
                        debanding = if (debanding) Debanding.GPU else Debanding.NONE,
                    ),
                )
                if (engine.isReady) {
                    engine.setSubFontSize(preferencesRepository.subFontSize.first())
                    engine.setSubPos(preferencesRepository.subPos.first())
                    engine.setAudioLang(preferencesRepository.preferredAudioLang.first())
                    engine.setSubtitleLang(preferencesRepository.preferredSubtitleLang.first())
                    Log.i(TAG, "Engine init success with profile: ${profile.name}")
                    AppLogger.i(TAG, "Engine init success with profile: ${profile.name}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Engine init failed", e)
                AppLogger.e(TAG, "Engine init failed: ${e.message}", e)
            }
        }
    }

    // FIX #7: Handle failure in UriUtils resolution without updating state or calling engine
    fun loadUri(uri: Uri) {
        try {
            val displayName = UriUtils.getDisplayName(appContext, uri)
            val playablePath = UriUtils.resolvePlayablePath(appContext, uri)
            loadFile(playablePath, displayName)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve uri: $uri", e)
            AppLogger.e(TAG, "Failed to resolve media URI", e)
        }
    }

    /**
     * Sets file info and delegates playback directly to [MpvEngine.playFile].
     *
     * MpvEngine owns pending-file handling if the engine is not yet Ready or the surface is not yet
     * Attached; PlayerViewModel delegates directly rather than maintaining a second queue.
     * Must be called on the designated main thread.
     */
    // FIX #7: Handle failure in UriUtils resolution without updating state or calling engine
    fun loadFile(path: String, displayName: String? = null) {
        val name = try {
            displayName ?: UriUtils.getDisplayNameFromPath(path)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve display name", e)
            AppLogger.e(TAG, "Failed to resolve media display name", e)
            return
        }
        saveCurrentProgress()
        Log.i(TAG, "loadFile: name=$name")
        AppLogger.i(TAG, "Loading file: $name")
        val loadId = (_restoreState.value.loadIdOrNull ?: 0L) + 1L
        lastSavedPositionSec = null
        _explicitFileName.value = name
        _videoDisplayState.value = VideoDisplayState()
        _orientationOverride.value = null
        // Reset manual-selection guards so automatic language selection applies to the new file.
        subtitleRestore.userSelected = false
        audioRestore.userSelected = false
        // FIX #5: Set isLoadingNewFile true before calling engine.playFile
        _isLoadingNewFile.value = true
        _isShutterVisible.value = true
        _restoreState.value = PlaybackRestoreState.Loading(loadId, path)
        engine.playFile(path)
        activeLoadGeneration = engine.lifecycleState.value.loadGeneration
        scope.launch {
            val saved = playbackStateRepository.getPlaybackState(path)
            // Guard against a stale async Room result overwriting a newer loadFile().
            _restoreState.update { current ->
                if (current is PlaybackRestoreState.Loading && current.loadId == loadId) {
                    PlaybackRestoreState.Loaded(
                        loadId = loadId,
                        videoPath = path,
                        saved = saved,
                    )
                } else {
                    current
                }
            }
        }
    }

    fun currentRawPositionSec(): Double = engine.currentPositionSec

    fun setProgressUiState(controlsVisible: Boolean, isSeekBarDragging: Boolean, isPipMode: Boolean) {
        engine.setHighFrequencyUpdates(!isPipMode && (controlsVisible || isSeekBarDragging))
    }

    fun togglePlayPause() {
        engine.togglePause()
    }

    fun seekTo(positionSec: Double) {
        Log.i(TAG, "seekTo: $positionSec")
        engine.seekTo(positionSec)
    }

    fun seekBy(offsetSec: Double) {
        Log.i(TAG, "seekBy: $offsetSec")
        engine.seekBy(offsetSec)
    }

    fun setSpeed(speed: Double) {
        Log.i(TAG, "setSpeed: $speed")
        engine.setSpeed(speed)
    }

    fun getCurrentSpeed(): Float = engine.getSpeed()?.toFloat() ?: 1f

    fun zoomBy(factor: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        val currentTransform = _videoDisplayState.value.transform
        val nextZoom = (currentTransform.zoom * factor).coerceIn(0.5f, 4f)
        _videoDisplayState.update { state ->
            state.copy(
                transform = state.transform.copy(zoom = nextZoom)
            )
        }
    }

    fun toggleDisplayMode() {
        val nextMode = when (_videoDisplayState.value.mode) {
            VideoDisplayMode.ORIGINAL -> VideoDisplayMode.FULL_SCREEN
            VideoDisplayMode.FULL_SCREEN -> VideoDisplayMode.ORIGINAL
        }
        _videoDisplayState.value = VideoDisplayState(
            transform = VideoTransform(),
            mode = nextMode,
        )
    }

    fun selectAudioTrack(id: Int) {
        audioRestore.userSelected = true
        val restoreState = _restoreState.value
        restoreState.loadIdOrNull?.let { audioRestore.confirmedAfterTracksLoadId = it }
        engine.selectAudioTrack(id)
        val path = restoreState.videoPathOrNull ?: return
        scope.launch {
            playbackStateRepository.updateAudioTrack(path, id)
        }
    }

    fun selectSubtitleTrack(id: Int?) {
        subtitleRestore.userSelected = true
        val restoreState = _restoreState.value
        restoreState.loadIdOrNull?.let { subtitleRestore.confirmedAfterTracksLoadId = it }
        engine.selectSubtitleTrack(id)
        val path = restoreState.videoPathOrNull ?: return
        val selectedTrack = id?.let { targetId ->
            engine.trackState.value.subtitleTracks.firstOrNull { it.id == targetId }
        }
        if (selectedTrack?.isExternal == true) return
        scope.launch {
            playbackStateRepository.updateSubtitleTrack(path, id)
        }
    }

    /**
     * Imports an external subtitle file from a document provider URI into the app-private cache
     * directory off the main thread, validates it, and loads it via mpv's `sub-add ... select`.
     */
    fun addExternalSubtitle(uri: Uri) {
        if (!engine.isReady) {
            AppLogger.w(TAG, "Cannot add external subtitle: engine is not ready")
            _subtitleError.tryEmit("Player is not ready to load subtitles")
            return
        }
        val targetLoadId = _restoreState.value.loadIdOrNull
        val targetGeneration = activeLoadGeneration
        scope.launch {
            val copyResult = withContext(subtitleIoDispatcher) {
                importSubtitleUriToCache(uri)
            }
            when (copyResult) {
                is SubtitleCopyResult.Error -> {
                    Log.w(TAG, copyResult.message, copyResult.cause)
                    AppLogger.w(TAG, copyResult.message, copyResult.cause)
                    _subtitleError.tryEmit(copyResult.message)
                }
                is SubtitleCopyResult.Success -> {
                    val playbackChanged =
                        targetLoadId != _restoreState.value.loadIdOrNull ||
                            targetGeneration != activeLoadGeneration
                    if (playbackChanged || !engine.isReady) {
                        copyResult.file.delete()
                        if (playbackChanged) {
                            AppLogger.i(TAG, "Discarding imported subtitle because playback changed")
                        } else {
                            AppLogger.w(TAG, "Discarding imported subtitle because engine is no longer ready")
                            _subtitleError.tryEmit("Player is not ready to load subtitles")
                        }
                        return@launch
                    }

                    // Prevent automatic language/saved-track restore from overriding the newly added subtitle.
                    val prevUserSelected = subtitleRestore.userSelected
                    val prevConfirmedLoadId = subtitleRestore.confirmedAfterTracksLoadId
                    subtitleRestore.userSelected = true
                    targetLoadId?.let { subtitleRestore.confirmedAfterTracksLoadId = it }

                    val added = engine.addSubtitleTrack(copyResult.file.absolutePath, copyResult.displayName)
                    if (!added) {
                        subtitleRestore.userSelected = prevUserSelected
                        subtitleRestore.confirmedAfterTracksLoadId = prevConfirmedLoadId
                        copyResult.file.delete()
                        Log.e(TAG, "Failed to load external subtitle into mpv")
                        AppLogger.e(TAG, "Failed to load external subtitle into mpv")
                        _subtitleError.tryEmit("Failed to load subtitle file")
                        return@launch
                    }
                    AppLogger.i(TAG, "Added external subtitle: ${copyResult.displayName}")
                }
            }
        }
    }

    private fun importSubtitleUriToCache(uri: Uri): SubtitleCopyResult {
        val displayName = try {
            UriUtils.getDisplayName(appContext, uri)
        } catch (e: SecurityException) {
            return SubtitleCopyResult.Error("Permission denied while reading subtitle file", cause = e)
        } catch (e: Exception) {
            return SubtitleCopyResult.Error("Failed to read subtitle file metadata", cause = e)
        }

        val extension = extractSubtitleExtension(displayName)
        if (!isSupportedSubtitleExtension(extension)) {
            return SubtitleCopyResult.Error("Unsupported subtitle format. Supported: .srt, .ass, .ssa, .vtt")
        }

        val inputStream = try {
            appContext.contentResolver.openInputStream(uri)
        } catch (e: SecurityException) {
            return SubtitleCopyResult.Error("Permission denied while reading subtitle file", cause = e)
        } catch (e: FileNotFoundException) {
            return SubtitleCopyResult.Error("Subtitle file could not be found", cause = e)
        } catch (e: Exception) {
            return SubtitleCopyResult.Error("Failed to open subtitle file", cause = e)
        } ?: return SubtitleCopyResult.Error("Failed to open subtitle file")

        return inputStream.use { stream ->
            copySubtitleStreamToCache(stream, appContext.cacheDir, displayName)
        }
    }

    fun previewSubFontSize(size: Int) {
        engine.setSubFontSize(size)
    }

    fun commitSubFontSize(size: Int) {
        engine.setSubFontSize(size)
        scope.launch {
            preferencesRepository.setSubFontSize(size)
        }
    }

    fun previewSubPos(pos: Int) {
        engine.setSubPos(pos)
    }

    fun commitSubPos(pos: Int) {
        engine.setSubPos(pos)
        scope.launch {
            preferencesRepository.setSubPos(pos)
        }
    }

    internal fun commitAudioLang(code: String?) {
        engine.setAudioLang(code)
        scope.launch {
            preferencesRepository.setPreferredAudioLang(code)
        }
    }

    internal fun commitSubtitleLang(code: String?) {
        engine.setSubtitleLang(code)
        scope.launch {
            preferencesRepository.setPreferredSubtitleLang(code)
        }
    }

    fun setOrientationMode(mode: OrientationMode) {
        scope.launch {
            preferencesRepository.setOrientationMode(mode)
        }
    }

    fun setDecoderMode(mode: DecoderMode) {
        engine.setDecoderMode(mode)
        scope.launch {
            preferencesRepository.setDecoderMode(mode)
        }
    }

    fun toggleOrientationOverride(currentConfigOrientation: () -> Int) {
        if (_orientationOverride.value != null) {
            _orientationOverride.value = null
            return
        }

        _orientationOverride.value =
            if (currentConfigOrientation() ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
            ) {
                OrientationMode.PORTRAIT
            } else {
                OrientationMode.LANDSCAPE
            }
    }

    private fun launchTrackRestore(
        preferredLangFlow: StateFlow<String?>,
        tracksSelector: (TrackState) -> Pair<List<Track>, Int?>,
        savedIdSelector: (PlaybackStateEntity?) -> Int?,
        tracker: TrackRestoreTracker,
        selectFn: (Int) -> Unit,
    ) {
        scope.launch {
            combine(
                engine.status.map { it is EngineStatus.Ready }.distinctUntilChanged(),
                preferredLangFlow,
                engine.trackState.map(tracksSelector).distinctUntilChanged(),
                _restoreState,
            ) { isReady, preferredLang, (tracks, selectedTrackId), restoreState ->
                if (!isReady || restoreState is PlaybackRestoreState.Loading) {
                    null
                } else {
                    TrackRestoreInput(
                        restoreState = restoreState,
                        preferredLang = preferredLang,
                        tracks = tracks,
                        selectedTrackId = selectedTrackId,
                    )
                }
            }
                .distinctUntilChanged()
                .filterNotNull()
                .collect { input ->
                    val saved = (input.restoreState as? PlaybackRestoreState.Loaded)?.saved
                    restoreTrack(
                        savedId = savedIdSelector(saved),
                        tracks = input.tracks,
                        selectedTrackId = input.selectedTrackId,
                        preferredLang = input.preferredLang,
                        restoreState = input.restoreState,
                        tracker = tracker,
                        selectFn = selectFn,
                    )
                }
        }
    }

    private fun shouldRestorePosition(saved: Double): Boolean = saved > 0.0

    private fun restoreTrack(
        savedId: Int?,
        tracks: List<Track>,
        selectedTrackId: Int?,
        preferredLang: String?,
        restoreState: PlaybackRestoreState,
        tracker: TrackRestoreTracker,
        selectFn: (Int) -> Unit,
    ) {
        if (restoreState is PlaybackRestoreState.Loaded && savedId != null) {
            val loadId = restoreState.loadId
            if (tracker.userSelected) return
            if (tracker.appliedOnReadyLoadId != loadId) {
                tracker.appliedOnReadyLoadId = loadId
                if (tracks.isNotEmpty()) {
                    tracker.confirmedAfterTracksLoadId = loadId
                }
                selectFn(savedId)
            } else if (tracker.confirmedAfterTracksLoadId != loadId && tracks.isNotEmpty()) {
                tracker.confirmedAfterTracksLoadId = loadId
                if (tracks.any { it.id == savedId } && selectedTrackId != savedId) {
                    selectFn(savedId)
                }
            }
            return
        }
        if (tracker.userSelected) return
        if (preferredLang != null) {
            val matchingTrack = tracks.firstOrNull { track ->
                matchesLanguage(track.lang, preferredLang)
            }
            if (matchingTrack != null && matchingTrack.id != selectedTrackId) {
                selectFn(matchingTrack.id)
            }
        }
    }

    private fun saveCurrentProgress(
        targetScope: CoroutineScope = scope,
        durationSec: Double = engine.currentDurationSec,
    ) {
        val restoreState = _restoreState.value as? PlaybackRestoreState.Loaded ?: return
        val path = restoreState.videoPath
        val currentPos = engine.currentPositionSec
        if (currentPos <= 0.0) return
        val positionToSave = if (durationSec > 0.0 && currentPos >= durationSec - END_OF_FILE_EPSILON_SEC) {
            0.0
        } else {
            currentPos
        }
        if (positionToSave == lastSavedPositionSec) return
        val savedPos = restoreState.saved?.positionSec ?: 0.0
        if (shouldRestorePosition(savedPos)) {
            if (appliedPositionOnReadyLoadId != restoreState.loadId) return
            // Prevents an early, not-yet-settled near-zero position (reported by mpv right after the restore seek, before playback catches up) from overwriting the real saved progress.
            if (currentPos < 1.0) return
        }
        targetScope.launch {
            playbackStateRepository.updatePosition(path, positionToSave)
            lastSavedPositionSec = positionToSave
        }
    }

    // -- Lifecycle -----------------------------------------------------------

    override fun onCleared() {
        saveCurrentProgress(targetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        super.onCleared()
        Log.d(TAG, "onCleared: destroying engine")
        AppLogger.i(TAG, "PlayerViewModel onCleared: destroying engine")
        MPVLib.removeLogObserver(logObserver)
        engine.destroy()
    }

    // -- Factory -------------------------------------------------------------

    companion object {
        private const val TAG = "PlayerViewModel"
        private const val POSITION_SAVE_INTERVAL_MS = 30_000L
        private const val END_OF_FILE_EPSILON_SEC = 2.0

        fun factory(appContext: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    PlayerViewModel(appContext.applicationContext) as T
            }
    }
}