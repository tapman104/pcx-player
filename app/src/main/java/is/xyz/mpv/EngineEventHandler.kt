package `is`.xyz.mpv

import android.os.SystemClock
import android.util.Log
import com.potato.player.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Snapshot of video geometry, as last reported by mpv.
 * All zero/default until the first file has loaded and reported dimensions.
 */
data class VideoGeometry(
    val width: Int = 0,
    val height: Int = 0,
    val rotationDegrees: Int = 0,
)

data class PlaybackProgress(
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
)

/**
 * Snapshot of mpv playback lifecycle events for the current loaded file.
 * [loadGeneration] increments monotonically on every [reset] so stale events
 * from a previous file can never satisfy the current file's shutter state.
 */
data class PlaybackLifecycleState(
    val loadGeneration: Long = 0L,
    val fileLoaded: Boolean = false,
    val hasRestarted: Boolean = false,
    val hasEnded: Boolean = false,
)

enum class TrackType {
    Audio,
    Subtitle
}

data class Track(
    val id: Int,
    val type: TrackType,
    val lang: String? = null,
    val title: String? = null,
    val isSelected: Boolean = false,
    val isExternal: Boolean = false,
)

data class TrackState(
    val audioTracks: List<Track> = emptyList(),
    val subtitleTracks: List<Track> = emptyList(),
    val selectedAudioId: Int? = null,
    val selectedSubtitleId: Int? = null,
    val isPaused: Boolean? = null,
    val mediaTitle: String? = null,
)

/**
 * Handles raw MPV property-change events for audio and subtitle tracks ("track-list", "aid", "sid"),
 * playback pause and media-title events ("pause", "media-title"), video geometry ("width", "height",
 * "video-rotate"), and playback progress ("time-pos", "duration"), translating them into typed,
 * observable StateFlows.
 *
 * Precedence note on mediaTitle:
 * EngineEventHandler acts solely as an event translation layer for MPV native events and does not
 * track user-chosen filenames or enforce UI display precedence. The precedence rule ("an explicitly-set
 * filename takes priority over mpv's reported media-title property") is preserved and enforced in
 * PlayerViewModel when combining UI-provided file names with this state.
 */
class EngineEventHandler {

    private val _trackState = MutableStateFlow(TrackState())
    val trackState: StateFlow<TrackState> = _trackState.asStateFlow()

    private val _videoGeometry = MutableStateFlow(VideoGeometry())
    val videoGeometry: StateFlow<VideoGeometry> = _videoGeometry.asStateFlow()

    private val _playbackProgress = MutableStateFlow(PlaybackProgress())
    val playbackProgress: StateFlow<PlaybackProgress> = _playbackProgress.asStateFlow()

    private val _lifecycleState = MutableStateFlow(PlaybackLifecycleState())
    val lifecycleState: StateFlow<PlaybackLifecycleState> = _lifecycleState.asStateFlow()

    private val lock = Any()

    var currentGeometry: VideoGeometry = VideoGeometry()
        get() = synchronized(lock) { field }
        private set(value) = synchronized(lock) { field = value }

    var currentPositionSec: Double = 0.0
        get() = synchronized(lock) { field }
        private set(value) = synchronized(lock) { field = value }

    var currentDurationSec: Double = 0.0
        get() = synchronized(lock) { field }
        private set(value) = synchronized(lock) { field = value }

    private var lastEmitMs: Long? = null

    private var isSeeking: Boolean = false

    private var highFrequencyUpdates: Boolean = false

    private var currentLifecycle: PlaybackLifecycleState = PlaybackLifecycleState()

    internal var nowMsProvider: () -> Long = { SystemClock.elapsedRealtime() }

    fun eventProperty(property: String, value: MPVNode) {
        if (property == "track-list") {
            handleTrackListNode(value)
        }
    }

    fun eventProperty(property: String, value: Boolean) {
        if (property == "pause") {
            Log.d(TAG, "Playback pause state updated from mpv: isPaused=$value")
            _trackState.update { it.copy(isPaused = value) }
        }
    }

    fun eventProperty(property: String, value: String) {
        when (property) {
            "aid" -> handleAid(value)
            "sid" -> handleSid(value)
            "media-title" -> {
                _trackState.update { it.copy(mediaTitle = value) }
            }
        }
    }

    fun eventProperty(property: String, value: Long) {
        if (onPropertyLong(property, value)) return
        when (property) {
            "aid" -> handleAid(value.toString())
            "sid" -> handleSid(value.toString())
        }
    }

    fun eventProperty(property: String, value: Double) {
        onPropertyDouble(property, value)
    }

