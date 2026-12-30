package `is`.xyz.mpv

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineEventHandlerTest {

    private fun createTrackMap(
        id: Long,
        type: String,
        lang: String? = null,
        title: String? = null,
        selected: Boolean = false,
    ): MPVNode.MapNode {
        val map = mutableMapOf<String, MPVNode>(
            "id" to MPVNode.IntNode(id),
            "type" to MPVNode.StringNode(type),
            "selected" to MPVNode.BooleanNode(selected),
        )
        if (lang != null) {
            map["lang"] = MPVNode.StringNode(lang)
        }
        if (title != null) {
            map["title"] = MPVNode.StringNode(title)
        }
        return MPVNode.MapNode(map)
    }

    @Test
    fun testMultitrackParsingAndEventHandling() {
        // Simulates mpv's "track-list" property for test_multitrack.mkv:
        // Stream #0:0 - Video (id: 1)
        // Stream #0:1 - Audio (id: 2, eng, "English Stereo", selected=true)
        // Stream #0:2 - Audio (id: 3, jpn, "Japanese Commentary", selected=false)
        // Stream #0:3 - Subtitle (id: 4, eng, "English Full", selected=true)
        // Stream #0:4 - Subtitle (id: 5, spa, "Spanish Subtitles", selected=false)
        val trackListNode = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "video", title = "H.264 Video", selected = true),
                createTrackMap(id = 2, type = "audio", lang = "eng", title = "English Stereo", selected = true),
                createTrackMap(id = 3, type = "audio", lang = "jpn", title = "Japanese Commentary", selected = false),
                createTrackMap(id = 4, type = "sub", lang = "eng", title = "English Full", selected = true),
                createTrackMap(id = 5, type = "sub", lang = "spa", title = "Spanish Subtitles", selected = false),
            )
        )

        val handler = EngineEventHandler()

        // 1. Send track-list node event
        handler.eventProperty("track-list", trackListNode)
        val state1 = handler.trackState.value

        println("=== TEST LOG: Initial Parsed TrackState ===")
        println("Audio Tracks (${state1.audioTracks.size}):")
        state1.audioTracks.forEach { println("  -> $it") }
        println("Subtitle Tracks (${state1.subtitleTracks.size}):")
        state1.subtitleTracks.forEach { println("  -> $it") }
        println("Selected Audio ID: ${state1.selectedAudioId}")
        println("Selected Subtitle ID: ${state1.selectedSubtitleId}")

        // Assertions for initial parse
        assertEquals(2, state1.audioTracks.size)
        assertEquals(2, state1.subtitleTracks.size)
        assertEquals(2, state1.selectedAudioId)
        assertEquals(4, state1.selectedSubtitleId)

        assertEquals(2, state1.audioTracks[0].id)
        assertEquals(TrackType.Audio, state1.audioTracks[0].type)
        assertEquals("eng", state1.audioTracks[0].lang)
        assertEquals("English Stereo", state1.audioTracks[0].title)
        assertTrue(state1.audioTracks[0].isSelected)

        assertEquals(3, state1.audioTracks[1].id)
        assertEquals(TrackType.Audio, state1.audioTracks[1].type)
        assertEquals("jpn", state1.audioTracks[1].lang)
        assertEquals("Japanese Commentary", state1.audioTracks[1].title)
        assertFalse(state1.audioTracks[1].isSelected)

        assertEquals(4, state1.subtitleTracks[0].id)
        assertEquals(TrackType.Subtitle, state1.subtitleTracks[0].type)
        assertEquals("eng", state1.subtitleTracks[0].lang)
        assertEquals("English Full", state1.subtitleTracks[0].title)
        assertTrue(state1.subtitleTracks[0].isSelected)

        assertEquals(5, state1.subtitleTracks[1].id)
        assertEquals(TrackType.Subtitle, state1.subtitleTracks[1].type)
        assertEquals("spa", state1.subtitleTracks[1].lang)
        assertEquals("Spanish Subtitles", state1.subtitleTracks[1].title)
        assertFalse(state1.subtitleTracks[1].isSelected)

        // 2. Select audio track 3 via aid
        handler.eventProperty("aid", "3")
        val state2 = handler.trackState.value
        println("\n=== TEST LOG: After selecting audio track 3 (aid='3') ===")
        println("Selected Audio ID: ${state2.selectedAudioId}")
        state2.audioTracks.forEach { println("  -> $it") }
        assertEquals(3, state2.selectedAudioId)
        assertFalse(state2.audioTracks[0].isSelected)
        assertTrue(state2.audioTracks[1].isSelected)

        // 3. Turn subtitles off via sid="no"
        handler.eventProperty("sid", "no")
        val state3 = handler.trackState.value
        println("\n=== TEST LOG: After disabling subtitles (sid='no') ===")
        println("Selected Subtitle ID: ${state3.selectedSubtitleId}")
        state3.subtitleTracks.forEach { println("  -> $it") }
        assertNull(state3.selectedSubtitleId)
        assertFalse(state3.subtitleTracks[0].isSelected)
        assertFalse(state3.subtitleTracks[1].isSelected)

        // 4. Select subtitle track 5 via sid="5"
        handler.eventProperty("sid", "5")
        val state4 = handler.trackState.value
        println("\n=== TEST LOG: After selecting subtitle track 5 (sid='5') ===")
        println("Selected Subtitle ID: ${state4.selectedSubtitleId}")
        state4.subtitleTracks.forEach { println("  -> $it") }
        assertEquals(5, state4.selectedSubtitleId)
        assertFalse(state4.subtitleTracks[0].isSelected)
        assertTrue(state4.subtitleTracks[1].isSelected)
    }

    @Test
    fun testPauseAndMediaTitleEventsUpdateHandlerState() {
        val handler = EngineEventHandler()

        // Initially null before any events arrive
        assertNull(handler.trackState.value.isPaused)
        assertNull(handler.trackState.value.mediaTitle)

        // 1. Pause event: true
        handler.eventProperty("pause", true)
        assertEquals(true, handler.trackState.value.isPaused)

        // 2. Pause event: false (playing)
        handler.eventProperty("pause", false)
        assertEquals(false, handler.trackState.value.isPaused)

        // 3. Media-title event
        handler.eventProperty("media-title", "Big Buck Bunny 1080p")
        assertEquals("Big Buck Bunny 1080p", handler.trackState.value.mediaTitle)

        // 4. Reset clears isPaused and mediaTitle
        handler.reset()
        assertNull(handler.trackState.value.isPaused)
        assertNull(handler.trackState.value.mediaTitle)
        assertTrue(handler.trackState.value.audioTracks.isEmpty())
        assertTrue(handler.trackState.value.subtitleTracks.isEmpty())
    }

    @Test
    fun testEmptyAndBlankTracks() {
        val emptyNode = MPVNode.ArrayNode(emptyArray())
        val tracks = EngineEventHandler.parseTrackList(emptyNode)
        assertTrue(tracks.isEmpty())

        val blankStringsTrack = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 10, type = "audio", lang = "", title = "   ", selected = false)
            )
        )
        val parsed = EngineEventHandler.parseTrackList(blankStringsTrack)
        assertEquals(1, parsed.size)
        assertNull(parsed[0].lang)
        assertNull(parsed[0].title)
    }

    @Test
    fun testGeometryAndProgressStateFlowsAndPropertyUpdates() {
        val handler = EngineEventHandler()

        var callbackGeometry: VideoGeometry? = null
        var callbackPos: Double? = null
        var callbackDur: Double? = null

        handler.onVideoGeometryChanged = { callbackGeometry = it }
        handler.onPlaybackProgressChanged = { pos, dur ->
            callbackPos = pos
            callbackDur = dur
        }

        // Test geometry Long property updates
        assertTrue(handler.onPropertyLong("width", 1920L))
        assertEquals(1920, handler.videoGeometry.value.width)
        assertEquals(1920, handler.geometry.value.width)
        assertEquals(1920, callbackGeometry?.width)

        assertTrue(handler.onPropertyLong("height", 1080L))
        assertEquals(1080, handler.videoGeometry.value.height)
        assertEquals(1080, callbackGeometry?.height)

        assertTrue(handler.onPropertyLong("video-rotate", 180L))
        assertEquals(180, handler.videoGeometry.value.rotationDegrees)
        assertEquals(180, callbackGeometry?.rotationDegrees)

        // Unknown Long property is not consumed
        assertFalse(handler.onPropertyLong("unknown-prop", 42L))

        // Test progress Double property updates
        assertTrue(handler.onPropertyDouble("time-pos", 12.5))
        assertEquals(12.5, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(12.5, handler.progress.value.positionSec, 0.001)
        assertEquals(12.5, callbackPos ?: 0.0, 0.001)

        assertTrue(handler.onPropertyDouble("duration", 300.0))
        assertEquals(300.0, handler.playbackProgress.value.durationSec, 0.001)
        assertEquals(300.0, handler.progress.value.durationSec, 0.001)
        assertEquals(300.0, callbackDur ?: 0.0, 0.001)

        // Unknown Double property is not consumed
        assertFalse(handler.onPropertyDouble("unknown-prop", 3.14))
    }

    @Test
    fun testClearGeometryClearProgressAndReset() {
        val handler = EngineEventHandler()

        // Set non-default geometry and progress
        handler.onPropertyLong("width", 1280L)
        handler.onPropertyLong("height", 720L)
        handler.onPropertyDouble("time-pos", 50.0)
        handler.onPropertyDouble("duration", 100.0)

        assertEquals(1280, handler.geometry.value.width)
        assertEquals(50.0, handler.progress.value.positionSec, 0.001)

        // 1. clearGeometry()
        handler.clearGeometry()
        assertEquals(VideoGeometry(), handler.geometry.value)

        // 2. clearProgress()
        handler.clearProgress()
        assertEquals(PlaybackProgress(0.0, 0.0), handler.progress.value)

        // 3. Set state again and test reset() clears all
        handler.onPropertyLong("width", 1920L)
        handler.onPropertyDouble("time-pos", 75.0)
        handler.eventProperty("aid", "1")

        handler.reset()

        assertEquals(VideoGeometry(), handler.geometry.value)
        assertEquals(PlaybackProgress(0.0, 0.0), handler.progress.value)
        assertNull(handler.trackState.value.selectedAudioId)
    }

    private fun runConcurrentRounds(
        rounds: Int,
        vararg tasks: (Int) -> Unit,
        onRoundComplete: (Int) -> Unit,
    ) {
        val workerCount = tasks.size
        val pool = Executors.newFixedThreadPool(workerCount)
        val ready = AtomicInteger(0)
        val roundStart = CyclicBarrier(workerCount + 1)
        val roundEnd = CyclicBarrier(workerCount + 1)
        val workerFailure = AtomicReference<Throwable?>(null)

        try {
            val futures = tasks.map { task ->
                pool.submit {
                    try {
                        for (round in 0 until rounds) {
                            roundStart.await(10, TimeUnit.SECONDS)
                            ready.incrementAndGet()
                            var spins = 0
                            while (ready.get() < workerCount && spins < 10_000) {
                                spins++
                            }
                            task(round)
                            roundEnd.await(10, TimeUnit.SECONDS)
                        }
                    } catch (t: Throwable) {
                        workerFailure.compareAndSet(null, t)
                    }
                }
            }

            for (round in 0 until rounds) {
                ready.set(0)
                roundStart.await(10, TimeUnit.SECONDS)
                roundEnd.await(10, TimeUnit.SECONDS)
                workerFailure.get()?.let { throw it }
                onRoundComplete(round)
            }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun testConcurrentPropertyLongAndClearGeometryKeepStateConsistent() {
        val handler = EngineEventHandler()

        runConcurrentRounds(
            rounds = 3000,
            { round ->
                handler.onPropertyLong("width", (round + 1).toLong())
            },
            { _ ->
                handler.clearGeometry()
            },
        ) { round ->
            assertEquals(
                "Geometry StateFlow diverged from currentGeometry on round $round",
                handler.currentGeometry,
                handler.videoGeometry.value,
            )
        }
    }

    @Test
    fun testConcurrentPropertyDoubleAndClearProgressKeepStateConsistent() {
        val fakeClockMs = AtomicLong(0L)
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeClockMs.addAndGet(200L) }
        }

        runConcurrentRounds(
            rounds = 3000,
            { round ->
                handler.onPropertyDouble("time-pos", (round + 1).toDouble())
            },
            { _ ->
                handler.clearProgress()
            },
        ) { round ->
            val expected = PlaybackProgress(handler.currentPositionSec, handler.currentDurationSec)
            assertEquals(
                "PlaybackProgress StateFlow diverged from internal progress fields on round $round",
                expected,
                handler.playbackProgress.value,
            )
        }
    }

    @Test
    fun testConcurrentPropertyUpdatesKeepStateConsistent() {
        val fakeClockMs = AtomicLong(0L)
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeClockMs.addAndGet(200L) }
        }

        runConcurrentRounds(
            rounds = 3000,
            { round ->
                handler.onPropertyLong("width", (round + 100).toLong())
                handler.onPropertyDouble("time-pos", (round + 1).toDouble())
            },
            { round ->
                handler.onPropertyLong("height", (round + 200).toLong())
                handler.onPropertyDouble("duration", (round + 500).toDouble())
            },
        ) { round ->
            assertEquals(
                "Geometry StateFlow diverged from currentGeometry on round $round",
                handler.currentGeometry,
                handler.videoGeometry.value,
            )
            val expectedProgress = PlaybackProgress(handler.currentPositionSec, handler.currentDurationSec)
            assertEquals(
                "PlaybackProgress StateFlow diverged from internal progress fields on round $round",
                expectedProgress,
                handler.playbackProgress.value,
            )
        }
    }

    @Test
    fun testConcurrentPropertyUpdatesAndResetKeepStateConsistent() {
        val fakeClockMs = AtomicLong(0L)
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeClockMs.addAndGet(200L) }
        }

        runConcurrentRounds(
            rounds = 3000,
            { round ->
                handler.onPropertyLong("width", (round + 1).toLong())
            },
            { round ->
                handler.onPropertyDouble("time-pos", (round + 1).toDouble())
            },
            { _ ->
                handler.reset()
            },
        ) { round ->
            assertEquals(
                "Geometry StateFlow diverged from currentGeometry after reset race on round $round",
                handler.currentGeometry,
                handler.videoGeometry.value,
            )
            val expectedProgress = PlaybackProgress(handler.currentPositionSec, handler.currentDurationSec)
            assertEquals(
                "PlaybackProgress StateFlow diverged from internal progress fields after reset race on round $round",
                expectedProgress,
                handler.playbackProgress.value,
            )
        }
    }

    @Test
    fun testFirstEventAtClockZeroEmitsAndSubsequentEventsInside200msThrottle() {
        var fakeNowMs = 0L
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        // First event at clock time 0 must emit immediately (lastEmitMs == null)
        assertTrue(handler.onPropertyDouble("time-pos", 1.0))
        assertEquals(1.0, handler.currentPositionSec, 0.001)
        assertEquals(listOf(PlaybackProgress(1.0, 0.0)), emissions)

        // Subsequent events inside 200ms update raw currentPositionSec but do not emit
        fakeNowMs = 16L
        assertTrue(handler.onPropertyDouble("time-pos", 1.016))
        assertEquals(1.016, handler.currentPositionSec, 0.001)
        assertEquals(1.0, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(1, emissions.size)

        fakeNowMs = 199L
        assertTrue(handler.onPropertyDouble("time-pos", 1.199))
        assertEquals(1.199, handler.currentPositionSec, 0.001)
        assertEquals(1.0, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(1, emissions.size)

        // At exactly 200ms elapsed, emits latest position
        fakeNowMs = 200L
        assertTrue(handler.onPropertyDouble("time-pos", 1.200))
        assertEquals(1.200, handler.currentPositionSec, 0.001)
        assertEquals(1.200, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(2, emissions.size)
        assertEquals(PlaybackProgress(1.200, 0.0), emissions.last())

        // Subsequent update within 200ms of 200L is throttled again
        fakeNowMs = 350L
        assertTrue(handler.onPropertyDouble("time-pos", 1.350))
        assertEquals(1.350, handler.currentPositionSec, 0.001)
        assertEquals(1.200, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(2, emissions.size)
    }

    @Test
    fun testClearProgressAndResetClearThrottleWindowAtZeroAndNonZeroClock() {
        var fakeNowMs = 0L
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        // Emit at t = 0
        handler.onPropertyDouble("time-pos", 10.0)
        assertEquals(1, emissions.size)

        // clearProgress() at t = 0 resets lastEmitMs = null
        handler.clearProgress()
        assertEquals(PlaybackProgress(0.0, 0.0), handler.playbackProgress.value)
        assertEquals(0.0, handler.currentPositionSec, 0.001)
        assertEquals(2, emissions.size)

        // Next time-pos even at t = 0 (< 200ms) must emit immediately
        handler.onPropertyDouble("time-pos", 0.5)
        assertEquals(0.5, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(0.5, 0.0), emissions.last())

        // Throttle is active again at t = 20
        fakeNowMs = 20L
        handler.onPropertyDouble("time-pos", 1.0)
        assertEquals(0.5, handler.playbackProgress.value.positionSec, 0.001)
        assertEquals(3, emissions.size)

        // reset() at t = 50 resets lastEmitMs = null and clears old file duration/position
        handler.onPropertyDouble("duration", 240.0)
        assertEquals(4, emissions.size)
        fakeNowMs = 50L
        handler.reset()
        assertEquals(PlaybackProgress(0.0, 0.0), handler.playbackProgress.value)
        assertEquals(0.0, handler.currentPositionSec, 0.001)
        assertEquals(0.0, handler.currentDurationSec, 0.001)
        assertEquals(5, emissions.size)

        // Next time-pos at t = 60 (< 200ms) emits immediately without leaking old duration
        fakeNowMs = 60L
        handler.onPropertyDouble("time-pos", 2.0)
        assertEquals(PlaybackProgress(2.0, 0.0), handler.playbackProgress.value)
        assertEquals(6, emissions.size)
        assertEquals(PlaybackProgress(2.0, 0.0), emissions.last())
    }

    @Test
    fun testSeekAndPlaybackCompletionEventsEmitWithoutDuplicates() {
        var fakeNowMs = 1_000L
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        handler.onPropertyDouble("duration", 100.0)
        handler.onPropertyDouble("time-pos", 20.0)
        assertEquals(2, emissions.size)

        // MPV_EVENT_SEEK inside 200ms window sets seeking state without emitting, and suppresses time-pos until restart
        fakeNowMs = 1_050L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        assertEquals(2, emissions.size)

        fakeNowMs = 1_060L
        handler.onPropertyDouble("time-pos", 50.0)
        assertEquals(2, emissions.size)
        assertEquals(50.0, handler.currentPositionSec, 0.001)

        // MPV_EVENT_PLAYBACK_RESTART clears seeking, resets lastEmitMs, and publishes buffered currentPositionSec immediately
        fakeNowMs = 1_070L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(50.0, 100.0), emissions.last())

        // Repeated MPV_EVENT_PLAYBACK_RESTART does not duplicate the already-published position
        fakeNowMs = 1_075L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(3, emissions.size)

        // Following time-pos emits immediately because the repeated PLAYBACK_RESTART at 1_075L reset lastEmitMs = null;
        // subsequent throttled backward jump flushes immediately on the next PLAYBACK_RESTART
        fakeNowMs = 1_080L
        handler.onPropertyDouble("time-pos", 51.0)
        assertEquals(4, emissions.size)
        assertEquals(PlaybackProgress(51.0, 100.0), emissions.last())
        fakeNowMs = 1_090L
        handler.onPropertyDouble("time-pos", 35.0) // throttled backward jump
        assertEquals(4, emissions.size)
        fakeNowMs = 1_100L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(5, emissions.size)
        assertEquals(PlaybackProgress(35.0, 100.0), emissions.last())

        // Subsequent throttled time-pos ticks inside 200ms of publishIfStaleLocked() flush on MPV_EVENT_END_FILE without duplicating
        fakeNowMs = 1_120L
        handler.onPropertyDouble("time-pos", 99.0)
        assertEquals(5, emissions.size)
        assertEquals(PlaybackProgress(35.0, 100.0), emissions.last())
        fakeNowMs = 1_125L
        handler.onPropertyDouble("time-pos", 100.0)
        assertEquals(5, emissions.size)
        fakeNowMs = 1_130L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
        assertEquals(6, emissions.size)
        assertEquals(PlaybackProgress(100.0, 100.0), emissions.last())

        // Duplicate END_FILE does not re-emit
        handler.event(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
        assertEquals(6, emissions.size)
    }

    @Test
    fun testDurationDeduplicatesUnchangedValuesAndEmitsOnChange() {
        var fakeNowMs = 1_000L
        val handler = EngineEventHandler().apply {
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        // Emit initial time-pos at t = 1000
        assertTrue(handler.onPropertyDouble("time-pos", 5.0))
        assertEquals(1, emissions.size)

        // Advance time-pos inside throttle window so currentPositionSec != playbackProgress.positionSec
        fakeNowMs = 1_010L
        assertTrue(handler.onPropertyDouble("time-pos", 5.2))
        assertEquals(5.2, handler.currentPositionSec, 0.001)
        assertEquals(1, emissions.size)

        // Unchanged duration (0.0 == currentDurationSec) must NOT emit even though currentPositionSec changed
        fakeNowMs = 1_020L
        assertTrue(handler.onPropertyDouble("duration", 0.0))
        assertEquals(1, emissions.size)
        assertEquals(PlaybackProgress(5.0, 0.0), handler.playbackProgress.value)

        // Changed duration emits immediately regardless of time-pos throttle window
        fakeNowMs = 1_030L
        assertTrue(handler.onPropertyDouble("duration", 120.0))
        assertEquals(120.0, handler.currentDurationSec, 0.001)
        assertEquals(2, emissions.size)
        assertEquals(PlaybackProgress(5.2, 120.0), handler.playbackProgress.value)

        // Advance time-pos inside throttle window again, then send duplicate duration 120.0
        fakeNowMs = 1_040L
        assertTrue(handler.onPropertyDouble("time-pos", 5.4))
        fakeNowMs = 1_050L
        assertTrue(handler.onPropertyDouble("duration", 120.0))
        assertEquals(2, emissions.size)
        assertEquals(PlaybackProgress(5.2, 120.0), handler.playbackProgress.value)

        // Different duration emits again
        fakeNowMs = 1_060L
        assertTrue(handler.onPropertyDouble("duration", 180.0))
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(5.4, 180.0), handler.playbackProgress.value)
    }

    @Test
    fun testSeekSuppressesProvisionalTimePosUntilPlaybackRestartPublishesBufferedPositionAndResumesThrottle() {
        var fakeNowMs = 1_000L
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        handler.onPropertyDouble("duration", 300.0)
        handler.onPropertyDouble("time-pos", 10.0)
        assertEquals(2, emissions.size)
        assertEquals(PlaybackProgress(10.0, 300.0), handler.playbackProgress.value)

        // Forward seek: MPV_EVENT_SEEK leaves throttle alone and suppresses provisional time-pos
        fakeNowMs = 1_020L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        assertEquals(2, emissions.size)

        // Stale pre-seek and provisional mid-seek time-pos updates are suppressed even past 200ms
        fakeNowMs = 1_030L
        handler.onPropertyDouble("time-pos", 10.05)
        assertEquals(10.05, handler.currentPositionSec, 0.001)
        assertEquals(2, emissions.size)

        fakeNowMs = 1_250L
        handler.onPropertyDouble("time-pos", 11.2)
        assertEquals(11.2, handler.currentPositionSec, 0.001)
        assertEquals(2, emissions.size)
        assertEquals(10.0, handler.playbackProgress.value.positionSec, 0.001)

        // PLAYBACK_RESTART clears isSeeking, resets lastEmitMs, and immediately publishes buffered 11.2
        // (starting a new 200ms throttle window at 1_270L)
        fakeNowMs = 1_270L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(11.2, 300.0), handler.playbackProgress.value)

        // Following time-pos ticks within 200ms of 1_270L are throttled
        fakeNowMs = 1_280L
        handler.onPropertyDouble("time-pos", 120.0)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(11.2, 300.0), handler.playbackProgress.value)

        // Normal 200ms throttle continues until past 1_470L
        fakeNowMs = 1_380L
        handler.onPropertyDouble("time-pos", 120.15)
        assertEquals(120.15, handler.currentPositionSec, 0.001)
        assertEquals(3, emissions.size)
        assertEquals(11.2, handler.playbackProgress.value.positionSec, 0.001)

        fakeNowMs = 1_480L
        handler.onPropertyDouble("time-pos", 120.25)
        assertEquals(4, emissions.size)
        assertEquals(PlaybackProgress(120.25, 300.0), emissions.last())

        // Backward seek inside 200ms window: buffered position is published immediately on PLAYBACK_RESTART
        fakeNowMs = 1_500L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        assertEquals(4, emissions.size)

        fakeNowMs = 1_510L
        handler.onPropertyDouble("time-pos", 120.3) // stale
        assertEquals(120.3, handler.currentPositionSec, 0.001)
        assertEquals(4, emissions.size)

        fakeNowMs = 1_530L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(5, emissions.size)
        assertEquals(120.3, handler.playbackProgress.value.positionSec, 0.001)

        // Time-pos ticks within 200ms of 1_530L are throttled until past 1_730L
        fakeNowMs = 1_540L
        handler.onPropertyDouble("time-pos", 45.0)
        assertEquals(5, emissions.size)
        assertEquals(PlaybackProgress(120.3, 300.0), emissions.last())

        fakeNowMs = 1_640L
        handler.onPropertyDouble("time-pos", 45.1)
        assertEquals(5, emissions.size)
        assertEquals(120.3, handler.playbackProgress.value.positionSec, 0.001)

        fakeNowMs = 1_740L
        handler.onPropertyDouble("time-pos", 45.2)
        assertEquals(6, emissions.size)
        assertEquals(PlaybackProgress(45.2, 300.0), emissions.last())
    }

    @Test
    fun testSeekWhereRealTimePosArrivesAfterPlaybackRestartIsNotThrottled() {
        var fakeNowMs = 1_000L
        val handler = EngineEventHandler().apply {
            setHighFrequencyUpdates(true)
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        handler.onPropertyDouble("duration", 200.0)
        handler.onPropertyDouble("time-pos", 10.0)
        assertEquals(2, emissions.size)

        // Forward seek where PLAYBACK_RESTART arrives before the real time-pos
        fakeNowMs = 1_050L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        fakeNowMs = 1_070L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(2, emissions.size) // unchanged position does not emit duplicate

        // Real post-seek time-pos inside 200ms of 1_000L must NOT be dropped because lastEmitMs was reset
        fakeNowMs = 1_080L
        handler.onPropertyDouble("time-pos", 90.0)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(90.0, 200.0), emissions.last())

        // 200ms throttle resumes after
        fakeNowMs = 1_150L
        handler.onPropertyDouble("time-pos", 90.1)
        assertEquals(3, emissions.size)
        fakeNowMs = 1_280L
        handler.onPropertyDouble("time-pos", 90.2)
        assertEquals(4, emissions.size)
        assertEquals(PlaybackProgress(90.2, 200.0), emissions.last())

        // Backward seek where PLAYBACK_RESTART arrives before the real time-pos
        fakeNowMs = 1_300L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        fakeNowMs = 1_310L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        fakeNowMs = 1_320L
        handler.onPropertyDouble("time-pos", 30.0)
        assertEquals(5, emissions.size)
        assertEquals(PlaybackProgress(30.0, 200.0), emissions.last())

        // 200ms throttle resumes after backward seek
        fakeNowMs = 1_400L
        handler.onPropertyDouble("time-pos", 30.1)
        assertEquals(5, emissions.size)
        fakeNowMs = 1_520L
        handler.onPropertyDouble("time-pos", 30.2)
        assertEquals(6, emissions.size)
        assertEquals(PlaybackProgress(30.2, 200.0), emissions.last())
    }

    @Test
    fun handleAid_and_handleSid_produceIndependentTrackState() {
        val handler = EngineEventHandler()
        val trackListNode = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "audio", lang = "eng", title = "English", selected = true),
                createTrackMap(id = 2, type = "audio", lang = "jpn", title = "Japanese", selected = false),
                createTrackMap(id = 3, type = "sub", lang = "eng", title = "English Sub", selected = true),
                createTrackMap(id = 4, type = "sub", lang = "spa", title = "Spanish Sub", selected = false),
            )
        )

        handler.eventProperty("track-list", trackListNode)
        assertEquals(1, handler.trackState.value.selectedAudioId)
        assertEquals(3, handler.trackState.value.selectedSubtitleId)

        // Updating aid must update audio selection without altering subtitle selection
        handler.eventProperty("aid", "2")
        val afterAid = handler.trackState.value
        assertEquals(2, afterAid.selectedAudioId)
        assertFalse(afterAid.audioTracks[0].isSelected)
        assertTrue(afterAid.audioTracks[1].isSelected)
        assertEquals(3, afterAid.selectedSubtitleId)
        assertTrue(afterAid.subtitleTracks[0].isSelected)
        assertFalse(afterAid.subtitleTracks[1].isSelected)

        // Updating sid must update subtitle selection without altering audio selection
        handler.eventProperty("sid", "4")
        val afterSid = handler.trackState.value
        assertEquals(4, afterSid.selectedSubtitleId)
        assertFalse(afterSid.subtitleTracks[0].isSelected)
        assertTrue(afterSid.subtitleTracks[1].isSelected)
        assertEquals(2, afterSid.selectedAudioId)
        assertFalse(afterSid.audioTracks[0].isSelected)
        assertTrue(afterSid.audioTracks[1].isSelected)

        // Disabling subtitles via sid="no" must preserve selected audio track
        handler.eventProperty("sid", "no")
        val afterSidOff = handler.trackState.value
        assertNull(afterSidOff.selectedSubtitleId)
        assertTrue(afterSidOff.subtitleTracks.none { it.isSelected })
        assertEquals(2, afterSidOff.selectedAudioId)
        assertTrue(afterSidOff.audioTracks[1].isSelected)
    }

    @Test
    fun reset_clearsTrackGeometryAndProgress() {
        val handler = EngineEventHandler()
        val trackListNode = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                createTrackMap(id = 2, type = "sub", lang = "spa", selected = true),
            )
        )

        handler.eventProperty("track-list", trackListNode)
        handler.eventProperty("aid", "1")
        handler.eventProperty("sid", "2")
        handler.eventProperty("pause", false)
        handler.eventProperty("media-title", "Sample Movie")
        handler.eventProperty("width", 1920L)
        handler.eventProperty("height", 1080L)
        handler.eventProperty("video-rotate", 90L)
        handler.eventProperty("duration", 600.0)
        handler.eventProperty("time-pos", 123.4)
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)

        assertFalse(handler.trackState.value.audioTracks.isEmpty())
        assertEquals(1, handler.trackState.value.selectedAudioId)
        assertEquals(2, handler.trackState.value.selectedSubtitleId)
        assertEquals(false, handler.trackState.value.isPaused)
        assertEquals("Sample Movie", handler.trackState.value.mediaTitle)
        assertEquals(VideoGeometry(1920, 1080, 90), handler.videoGeometry.value)
        assertEquals(PlaybackProgress(123.4, 600.0), handler.playbackProgress.value)

        handler.reset()

        assertEquals(TrackState(), handler.trackState.value)
        assertEquals(VideoGeometry(), handler.videoGeometry.value)
        assertEquals(VideoGeometry(), handler.currentGeometry)
        assertEquals(PlaybackProgress(), handler.playbackProgress.value)
        assertEquals(0.0, handler.currentPositionSec, 0.0)
        assertEquals(0.0, handler.currentDurationSec, 0.0)

        // Verify reset() also cleared isSeeking and throttle window so post-reset time-pos emits immediately
        assertTrue(handler.onPropertyDouble("time-pos", 5.0))
        assertEquals(PlaybackProgress(5.0, 0.0), handler.playbackProgress.value)
    }

    @Test
    fun testDefaultIdleModeThrottlesTimePosTo2000ms() {
        var fakeNowMs = 0L
        val handler = EngineEventHandler().apply {
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        // First event emits immediately even with high-frequency updates disabled (default)
        assertTrue(handler.onPropertyDouble("time-pos", 1.0))
        assertEquals(listOf(PlaybackProgress(1.0, 0.0)), emissions)

        // Events inside 2000ms update raw currentPositionSec (for save/restore) but do not emit
        fakeNowMs = 200L
        assertTrue(handler.onPropertyDouble("time-pos", 1.2))
        assertEquals(1.2, handler.currentPositionSec, 0.001)
        assertEquals(1, emissions.size)

        fakeNowMs = 1_000L
        assertTrue(handler.onPropertyDouble("time-pos", 2.0))
        assertEquals(2.0, handler.currentPositionSec, 0.001)
        assertEquals(1, emissions.size)

        fakeNowMs = 1_999L
        assertTrue(handler.onPropertyDouble("time-pos", 2.999))
        assertEquals(2.999, handler.currentPositionSec, 0.001)
        assertEquals(1, emissions.size)

        // At 2000ms elapsed, emits the latest position
        fakeNowMs = 2_000L
        assertTrue(handler.onPropertyDouble("time-pos", 3.0))
        assertEquals(2, emissions.size)
        assertEquals(PlaybackProgress(3.0, 0.0), emissions.last())

        // Subsequent update inside next 2000ms window is throttled again
        fakeNowMs = 2_500L
        assertTrue(handler.onPropertyDouble("time-pos", 3.5))
        assertEquals(3.5, handler.currentPositionSec, 0.001)
        assertEquals(2, emissions.size)
    }

    @Test
    fun testTogglingHighFrequencyFlushesStalePositionAndSwitchesThrottleWindow() {
        var fakeNowMs = 0L
        val handler = EngineEventHandler().apply {
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        // Idle mode: emit at t = 0, buffer update at t = 500
        handler.onPropertyDouble("time-pos", 10.0)
        fakeNowMs = 500L
        handler.onPropertyDouble("time-pos", 10.5)
        assertEquals(1, emissions.size)
        assertEquals(10.0, handler.playbackProgress.value.positionSec, 0.001)

        // Enabling high-frequency mode immediately flushes buffered 10.5 at t = 600
        fakeNowMs = 600L
        handler.setHighFrequencyUpdates(true)
        assertEquals(2, emissions.size)
        assertEquals(PlaybackProgress(10.5, 0.0), emissions.last())

        // Redundant call does not re-emit
        handler.setHighFrequencyUpdates(true)
        assertEquals(2, emissions.size)

        // 200ms throttle now applies
        fakeNowMs = 799L
        handler.onPropertyDouble("time-pos", 10.799)
        assertEquals(2, emissions.size)
        fakeNowMs = 800L
        handler.onPropertyDouble("time-pos", 10.8)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(10.8, 0.0), emissions.last())

        // Disabling high-frequency mode returns to 2000ms throttle
        fakeNowMs = 900L
        handler.setHighFrequencyUpdates(false)
        fakeNowMs = 1_500L
        handler.onPropertyDouble("time-pos", 11.5)
        assertEquals(3, emissions.size)
        fakeNowMs = 2_800L
        handler.onPropertyDouble("time-pos", 12.8)
        assertEquals(4, emissions.size)
        assertEquals(PlaybackProgress(12.8, 0.0), emissions.last())

        // reset() must not clear the UI-driven high-frequency preference
        handler.setHighFrequencyUpdates(true)
        handler.reset()
        fakeNowMs = 3_000L
        handler.onPropertyDouble("time-pos", 1.0)
        fakeNowMs = 3_200L
        handler.onPropertyDouble("time-pos", 1.2)
        assertEquals(PlaybackProgress(1.2, 0.0), handler.playbackProgress.value)
    }

    @Test
    fun testSeekPublishesImmediatelyInIdleModeAndHighFreqToggleRespectsIsSeeking() {
        var fakeNowMs = 1_000L
        val handler = EngineEventHandler().apply {
            nowMsProvider = { fakeNowMs }
        }
        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        handler.onPropertyDouble("duration", 300.0)
        handler.onPropertyDouble("time-pos", 10.0)
        assertEquals(2, emissions.size)

        // Seek while high-frequency updates are disabled
        fakeNowMs = 1_050L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        fakeNowMs = 1_060L
        handler.onPropertyDouble("time-pos", 90.0)
        assertEquals(2, emissions.size)

        // Enabling high-frequency mid-seek must not leak provisional position
        fakeNowMs = 1_065L
        handler.setHighFrequencyUpdates(true)
        assertEquals(2, emissions.size)
        handler.setHighFrequencyUpdates(false)

        // PLAYBACK_RESTART immediately publishes buffered position despite 2000ms idle window
        fakeNowMs = 1_070L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(3, emissions.size)
        assertEquals(PlaybackProgress(90.0, 300.0), emissions.last())

        // Idle 2000ms throttle resumes from PLAYBACK_RESTART timestamp (1_070L)
        fakeNowMs = 1_500L
        handler.onPropertyDouble("time-pos", 90.43)
        assertEquals(3, emissions.size)
        fakeNowMs = 3_070L
        handler.onPropertyDouble("time-pos", 92.0)
        assertEquals(4, emissions.size)
        assertEquals(PlaybackProgress(92.0, 300.0), emissions.last())
    }

    @Test
    fun parseTrackList_parsesExternalFlag() {
        val trackListNode = MPVNode.ArrayNode(
            arrayOf(
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(1L),
                        "type" to MPVNode.StringNode("sub"),
                        "lang" to MPVNode.StringNode("eng"),
                        "title" to MPVNode.StringNode("Embedded"),
                        "selected" to MPVNode.BooleanNode(false),
                    )
                ),
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(2L),
                        "type" to MPVNode.StringNode("sub"),
                        "title" to MPVNode.StringNode("External Bool"),
                        "selected" to MPVNode.BooleanNode(true),
                        "external" to MPVNode.BooleanNode(true),
                    )
                ),
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(3L),
                        "type" to MPVNode.StringNode("sub"),
                        "title" to MPVNode.StringNode("External Yes"),
                        "selected" to MPVNode.BooleanNode(false),
                        "external" to MPVNode.StringNode("yes"),
                    )
                ),
                MPVNode.MapNode(
                    mapOf(
                        "id" to MPVNode.IntNode(4L),
                        "type" to MPVNode.StringNode("sub"),
                        "title" to MPVNode.StringNode("Embedded False"),
                        "selected" to MPVNode.BooleanNode(false),
                        "external" to MPVNode.BooleanNode(false),
                    )
                ),
            )
        )

        val tracks = EngineEventHandler.parseTrackList(trackListNode)
        assertEquals(4, tracks.size)
        assertFalse(tracks[0].isExternal)
        assertTrue(tracks[1].isExternal)
        assertTrue(tracks[2].isExternal)
        assertFalse(tracks[3].isExternal)
    }

    @Test
    fun testSetHighFrequencyUpdatesThrottleWindowsAndFlush() {
        var fakeNowMs = 0L
        val handler = EngineEventHandler().apply {
            nowMsProvider = { fakeNowMs }
        }

        // Default state: idle (2000ms throttle)
        handler.onPropertyDouble("time-pos", 1.0)
        fakeNowMs = 300L
        handler.onPropertyDouble("time-pos", 1.3)
        assertEquals(1.0, handler.playbackProgress.value.positionSec, 0.001)

        // Transition to high-frequency flushes stale 1.3 and uses 200ms throttle
        handler.setHighFrequencyUpdates(true)
        assertEquals(1.3, handler.playbackProgress.value.positionSec, 0.001)
        fakeNowMs = 500L
        handler.onPropertyDouble("time-pos", 1.5)
        assertEquals(1.5, handler.playbackProgress.value.positionSec, 0.001)

        // Staying in high-frequency keeps 200ms throttle
        fakeNowMs = 700L
        handler.onPropertyDouble("time-pos", 1.7)
        assertEquals(1.7, handler.playbackProgress.value.positionSec, 0.001)

        // Transition back to idle (2000ms throttle)
        handler.setHighFrequencyUpdates(false)
        fakeNowMs = 1_200L
        handler.onPropertyDouble("time-pos", 2.2)
        assertEquals(1.7, handler.playbackProgress.value.positionSec, 0.001)
        fakeNowMs = 2_700L
        handler.onPropertyDouble("time-pos", 3.7)
        assertEquals(3.7, handler.playbackProgress.value.positionSec, 0.001)

        fakeNowMs = 3_200L
        handler.onPropertyDouble("time-pos", 4.2)
        assertEquals(3.7, handler.playbackProgress.value.positionSec, 0.001)
    }

    @Test
    fun testSeekSuppressionAndResetAvoidProgressLeakWithControlledClock() {
        var fakeClockMs = 1_000L
        val handler = EngineEventHandler().apply {
            nowMsProvider = { fakeClockMs }
        }

        val emissions = mutableListOf<PlaybackProgress>()
        handler.onPlaybackProgressChanged = { pos, dur ->
            emissions.add(PlaybackProgress(pos, dur))
        }

        handler.reset()
        val resetEmissionsAfterFirstPlay = emissions.size
        handler.eventProperty("duration", 120.0)
        handler.eventProperty("time-pos", 10.0)
        assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size)

        // Forward seek inside 200ms throttle window suppresses stale/provisional time-pos and emits on PLAYBACK_RESTART
        fakeClockMs = 1_020L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        fakeClockMs = 1_025L
        handler.eventProperty("time-pos", 10.5)
        assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size)
        fakeClockMs = 1_030L
        handler.eventProperty("time-pos", 25.0)
        assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size)
        fakeClockMs = 1_035L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(resetEmissionsAfterFirstPlay + 3, emissions.size)
        assertEquals(25.0, handler.playbackProgress.value.positionSec, 0.001)

        // Backward seek inside 200ms throttle window suppresses stale/provisional time-pos and emits on PLAYBACK_RESTART
        fakeClockMs = 1_050L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        fakeClockMs = 1_055L
        handler.eventProperty("time-pos", 25.2)
        assertEquals(resetEmissionsAfterFirstPlay + 3, emissions.size)
        fakeClockMs = 1_060L
        handler.eventProperty("time-pos", 15.0)
        assertEquals(resetEmissionsAfterFirstPlay + 3, emissions.size)
        fakeClockMs = 1_065L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(resetEmissionsAfterFirstPlay + 4, emissions.size)
        assertEquals(15.0, handler.playbackProgress.value.positionSec, 0.001)

        // Absolute seek inside 200ms throttle window suppresses time-pos during seek and emits on PLAYBACK_RESTART
        fakeClockMs = 1_080L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
        fakeClockMs = 1_090L
        handler.eventProperty("time-pos", 80.0)
        assertEquals(resetEmissionsAfterFirstPlay + 4, emissions.size)
        fakeClockMs = 1_095L
        handler.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
        assertEquals(resetEmissionsAfterFirstPlay + 5, emissions.size)
        assertEquals(80.0, handler.playbackProgress.value.positionSec, 0.001)

        // Switching files via reset() clears progress and does not leak previous position/duration
        fakeClockMs = 1_100L
        handler.reset()
        assertEquals(PlaybackProgress(0.0, 0.0), handler.playbackProgress.value)
        assertEquals(0.0, handler.currentPositionSec, 0.001)
        assertEquals(0.0, handler.currentDurationSec, 0.001)

        // Stale END_FILE after reset does not re-emit old progress
        val countBeforeEnd = emissions.size
        handler.event(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
        assertEquals(countBeforeEnd, emissions.size)

        // First progress update after reset emits immediately inside 200ms of previous seek
        fakeClockMs = 1_110L
        handler.eventProperty("time-pos", 0.5)
        assertEquals(PlaybackProgress(0.5, 0.0), handler.playbackProgress.value)
        assertEquals(countBeforeEnd + 1, emissions.size)
    }
}
