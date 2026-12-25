package `is`.xyz.mpv

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch

import android.net.Uri
import com.potato.player.BuildConfig
import `is`.xyz.mpv.feature.room.PlaybackStateEntity
import `is`.xyz.mpv.feature.room.PlaybackStateRepository
import `is`.xyz.mpv.state.VideoDisplayMode
import `is`.xyz.mpv.state.VideoDisplayState
import `is`.xyz.mpv.state.VideoTransform
import `is`.xyz.mpv.ui.UriUtils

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

private data class SubAndLangPrefs(
    val status: EngineStatus,
    val fontSize: Int,
    val pos: Int,
    val audioLang: String?,
    val subLang: String?,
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

private data class LangTrackRestoreTuple(
    val status: EngineStatus,
    val lang: String?,
    val trackState: TrackState,
    val restoreState: PlaybackRestoreState,
)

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

    internal val eventHandler = EngineEventHandler()

    // -- engine is public so PlayScreen can hand it to MpvSurfaceView -------
    // MpvEngine owns pending-file management and coordinates engine/surface readiness.
    // PlayerViewModel delegates playback requests directly to MpvEngine instead of implementing
    // a second pending-file queue.
    // Threading contract: Engine lifecycle, playback, and surface operations must execute on
    // the same designated thread (currently the Android main thread / viewModelScope).
    val engine: MpvEngine = MpvEngine(appContext, eventHandler)

    val playbackEnded: SharedFlow<Unit> = engine.playbackEnded

    val trackState: StateFlow<TrackState> = eventHandler.trackState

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
    private var lastPositionSavedAtMs: Long = 0L
    private var lastSavedPositionSec: Double? = null
    internal var nowMsProvider: () -> Long = { System.currentTimeMillis() }

    val uiState: StateFlow<PlayerUiState> = combine(
        _explicitFileName,
        engine.status,
        eventHandler.trackState,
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

    val playbackProgress: StateFlow<PlaybackProgress> = eventHandler.playbackProgress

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
        eventHandler.videoGeometry,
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
            combine(engine.status, _videoDisplayState, eventHandler.videoGeometry) { status, displayState, geometry ->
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
        // FIX #3: Combine engine.status with committed subtitle and language preferences to re-apply on preference emission when Ready
        scope.launch {
            combine(
                engine.status,
                subFontSize,
                subPos,
                preferredAudioLang,
                preferredSubtitleLang,
            ) { status, fontSize, pos, audioLang, subLang ->
                SubAndLangPrefs(status, fontSize, pos, audioLang, subLang)
            }.collect { (status, fontSize, pos, audioLang, subLang) ->
                if (status is EngineStatus.Ready) {
                    engine.setSubFontSize(fontSize)
                    engine.setSubPos(pos)
                    engine.setAudioLang(audioLang)
                    engine.setSubtitleLang(subLang)
                }
            }
        }
        scope.launch {
            combine(engine.status, preferencesRepository.decoderMode) { status, mode ->
                status to mode
            }.distinctUntilChanged().collect { (status, mode) ->
                if (status is EngineStatus.Ready) {
                    engine.setDecoderMode(mode)
                }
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
                eventHandler.lifecycleState,
                eventHandler.playbackProgress.distinctUntilChanged { old, new ->
                    (old.durationSec > 0.0) == (new.durationSec > 0.0)
                },
            ) { status, restoreState, lifecycle, progress ->
                if (status is EngineStatus.Failed || status is EngineStatus.DestroyFailed) {
                    _isShutterVisible.value = false
                    return@combine null
                }
                if (lifecycle.loadGeneration != activeLoadGeneration) return@combine null
                if (lifecycle.hasEnded || lifecycle.hasRestarted) {
                    _isShutterVisible.value = false
                }
                if (status !is EngineStatus.Ready) return@combine null
                val loaded = restoreState as? PlaybackRestoreState.Loaded ?: return@combine null
                val saved = loaded.saved ?: return@combine null
                if (!shouldRestorePosition(saved.positionSec)) return@combine null
                if (!lifecycle.fileLoaded && progress.durationSec <= 0.0) return@combine null
                loaded.loadId to saved.positionSec
            }.collect { target ->
                val (loadId, savedPositionSec) = target ?: return@collect
                if (appliedPositionOnReadyLoadId != loadId) {
                    appliedPositionOnReadyLoadId = loadId
                    engine.seekToKeyframe(savedPositionSec)
                }
            }
        }
        // Periodically persist playback position (throttled so Room is not written on every tick).
        scope.launch {
            eventHandler.playbackProgress.collect { progress ->
                saveCurrentProgress(throttled = true, durationSec = progress.durationSec)
            }
        }
        // alang/slang/forced reselection are hints to mpv and only work when the
        // file's own track metadata carries a matching language tag — no fallback
        // chain needed, let mpv's own selection (or the match in (B)) handle it.
        scope.launch {
            combine(
                engine.status.distinctUntilChanged { old, new ->
                    (old is EngineStatus.Ready) == (new is EngineStatus.Ready)
                },
                preferredAudioLang,
                eventHandler.trackState.distinctUntilChanged { old, new ->
                    old.audioTracks == new.audioTracks &&
                        old.selectedAudioId == new.selectedAudioId
                },
                _restoreState,
            ) { status, lang, trackState, restoreState ->
                LangTrackRestoreTuple(status, lang, trackState, restoreState)
            }.collect { (status, lang, trackState, restoreState) ->
                if (status !is EngineStatus.Ready) return@collect
                if (restoreState is PlaybackRestoreState.Loading) return@collect
                val savedId = (restoreState as? PlaybackRestoreState.Loaded)?.saved?.audioTrackId
                restoreTrack(
                    savedId = savedId,
                    tracks = trackState.audioTracks,
                    selectedTrackId = trackState.selectedAudioId,
                    preferredLang = lang,
                    restoreState = restoreState,
                    tracker = audioRestore,
                    selectFn = engine::selectAudioTrack,
                )
            }
        }
        scope.launch {
            combine(
                engine.status.distinctUntilChanged { old, new ->
                    (old is EngineStatus.Ready) == (new is EngineStatus.Ready)
                },
                preferredSubtitleLang,
                eventHandler.trackState.distinctUntilChanged { old, new ->
                    old.subtitleTracks == new.subtitleTracks &&
                        old.selectedSubtitleId == new.selectedSubtitleId
                },
                _restoreState,
            ) { status, lang, trackState, restoreState ->
                LangTrackRestoreTuple(status, lang, trackState, restoreState)
            }.collect { (status, lang, trackState, restoreState) ->
                if (status !is EngineStatus.Ready) return@collect
                if (restoreState is PlaybackRestoreState.Loading) return@collect
                val savedId = (restoreState as? PlaybackRestoreState.Loaded)?.saved?.subtitleTrackId
                restoreTrack(
                    savedId = savedId,
                    tracks = trackState.subtitleTracks,
                    selectedTrackId = trackState.selectedSubtitleId,
                    preferredLang = lang,
                    restoreState = restoreState,
                    tracker = subtitleRestore,
                    selectFn = engine::selectSubtitleTrack,
                )
            }
        }
        // FIX #5: Clear isLoadingNewFile when first post-load pause or track-list event arrives
        scope.launch {
            eventHandler.trackState.collect { tracks ->
                if (_isLoadingNewFile.value) {
                    if (tracks.isPaused != null || tracks.audioTracks.isNotEmpty() || tracks.subtitleTracks.isNotEmpty()) {
                        _isLoadingNewFile.value = false
                    }
                }
            }
        }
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
        lastPositionSavedAtMs = nowMsProvider()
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
        activeLoadGeneration = eventHandler.lifecycleState.value.loadGeneration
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
        scope.launch {
            playbackStateRepository.updateSubtitleTrack(path, id)
        }
    }

    fun previewSubFontSize(size: Int) {
        engine.setSubFontSize(size)
    }

    fun commitSubFontSize(size: Int) {
        scope.launch {
            preferencesRepository.setSubFontSize(size)
        }
    }

    fun previewSubPos(pos: Int) {
        engine.setSubPos(pos)
    }

    fun commitSubPos(pos: Int) {
        scope.launch {
            preferencesRepository.setSubPos(pos)
        }
    }

    internal fun commitAudioLang(code: String?) {
        scope.launch {
            preferencesRepository.setPreferredAudioLang(code)
        }
    }

    internal fun commitSubtitleLang(code: String?) {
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
        throttled: Boolean = false,
        durationSec: Double = eventHandler.currentDurationSec,
    ) {
        if (throttled && (!engine.isReady || uiState.value.isPlaying != true)) return
        val restoreState = _restoreState.value as? PlaybackRestoreState.Loaded ?: return
        val path = restoreState.videoPath
        val currentPos = eventHandler.currentPositionSec
        if (currentPos <= 0.0 || currentPos == lastSavedPositionSec) return
        val savedPos = restoreState.saved?.positionSec ?: 0.0
        if (shouldRestorePosition(savedPos)) {
            if (appliedPositionOnReadyLoadId != restoreState.loadId) return
            if (currentPos < 1.0) return
        }
        if (throttled) {
            val nowMs = nowMsProvider()
            if (nowMs - lastPositionSavedAtMs < POSITION_SAVE_INTERVAL_MS) return
            lastPositionSavedAtMs = nowMs
        }
        targetScope.launch {
            playbackStateRepository.updatePosition(path, currentPos)
            lastSavedPositionSec = currentPos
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

        fun factory(appContext: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    PlayerViewModel(appContext.applicationContext) as T
            }
    }
}