    fun event(eventId: Int) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> onFileLoaded()
            MPVLib.MpvEvent.MPV_EVENT_SEEK -> onSeekStarted()
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                Log.i("SeekTiming", "MPV_EVENT_PLAYBACK_RESTART ts=${SystemClock.elapsedRealtime()}ms")
                onPlaybackRestart()
            }
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> onEndFile()
        }
    }

    /**
     * Feed a geometry-relevant property update in.
     *
     * Returns true if the property was consumed (was a geometry property).
     */
    fun onPropertyLong(property: String, value: Long): Boolean {
        synchronized(lock) {
            val updated = when (property) {
                "width" -> currentGeometry.copy(width = value.toInt())
                "height" -> currentGeometry.copy(height = value.toInt())
                "video-rotate" -> currentGeometry.copy(rotationDegrees = value.toInt())
                else -> return false
            }
            currentGeometry = updated
            _videoGeometry.value = updated
        }
        return true
    }

    /**
     * Feed a progress-relevant property update in.
     *
     * Returns true if the property was consumed.
     */
    fun onPropertyDouble(property: String, value: Double): Boolean {
        synchronized(lock) {
            when (property) {
                "time-pos" -> {
                    currentPositionSec = value
                    if (isSeeking) {
                        return true
                    }
                    val now = nowMsProvider()
                    val prev = lastEmitMs
                    val throttleMs = if (highFrequencyUpdates) {
                        PROGRESS_THROTTLE_MS
                    } else {
                        PROGRESS_THROTTLE_IDLE_MS
                    }
                    if (prev != null && now - prev < throttleMs) {
                        return true
                    }
                    lastEmitMs = now
                }
                "duration" -> {
                    if (value == currentDurationSec) {
                        return true
                    }
                    currentDurationSec = value
                }
                else -> return false
            }
            _playbackProgress.value = PlaybackProgress(currentPositionSec, currentDurationSec)
        }
        return true
    }

    /**
     * Controls how frequently "time-pos" updates are re-published to [playbackProgress].
     *
     * When [enabled] is true (e.g. controls visible or seek bar dragging), updates are throttled
     * to [PROGRESS_THROTTLE_MS]. When false (controls hidden or PiP), updates are throttled to
     * [PROGRESS_THROTTLE_IDLE_MS] to minimize wakeups and recompositions.
     *
     * Transitioning from false to true immediately flushes any stale buffered position (unless
     * a seek is in flight) so newly shown UI does not lag behind playback.
     */
    fun setHighFrequencyUpdates(enabled: Boolean) {
        synchronized(lock) {
            if (highFrequencyUpdates == enabled) return
            highFrequencyUpdates = enabled
            if (enabled && !isSeeking) {
                publishIfStaleLocked()
            }
        }
    }

    private fun onFileLoaded() {
        synchronized(lock) {
            updateLifecycleLocked { it.copy(fileLoaded = true) }
        }
    }

    private fun onSeekStarted() {
        synchronized(lock) {
            isSeeking = true
        }
    }

    private fun onPlaybackRestart() {
        synchronized(lock) {
            isSeeking = false
            lastEmitMs = null
            publishIfStaleLocked()
            updateLifecycleLocked { it.copy(hasRestarted = true) }
        }
    }

    private fun onEndFile() {
        synchronized(lock) {
            isSeeking = false
            publishIfStaleLocked()
            updateLifecycleLocked { it.copy(hasEnded = true) }
        }
    }

    private fun updateLifecycleLocked(transform: (PlaybackLifecycleState) -> PlaybackLifecycleState) {
        val updated = transform(currentLifecycle)
        currentLifecycle = updated
        _lifecycleState.value = updated
    }

    private fun publishIfStaleLocked(): Boolean {
        val current = _playbackProgress.value
        if (current.positionSec == currentPositionSec && current.durationSec == currentDurationSec) {
            return false
        }
        lastEmitMs = nowMsProvider()
        _playbackProgress.value = PlaybackProgress(currentPositionSec, currentDurationSec)
        return true
    }

    /** Reset geometry when a new file starts loading, so stale dims aren't briefly reused. */
    internal fun clearGeometry() {
        synchronized(lock) {
            clearGeometryLocked()
        }
    }

    /** Reset progress when a new file starts loading. */
    internal fun clearProgress() {
        synchronized(lock) {
            clearProgressLocked()
        }
    }

    fun reset() {
        Log.d(TAG, "Resetting track, geometry, and playback state")
        _trackState.value = TrackState()
        synchronized(lock) {
            clearGeometryLocked()
            clearProgressLocked()
            val nextGen = currentLifecycle.loadGeneration + 1L
            val resetLifecycle = PlaybackLifecycleState(loadGeneration = nextGen)
            currentLifecycle = resetLifecycle
            _lifecycleState.value = resetLifecycle
        }
    }

    private fun clearGeometryLocked() {
        val reset = VideoGeometry()
        currentGeometry = reset
        _videoGeometry.value = reset
    }

    private fun clearProgressLocked() {
        currentPositionSec = 0.0
        currentDurationSec = 0.0
        lastEmitMs = null
        isSeeking = false
        _playbackProgress.value = PlaybackProgress()
    }

    fun syncPauseState(isPaused: Boolean) {
        _trackState.update { it.copy(isPaused = isPaused) }
    }

    fun handleTrackListNode(node: MPVNode) {
        val rawTracks = parseTrackList(node)
        val audio = rawTracks.filter { it.type == TrackType.Audio }
        val subs = rawTracks.filter { it.type == TrackType.Subtitle }

        // FIX #6: Gate per-track Log.i loop behind BuildConfig.DEBUG
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "Parsed ${audio.size} audio tracks, ${subs.size} subtitle tracks from track-list node")
            for (track in audio) {
                Log.i(TAG, "  Audio track: id=${track.id}, lang=${track.lang}, title=${track.title}, selected=${track.isSelected}")
            }
            for (track in subs) {
                Log.i(TAG, "  Subtitle track: id=${track.id}, lang=${track.lang}, title=${track.title}, selected=${track.isSelected}")
            }
        }

        _trackState.update { current ->
            val resolvedAudioId = if (current.selectedAudioId != null && audio.any { it.id == current.selectedAudioId }) {
                current.selectedAudioId
            } else {
                audio.firstOrNull { it.isSelected }?.id
            }

            val resolvedSubId = if (current.selectedSubtitleId != null && subs.any { it.id == current.selectedSubtitleId }) {
                current.selectedSubtitleId
            } else {
                subs.firstOrNull { it.isSelected }?.id
            }

            val finalAudio = audio.map { track ->
                track.copy(isSelected = (resolvedAudioId != null && track.id == resolvedAudioId))
            }
            val finalSubs = subs.map { track ->
                track.copy(isSelected = (resolvedSubId != null && track.id == resolvedSubId))
            }

            current.copy(
                audioTracks = finalAudio,
                subtitleTracks = finalSubs,
                selectedAudioId = resolvedAudioId,
                selectedSubtitleId = resolvedSubId,
            )
        }
    }

    private fun handleAid(value: String) {
        handleTrackSelection(TrackType.Audio, value)
    }

    private fun handleSid(value: String) {
        handleTrackSelection(TrackType.Subtitle, value)
    }

    private fun handleTrackSelection(type: TrackType, value: String) {
        val trackId = value.toIntOrNull() // "no" or invalid becomes null
        val label = if (type == TrackType.Audio) "Audio track changed (aid)" else "Subtitle track changed (sid)"
        Log.d(TAG, "$label: raw='$value', resolvedId=$trackId")
        _trackState.update { current ->
            when (type) {
                TrackType.Audio -> current.copy(
                    audioTracks = current.audioTracks.map { it.copy(isSelected = trackId != null && it.id == trackId) },
                    selectedAudioId = trackId,
                )
                TrackType.Subtitle -> current.copy(
                    subtitleTracks = current.subtitleTracks.map { it.copy(isSelected = trackId != null && it.id == trackId) },
                    selectedSubtitleId = trackId,
                )
            }
        }
    }

    companion object {
        private const val TAG = "EngineEventHandler"
        private const val PROGRESS_THROTTLE_MS = 200L
        private const val PROGRESS_THROTTLE_IDLE_MS = 2_000L

        /**
         * Parses the raw "track-list" [MPVNode] into a list of [Track].
         * Filters to audio and subtitle tracks; video or unknown types are ignored.
         */
        fun parseTrackList(node: MPVNode): List<Track> {
            val items: List<MPVNode> = node.asArray()?.toList()
                ?: (0 until node.size()).mapNotNull { node.get(it) }

            return items.mapNotNull { item ->
                val typeStr = item.get("type")?.asString()
                val type = when (typeStr) {
                    "audio" -> TrackType.Audio
                    "sub" -> TrackType.Subtitle
                    else -> return@mapNotNull null
                }

                val id = item.get("id")?.asInt()?.toInt()
                    ?: item.get("id")?.asString()?.toIntOrNull()
                    ?: return@mapNotNull null

                val lang = item.get("lang")?.asString()?.takeIf { it.isNotBlank() }
                val title = item.get("title")?.asString()?.takeIf { it.isNotBlank() }
                val isSelected = item.get("selected")?.asBoolean()
                    ?: (item.get("selected")?.asString() == "yes")
                    ?: false
                val isExternal = item.get("external")?.asBoolean()
                    ?: (item.get("external")?.asString() == "yes")

                Track(
                    id = id,
                    type = type,
                    lang = lang,
                    title = title,
                    isSelected = isSelected,
                    isExternal = isExternal,
                )
            }
        }
    }
}
