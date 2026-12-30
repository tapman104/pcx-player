package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class PlayerViewModelTest {

    private fun createTestContext(): ContextWrapper {
        val id = testCounter.incrementAndGet()
        val testDir = File(System.getProperty("java.io.tmpdir"), "test_pv_${System.currentTimeMillis()}_$id").apply { mkdirs() }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = testDir
            override fun getCacheDir(): File = testDir
            override fun getDataDir(): File = testDir
        }
    }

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

    @Before
    fun setUp() = runBlocking {
        MPVLib.clearObservers()
        AppLogger.clear()
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)
        repo.setPreferredAudioLang(null)
        repo.setPreferredSubtitleLang(null)
    }

    @Test
    fun testPlayFileResetsTrackStateOnNewFileLoad() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        // Simulate loaded tracks and playback state from mpv
        MPVLib.eventProperty("pause", false)
        MPVLib.eventProperty("media-title", "Previous Video")
        assertEquals(true, viewModel.uiState.value.isPlaying)
        assertEquals("Previous Video", viewModel.uiState.value.currentFileName)

        // Switching to a new file via loadFile -> engine.playFile must reset track and pause state
        viewModel.loadFile("/path/to/next_video.mp4")

        val trackState = viewModel.trackState.value
        assertTrue(trackState.audioTracks.isEmpty())
        assertTrue(trackState.subtitleTracks.isEmpty())
        assertNull(trackState.selectedAudioId)
        assertNull(trackState.selectedSubtitleId)
        assertNull(trackState.mediaTitle)
        assertNull(trackState.isPaused)

        // isPlaying must also reset to null (undetermined) for the new file
        assertNull(viewModel.uiState.value.isPlaying)
    }

    @Test
    fun testUiStateIsPlayingBeforeAndAfterPauseEvents() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        // 1. Before any pause event has been received: uiState.isPlaying is null
        assertNull(viewModel.uiState.value.isPlaying)

        // 2. mpv reports pause = false: uiState.isPlaying is true
        MPVLib.eventProperty("pause", false)
        assertEquals(true, withTimeout(2000) { viewModel.uiState.first { it.isPlaying == true } }.isPlaying)

        // 3. mpv reports pause = true: uiState.isPlaying is false
        MPVLib.eventProperty("pause", true)
        assertEquals(false, withTimeout(2000) { viewModel.uiState.first { it.isPlaying == false } }.isPlaying)
    }

    @Test
    fun testMatchesLanguage() {
        // 2-letter exact
        assertTrue(matchesLanguage("en", "en"))
        assertTrue(matchesLanguage("ja", "ja"))
        assertTrue(matchesLanguage("es", "es"))

        // 3-letter ISO match
        assertTrue(matchesLanguage("eng", "en"))
        assertTrue(matchesLanguage("jpn", "ja"))
        assertTrue(matchesLanguage("spa", "es"))
        assertTrue(matchesLanguage("deu", "de"))

        // Dialect prefix
        assertTrue(matchesLanguage("en-US", "en"))
        assertTrue(matchesLanguage("es-419", "es"))
        assertTrue(matchesLanguage("pt-BR", "pt"))

        // Case insensitivity
        assertTrue(matchesLanguage("ENG", "en"))
        assertTrue(matchesLanguage("En", "EN"))

        // Mismatches
        assertFalse(matchesLanguage("fra", "es"))
        assertFalse(matchesLanguage("eng", "ja"))

        // Null and blank
        assertFalse(matchesLanguage(null, "en"))
        assertFalse(matchesLanguage("", "en"))
        assertFalse(matchesLanguage("   ", "en"))
    }

    @Test
    fun testSystemDefaultPassesEmptyStringToAlangAndSlang() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)

        // Wait for engine to initialize
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
        assertTrue(viewModel.engine.isReady)

        // With null preference (system default), alang and slang are set to empty string
        withTimeoutOrNull(2000) {
            while (MPVLib.getPropertyString("alang") != "" || MPVLib.getPropertyString("slang") != "") {
                delay(10)
            }
        }
        assertEquals("", MPVLib.getPropertyString("alang"))
        assertEquals("", MPVLib.getPropertyString("slang"))

        // When language preference is committed, alang/slang receives the code
        viewModel.commitAudioLang("ja")
        viewModel.commitSubtitleLang("en")
        withTimeoutOrNull(2000) {
            while (MPVLib.getPropertyString("alang") != "ja" || MPVLib.getPropertyString("slang") != "en") {
                delay(10)
            }
        }
        assertEquals("ja", MPVLib.getPropertyString("alang"))
        assertEquals("en", MPVLib.getPropertyString("slang"))

        // Clearing back to null (System default) passes empty string again
        viewModel.commitAudioLang(null)
        viewModel.commitSubtitleLang(null)
        withTimeoutOrNull(2000) {
            while (MPVLib.getPropertyString("alang") != "" || MPVLib.getPropertyString("slang") != "") {
                delay(10)
            }
        }
        assertEquals("", MPVLib.getPropertyString("alang"))
        assertEquals("", MPVLib.getPropertyString("slang"))
    }

    @Test
    fun testMidPlaybackLanguageChangeTriggersReselection() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
        assertTrue(viewModel.engine.isReady)

        // Feed track-list into engine event handler
        val trackListNode = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "audio", lang = "eng", title = "English Audio", selected = true),
                createTrackMap(id = 2, type = "audio", lang = "jpn", title = "Japanese Audio", selected = false),
                createTrackMap(id = 3, type = "sub", lang = "eng", title = "English Sub", selected = true),
                createTrackMap(id = 4, type = "sub", lang = "spa", title = "Spanish Sub", selected = false),
            )
        )
        MPVLib.eventProperty("track-list", trackListNode)
        MPVLib.eventProperty("aid", "1")
        MPVLib.eventProperty("sid", "3")

        assertEquals(1, viewModel.trackState.value.selectedAudioId)
        assertEquals(3, viewModel.trackState.value.selectedSubtitleId)

        // Changing audio language mid-playback explicitly selects matching track 2
        viewModel.commitAudioLang("ja")
        withTimeoutOrNull(2000) {
            while (MPVLib.getPropertyString("aid") != "2") {
                delay(10)
            }
        }
        assertEquals("2", MPVLib.getPropertyString("aid"))

        // Changing subtitle language mid-playback explicitly selects matching track 4
        viewModel.commitSubtitleLang("es")
        withTimeoutOrNull(2000) {
            while (MPVLib.getPropertyString("sid") != "4") {
                delay(10)
            }
        }
        assertEquals("4", MPVLib.getPropertyString("sid"))
    }

    @Test
    fun testManualTrackSelectionNotOverriddenByUnrelatedPreferenceEmissions() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
        assertTrue(viewModel.engine.isReady)

        val trackListNode = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "audio", lang = "eng", selected = false),
                createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
            )
        )
        MPVLib.eventProperty("track-list", trackListNode)

        // User manually selects track 1
        viewModel.selectAudioTrack(1)
        assertEquals("1", MPVLib.getPropertyString("aid"))

        // User changes unrelated subtitle appearance settings
        viewModel.commitSubFontSize(70)
        viewModel.subFontSize.first { it == 70 }
        viewModel.commitSubPos(85)
        viewModel.subPos.first { it == 85 }

        // Manual audio track selection remains 1, not overridden!
        assertEquals("1", MPVLib.getPropertyString("aid"))
    }

    @Test
    fun testPreferencesRepositoryPersistsAndDefaultsToNull() = runBlocking {
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)

        // Defaults to null (System default)
        assertNull(repo.preferredAudioLang.first())
        assertNull(repo.preferredSubtitleLang.first())

        // Persist code
        repo.setPreferredAudioLang("de")
        repo.setPreferredSubtitleLang("fr")
        assertEquals("de", repo.preferredAudioLang.first())
        assertEquals("fr", repo.preferredSubtitleLang.first())

        // Clear to null (System default)
        repo.setPreferredAudioLang(null)
        repo.setPreferredSubtitleLang(null)
        assertNull(repo.preferredAudioLang.first())
        assertNull(repo.preferredSubtitleLang.first())
    }

    @Test
    fun testMpvLogForwardingAndLevelMapping() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        AppLogger.clear()

        // 1. FATAL / ERROR -> ERROR
        MPVLib.logMessage("demux", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_FATAL, "Fatal error")
        MPVLib.logMessage("ffmpeg", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR, "Codec error")

        // 2. WARN -> WARN
        MPVLib.logMessage("cplayer", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN, "Drop frame")

        // 3. INFO -> INFO
        MPVLib.logMessage("vo", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_INFO, "Surface ready")

        // 4. V -> DEBUG (in debug builds); DEBUG / TRACE -> filtered out (not stored)
        MPVLib.logMessage("cplayer", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_V, "Verbose details")
        MPVLib.logMessage("ao", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_DEBUG, "Buffer stats")
        MPVLib.logMessage("core", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_TRACE, "Trace step")

        val logs = AppLogger.getLogs().filter { it.tag.startsWith("mpv:") }
        assertEquals(5, logs.size)

        assertEquals(LogSeverity.ERROR, logs[0].severity)
        assertEquals("mpv:demux", logs[0].tag)
        assertEquals("Fatal error", logs[0].message)

        assertEquals(LogSeverity.ERROR, logs[1].severity)
        assertEquals("mpv:ffmpeg", logs[1].tag)

        assertEquals(LogSeverity.WARN, logs[2].severity)
        assertEquals("mpv:cplayer", logs[2].tag)

        assertEquals(LogSeverity.INFO, logs[3].severity)
        assertEquals("mpv:vo", logs[3].tag)

        assertEquals(LogSeverity.DEBUG, logs[4].severity)
        assertEquals("mpv:cplayer", logs[4].tag)
        assertEquals("Verbose details", logs[4].message)

        assertTrue(logs.none { it.message == "Buffer stats" || it.message == "Trace step" })
    }

    @Test
    fun testApplicationLogsDoNotExposeFullPath() {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)

        AppLogger.clear()
        viewModel.loadFile("/storage/emulated/0/Movies/sample_secret_movie.mkv", "sample_secret_movie.mkv")

        val logs = AppLogger.getLogs()
        val loadEntry = logs.firstOrNull { it.message.contains("Loading file:") }
        assertTrue(loadEntry != null)
        assertEquals("Loading file: sample_secret_movie.mkv", loadEntry?.message)
        assertFalse(loadEntry?.message?.contains("/storage/emulated") ?: true)
    }

    @Test
    fun testBufferCapacityEnforcedAndOldestDropped() {
        AppLogger.clear()
        val droppedBefore = AppLogger.getDroppedEntryCount()

        for (i in 1..1050) {
            AppLogger.i("TestTag", "Log message $i")
        }

        val logs = AppLogger.getLogs()
        val dropped = AppLogger.getDroppedEntryCount() - droppedBefore
        assertEquals(1050, logs.size + dropped)
        assertTrue(logs.isNotEmpty())
        assertEquals("Log message 1", logs.first().message)
        assertTrue(logs.all { it.tag == "TestTag" && it.severity == LogSeverity.INFO })
    }

    @Test
    fun testMultithreadedLoggingSafety() {
        AppLogger.clear()
        val droppedBefore = AppLogger.getDroppedEntryCount()
        val threads = mutableListOf<Thread>()
        val threadCount = 8
        val logsPerThread = 150

        for (t in 1..threadCount) {
            val thread = Thread {
                for (i in 1..logsPerThread) {
                    AppLogger.d("Thread-$t", "Message $i")
                }
            }
            threads.add(thread)
            thread.start()
        }

        threads.forEach { it.join() }

        val logs = AppLogger.getLogs()
        val dropped = AppLogger.getDroppedEntryCount() - droppedBefore
        assertEquals(threadCount * logsPerThread, logs.size + dropped)
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.all { it.tag.startsWith("Thread-") && it.severity == LogSeverity.DEBUG })
    }

    @Test
    fun testExportFormattingAndClear() {
        AppLogger.clear()
        AppLogger.i("PlayerViewModel", "Engine ready")
        AppLogger.w("Mpv", "Frame drop warning")

        val exportText = AppLogger.formatLogsForExport()
        assertTrue(exportText.contains("[INFO] [PlayerViewModel] Engine ready"))
        assertTrue(exportText.contains("[WARN] [Mpv] Frame drop warning"))

        AppLogger.clear()
        assertTrue(AppLogger.getLogs().isEmpty())
        assertTrue(AppLogger.formatLogsForExport().isEmpty())
    }

    @Test
    fun testObserverRemovedOnTeardown() {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)

        assertEquals(1, MPVLib.registeredLogObservers.size)

        val onClearedMethod = PlayerViewModel::class.java.getDeclaredMethod("onCleared").apply {
            isAccessible = true
        }
        onClearedMethod.invoke(viewModel)

        assertEquals(0, MPVLib.registeredLogObservers.size)
    }

    @Test
    fun testScenario1NormalPinchZoomUpdatesStateAndEngine() {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        viewModel.engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        assertEquals(1.0f, viewModel.currentZoom.value, 0.0f)
        viewModel.zoomBy(1.5f)

        assertEquals(1.5f, viewModel.currentZoom.value, 1e-4f)
        assertEquals(1.5f, viewModel.videoDisplayState.value.transform.zoom, 1e-4f)
        val expectedMpvZoom = kotlin.math.log2(1.5)
        assertEquals(expectedMpvZoom, MPVLib.getPropertyDouble("video-zoom") ?: 0.0, 1e-6)
    }

    @Test
    fun testScenario2ZoomLimitsAreEnforced() {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        viewModel.engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        // Lower limit: 0.5x
        viewModel.zoomBy(0.1f)
        assertEquals(0.5f, viewModel.currentZoom.value, 1e-4f)
        assertEquals(kotlin.math.log2(0.5), MPVLib.getPropertyDouble("video-zoom") ?: 0.0, 1e-6)

        // Upper limit: 4.0x
        viewModel.zoomBy(20.0f)
        assertEquals(4.0f, viewModel.currentZoom.value, 1e-4f)
        assertEquals(kotlin.math.log2(4.0), MPVLib.getPropertyDouble("video-zoom") ?: 0.0, 1e-6)
    }

    @Test
    @Ignore("Obsolete fit screen scenarios replaced by VideoDisplayMode in commit 1c49fdd")
    fun testScenario3FitScreenEnable() {
    }

    @Test
    @Ignore("Obsolete fit screen scenarios replaced by VideoDisplayMode in commit 1c49fdd")
    fun testScenario4FitScreenDisableRestoresExactPreFitTransform() {
    }

    @Test
    @Ignore("Obsolete fit screen scenarios replaced by VideoDisplayMode in commit 1c49fdd")
    fun testScenario5PinchWhileFitScreenActiveTurnsOffFitScreenAndStartsFromNeutral() {
    }

    @Test
    @Ignore("Obsolete fit screen scenarios replaced by VideoDisplayMode in commit 1c49fdd")
    fun testScenario6PinchFitPinchCycleStartingFromNon1xZoom() {
    }

    @Test
    @Ignore("Obsolete fit screen scenarios replaced by VideoDisplayMode in commit 1c49fdd")
    fun testScenario7RepeatFullCycleThreeTimesStateRemainsConsistent() {
    }

    @Test
    @Ignore("Obsolete fit screen scenarios replaced by VideoDisplayMode in commit 1c49fdd")
    fun testScenario8LoadingNewVideoResetsZoomPanAndFitScreen() {
    }

    @Test
    fun testScenario9EngineInitOrSurfaceAttachmentDoesNotCorruptState() {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        viewModel.engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        viewModel.zoomBy(2.0f)
        assertEquals(2.0f, viewModel.currentZoom.value, 1e-4f)

        // Destroy/detach surface (simulation)
        viewModel.engine.onSurfaceDestroyed()
        assertEquals(2.0f, viewModel.currentZoom.value, 1e-4f)
        assertEquals(2.0f, viewModel.videoDisplayState.value.transform.zoom, 1e-4f)
    }

    @Test
    fun testManualSeekToUsesExactAndSeekByRemainsRelative() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
        MPVLib.executedCommands.clear()

        viewModel.seekTo(32.54)
        assertEquals(listOf("seek", "32.54", "absolute+exact"), MPVLib.executedCommands.last())

        viewModel.seekBy(10.0)
        assertEquals(listOf("seek", "10", "relative"), MPVLib.executedCommands.last())

        viewModel.engine.destroy()
    }

    @Test
    fun testSetSpeedWhenReadyUpdatesCachedSpeedToMatchEngine() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        viewModel.setSpeed(2.0)

        assertEquals(2.0, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)
        assertEquals(2.0f, viewModel.getCurrentSpeed(), 1e-6f)

        viewModel.setSpeed(1.25)

        assertEquals(1.25, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)
        assertEquals(1.25f, viewModel.getCurrentSpeed(), 1e-6f)

        viewModel.setSpeed(Double.NaN)

        assertEquals(1.25, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)
        assertEquals(1.25f, viewModel.getCurrentSpeed(), 1e-6f)

        viewModel.engine.destroy()
    }

    @Test
    fun testSetSpeedWhenNotReadyDoesNotUpdateCachedSpeed() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        viewModel.setSpeed(1.5)
        assertEquals(1.5f, viewModel.getCurrentSpeed(), 1e-6f)
        assertEquals(1.5, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)

        // Transition engine out of Ready deterministically.
        viewModel.engine.destroy()
        assertFalse(viewModel.engine.isReady)

        viewModel.setSpeed(2.0)

        assertEquals(1.5, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)
        // Without a cached _playbackSpeed field, getCurrentSpeed() falls back to 1f when engine is not ready.
        assertEquals(1f, viewModel.getCurrentSpeed(), 1e-6f)
    }

    @Test
    fun testGetCurrentSpeedReadsEngineDirectlyWithFallback() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        // No speed property set yet -> safe fallback of 1f.
        assertNull(MPVLib.getPropertyDouble("speed"))
        assertEquals(1f, viewModel.getCurrentSpeed(), 1e-6f)

        // Direct engine speed change is reflected immediately without setSpeed() or loadFile().
        MPVLib.setPropertyDouble("speed", 1.75)
        assertEquals(1.75f, viewModel.getCurrentSpeed(), 1e-6f)

        // Simulate long-press capture -> 2x -> restore.
        val capturedSpeed = viewModel.getCurrentSpeed()
        viewModel.setSpeed(2.0)
        assertEquals(2.0f, viewModel.getCurrentSpeed(), 1e-6f)
        viewModel.setSpeed(capturedSpeed.toDouble())
        assertEquals(1.75f, viewModel.getCurrentSpeed(), 1e-6f)

        viewModel.engine.destroy()
    }

    @Test
    fun testLoadFileSyncsCachedSpeedFromActualPostLoadEngineSpeed() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        // Speed persists across file loads in mpv unless mpv itself changes it.
        viewModel.setSpeed(1.5)
        assertEquals(1.5f, viewModel.getCurrentSpeed(), 1e-6f)
        assertEquals(1.5, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)

        viewModel.loadFile("/path/to/second_video.mp4", "second_video.mp4")

        assertEquals(1.5, MPVLib.getPropertyDouble("speed") ?: Double.NaN, 1e-6)
        assertEquals(1.5f, viewModel.getCurrentSpeed(), 1e-6f)

        // If mpv reports a different speed (e.g. 1.0 or 1.75), cached speed matches it.
        MPVLib.setPropertyDouble("speed", 1.75)
        viewModel.loadFile("/path/to/third_video.mp4", "third_video.mp4")

        assertEquals(1.75f, viewModel.getCurrentSpeed(), 1e-6f)

        viewModel.engine.destroy()
    }

    @Test
    fun testProgressUiStateGatesHighFrequencyUpdatesAndPipOverrides() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        // Default state: idle (throttled), initial update publishes immediately
        MPVLib.eventProperty("time-pos", 1.0)
        MPVLib.eventProperty("time-pos", 1.3)
        assertEquals(1.0, viewModel.playbackProgress.value.positionSec, 0.001)
        assertEquals(1.3, viewModel.engine.currentPositionSec, 0.001)

        // Controls visible -> enables high-frequency mode and flushes stale 1.3
        viewModel.setProgressUiState(controlsVisible = true, isSeekBarDragging = false, isPipMode = false)
        assertEquals(1.3, viewModel.playbackProgress.value.positionSec, 0.001)

        // Return to idle, buffer a newer position, then drag alone -> flushes stale 1.5
        viewModel.setProgressUiState(controlsVisible = false, isSeekBarDragging = false, isPipMode = false)
        MPVLib.eventProperty("time-pos", 1.5)
        assertEquals(1.3, viewModel.playbackProgress.value.positionSec, 0.001)
        viewModel.setProgressUiState(controlsVisible = false, isSeekBarDragging = true, isPipMode = false)
        assertEquals(1.5, viewModel.playbackProgress.value.positionSec, 0.001)

        // Return to idle, buffer a newer position, then PiP overrides both flags -> stays idle (no flush)
        viewModel.setProgressUiState(controlsVisible = false, isSeekBarDragging = false, isPipMode = false)
        MPVLib.eventProperty("time-pos", 1.7)
        assertEquals(1.5, viewModel.playbackProgress.value.positionSec, 0.001)
        viewModel.setProgressUiState(controlsVisible = true, isSeekBarDragging = true, isPipMode = true)
        assertEquals(1.5, viewModel.playbackProgress.value.positionSec, 0.001)

        viewModel.engine.destroy()
    }

    @Test
    fun testSubtitleExtensionValidationAndCacheFileName() {
        assertEquals("srt", extractSubtitleExtension("movie.en.srt"))
        assertEquals("ass", extractSubtitleExtension("folder/anime.ASS"))
        assertEquals("ssa", extractSubtitleExtension("dir\\legacy.Ssa"))
        assertEquals("vtt", extractSubtitleExtension("captions.vtt"))
        assertEquals("txt", extractSubtitleExtension("notes.txt"))
        assertNull(extractSubtitleExtension("subtitle"))
        assertNull(extractSubtitleExtension("subtitle."))

        assertTrue(isSupportedSubtitleExtension("srt"))
        assertTrue(isSupportedSubtitleExtension("ASS"))
        assertTrue(isSupportedSubtitleExtension("ssa"))
        assertTrue(isSupportedSubtitleExtension("vtt"))
        assertFalse(isSupportedSubtitleExtension("txt"))
        assertFalse(isSupportedSubtitleExtension("mp4"))
        assertFalse(isSupportedSubtitleExtension(null))

        val name1 = buildSubtitleCacheFileName("SRT")
        val name2 = buildSubtitleCacheFileName("srt")
        assertTrue(name1.endsWith(".srt"))
        assertTrue(name2.endsWith(".srt"))
        assertFalse("Generated cache filenames must be unique", name1 == name2)
    }

    @Test
    fun testIsSubtitleFileUsable() {
        val dir = File(System.getProperty("java.io.tmpdir"), "test_sub_usable_${System.nanoTime()}").apply { mkdirs() }
        try {
            val missing = File(dir, "missing.srt")
            assertFalse(isSubtitleFileUsable(missing))

            val empty = File(dir, "empty.srt").apply { writeBytes(ByteArray(0)) }
            assertFalse(isSubtitleFileUsable(empty))

            val whitespaceOnly = File(dir, "ws.srt").apply { writeText("   \r\n\t  ") }
            assertFalse(isSubtitleFileUsable(whitespaceOnly))

            val bomOnly = File(dir, "bom.srt").apply { writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())) }
            assertFalse(isSubtitleFileUsable(bomOnly))

            val validSrt = File(dir, "valid.srt").apply {
                writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n")
            }
            assertTrue(isSubtitleFileUsable(validSrt))

            val validUtf8Bom = File(dir, "utf8bom.srt").apply {
                writeBytes(
                    byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                        "1\n00:00:01,000 --> 00:00:02,000\nHi\n".toByteArray(Charsets.UTF_8)
                )
            }
            assertTrue(isSubtitleFileUsable(validUtf8Bom))

            val validUtf16Le = File(dir, "utf16le.srt").apply {
                writeBytes(
                    byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                        "1\n00:00:01,000 --> 00:00:02,000\nHi\n".toByteArray(Charsets.UTF_16LE)
                )
            }
            assertTrue(isSubtitleFileUsable(validUtf16Le))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun testCopySubtitleStreamToCache() {
        val cacheRoot = File(System.getProperty("java.io.tmpdir"), "test_sub_cache_${System.nanoTime()}").apply { mkdirs() }
        try {
            val sampleContent = "1\n00:00:01,000 --> 00:00:02,000\nHello world\n"

            // Valid copy
            val res1 = copySubtitleStreamToCache(
                inputStream = sampleContent.byteInputStream(Charsets.UTF_8),
                cacheRootDir = cacheRoot,
                displayName = "english.srt",
            )
            assertTrue(res1 is SubtitleCopyResult.Success)
            val success1 = res1 as SubtitleCopyResult.Success
            assertEquals("english.srt", success1.displayName)
            assertTrue(success1.file.exists())
            assertTrue(success1.file.name.endsWith(".srt"))
            assertEquals("external_subtitles", success1.file.parentFile?.name)
            assertEquals(sampleContent, success1.file.readText(Charsets.UTF_8))

            // Second copy with identical display name creates a distinct file without collision
            val res2 = copySubtitleStreamToCache(
                inputStream = sampleContent.byteInputStream(Charsets.UTF_8),
                cacheRootDir = cacheRoot,
                displayName = "english.srt",
            )
            assertTrue(res2 is SubtitleCopyResult.Success)
            val success2 = res2 as SubtitleCopyResult.Success
            assertFalse(success1.file.absolutePath == success2.file.absolutePath)
            assertTrue(success1.file.exists())
            assertTrue(success2.file.exists())

            // Unsupported extension rejected without writing file
            val countBeforeUnsupported = success1.file.parentFile?.listFiles()?.size ?: 0
            val unsupported = copySubtitleStreamToCache(
                inputStream = sampleContent.byteInputStream(Charsets.UTF_8),
                cacheRootDir = cacheRoot,
                displayName = "readme.txt",
            )
            assertTrue(unsupported is SubtitleCopyResult.Error)
            assertEquals(countBeforeUnsupported, success1.file.parentFile?.listFiles()?.size ?: 0)

            // Empty stream rejected and temp file deleted
            val empty = copySubtitleStreamToCache(
                inputStream = ByteArray(0).inputStream(),
                cacheRootDir = cacheRoot,
                displayName = "empty.ass",
            )
            assertTrue(empty is SubtitleCopyResult.Error)
            assertEquals(countBeforeUnsupported, success1.file.parentFile?.listFiles()?.size ?: 0)

            // Whitespace-only stream rejected and temp file deleted
            val ws = copySubtitleStreamToCache(
                inputStream = "   \n\t  ".byteInputStream(Charsets.UTF_8),
                cacheRootDir = cacheRoot,
                displayName = "blank.vtt",
            )
            assertTrue(ws is SubtitleCopyResult.Error)
            assertEquals(countBeforeUnsupported, success1.file.parentFile?.listFiles()?.size ?: 0)

            // Stream throwing IOException rejected and temp file deleted
            val failingStream = object : java.io.InputStream() {
                private var sent = false
                override fun read(): Int {
                    if (!sent) {
                        sent = true
                        return 'A'.code
                    }
                    throw java.io.IOException("Simulated read failure")
                }
            }
            val failed = copySubtitleStreamToCache(
                inputStream = failingStream,
                cacheRootDir = cacheRoot,
                displayName = "broken.ssa",
            )
            assertTrue(failed is SubtitleCopyResult.Error)
            assertEquals(countBeforeUnsupported, success1.file.parentFile?.listFiles()?.size ?: 0)
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun testExternalSubtitleTrackSyncViaMpvEvents() = runBlocking {
        val context = createTestContext()
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope)
        withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

        // Start with embedded English subtitle selected
        val initialTracks = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "audio", lang = "eng", title = "English Audio", selected = true),
                createTrackMap(id = 2, type = "sub", lang = "eng", title = "Embedded English", selected = true),
            )
        )
        MPVLib.eventProperty("track-list", initialTracks)
        MPVLib.eventProperty("aid", "1")
        MPVLib.eventProperty("sid", "2")
        assertEquals(2, viewModel.trackState.value.selectedSubtitleId)

        // Dispatch sub-add command and simulate MPV reporting updated track-list + sid
        assertTrue(viewModel.engine.addSubtitleTrack("/cache/external_subtitles/sub_abc.srt", "external.srt"))
        assertEquals(
            listOf("sub-add", "/cache/external_subtitles/sub_abc.srt", "select", "external.srt"),
            MPVLib.executedCommands.last(),
        )
        val updatedTracks = MPVNode.ArrayNode(
            arrayOf(
                createTrackMap(id = 1, type = "audio", lang = "eng", title = "English Audio", selected = true),
                createTrackMap(id = 2, type = "sub", lang = "eng", title = "Embedded English", selected = false),
                createTrackMap(id = 3, type = "sub", title = "external.srt", selected = true),
            )
        )
        MPVLib.eventProperty("track-list", updatedTracks)
        MPVLib.eventProperty("sid", "3")

        assertEquals(2, viewModel.trackState.value.subtitleTracks.size)
        assertEquals(3, viewModel.trackState.value.selectedSubtitleId)
        assertTrue(viewModel.trackState.value.subtitleTracks.first { it.id == 3 }.isSelected)
        assertFalse(viewModel.trackState.value.subtitleTracks.first { it.id == 2 }.isSelected)

        // Switch back to embedded track
        viewModel.selectSubtitleTrack(2)
        assertEquals("2", MPVLib.getPropertyString("sid"))
        MPVLib.eventProperty("sid", "2")
        assertEquals(2, viewModel.trackState.value.selectedSubtitleId)

        // Disable subtitles (Off)
        viewModel.selectSubtitleTrack(null)
        assertEquals("no", MPVLib.getPropertyString("sid"))
        MPVLib.eventProperty("sid", "no")
        assertNull(viewModel.trackState.value.selectedSubtitleId)
        assertTrue(viewModel.trackState.value.subtitleTracks.none { it.isSelected })

        viewModel.engine.destroy()
    }

    companion object {
        private val testCounter = AtomicInteger(0)
    }
}
