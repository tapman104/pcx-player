package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import `is`.xyz.mpv.feature.room.PlaybackStateDao
import `is`.xyz.mpv.feature.room.PlaybackStateEntity
import `is`.xyz.mpv.feature.room.PlaybackStateRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class PlaybackStateTest {

    private class FakePlaybackStateDao : PlaybackStateDao {
        private val store = mutableMapOf<String, PlaybackStateEntity>()
        private val readGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val readStarted = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val readCompleted = mutableMapOf<String, CompletableDeferred<Unit>>()
        var upsertCount: Int = 0
            private set

        override suspend fun getById(videoPath: String): PlaybackStateEntity? {
            readStarted.remove(videoPath)?.complete(Unit)
            readGates.remove(videoPath)?.await()
            val result = store[videoPath]
            readCompleted.remove(videoPath)?.complete(Unit)
            return result
        }

        override suspend fun upsert(state: PlaybackStateEntity) {
            upsertCount++
            store[state.videoPath] = state
        }

        fun seed(state: PlaybackStateEntity) {
            store[state.videoPath] = state
        }

        fun gateRead(videoPath: String): Triple<CompletableDeferred<Unit>, CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val completed = CompletableDeferred<Unit>()
            readStarted[videoPath] = started
            readGates[videoPath] = gate
            readCompleted[videoPath] = completed
            return Triple(started, gate, completed)
        }
    }

    private fun createTestContext(): ContextWrapper {
        val id = testCounter.incrementAndGet()
        val testDir = File(
            System.getProperty("java.io.tmpdir"),
            "test_pb_state_${System.currentTimeMillis()}_$id",
        ).apply { mkdirs() }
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
        external: Boolean? = null,
    ): MPVNode.MapNode {
        val map = mutableMapOf<String, MPVNode>(
            "id" to MPVNode.IntNode(id),
            "type" to MPVNode.StringNode(type),
            "selected" to MPVNode.BooleanNode(selected),
        )
        if (lang != null) map["lang"] = MPVNode.StringNode(lang)
        if (title != null) map["title"] = MPVNode.StringNode(title)
        if (external != null) map["external"] = MPVNode.BooleanNode(external)
        return MPVNode.MapNode(map)
    }

    private suspend fun waitUntil(timeoutMs: Long = 2000, condition: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) {
                delay(10)
            }
        }
    }

    @Before
    fun setUp() {
        MPVLib.clearObservers()
        AppLogger.clear()
    }

    @Test
    fun testRepositoryPreservesOtherFieldsOnPartialUpdates() = runBlocking {
        val context = createTestContext()
        val fakeDao = FakePlaybackStateDao()
        val repo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val path = "/storage/emulated/0/Movies/sample.mkv"

        assertNull(repo.getPlaybackState(path))

        repo.updatePosition(path, 142.5)
        repo.updateAudioTrack(path, 2)
        repo.updateSubtitleTrack(path, 4)

        val saved = repo.getPlaybackState(path)
        assertNotNull(saved)
        assertEquals(path, saved?.videoPath)
        assertEquals(142.5, saved?.positionSec ?: 0.0, 0.001)
        assertEquals(2, saved?.audioTrackId)
        assertEquals(4, saved?.subtitleTrackId)
        assertTrue((saved?.lastUpdated ?: 0L) > 0L)

        // Updating position later must not clear track overrides
        repo.updatePosition(path, 200.0)
        val afterPosUpdate = repo.getPlaybackState(path)
        assertEquals(200.0, afterPosUpdate?.positionSec ?: 0.0, 0.001)
        assertEquals(2, afterPosUpdate?.audioTrackId)
        assertEquals(4, afterPosUpdate?.subtitleTrackId)

        // Clearing subtitle override to null preserves position and audio track
        repo.updateSubtitleTrack(path, null)
        val afterSubClear = repo.getPlaybackState(path)
        assertEquals(200.0, afterSubClear?.positionSec ?: 0.0, 0.001)
        assertEquals(2, afterSubClear?.audioTrackId)
        assertNull(afterSubClear?.subtitleTrackId)
    }

    @Test
    fun testRestoreSeeksToSavedPositionAndAppliesTrackOverridesOverGlobalDefaults() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        prefsRepo.setPreferredAudioLang("en")
        prefsRepo.setPreferredSubtitleLang("es")

        val path = "/storage/emulated/0/Movies/anime.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(
                PlaybackStateEntity(
                    videoPath = path,
                    positionSec = 125.5,
                    audioTrackId = 2,
                    subtitleTrackId = 4,
                    lastUpdated = 1_000L,
                )
            )
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

            viewModel.loadFile(path, "anime.mkv")
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

            // Saved position seek is issued once file initialization is available
            waitUntil {
                MPVLib.executedCommands.any { it == listOf("seek", "125.5", "absolute+keyframes") }
            }

            // Emit track-list where global preferences ("en" -> 1, "es" -> 3) also have matches
            val trackListNode = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 3, type = "sub", lang = "spa", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "fre", selected = false),
                )
            )
            MPVLib.eventProperty("track-list", trackListNode)

            // Per-video Room override must win over global preferredAudioLang/preferredSubtitleLang
            waitUntil {
                MPVLib.getPropertyString("aid") == "2" && MPVLib.getPropertyString("sid") == "4"
            }
            assertEquals("2", MPVLib.getPropertyString("aid"))
            assertEquals("4", MPVLib.getPropertyString("sid"))

            // Subsequent global preference emission must not override restored per-video selection
            viewModel.commitAudioLang("en")
            viewModel.commitSubtitleLang("es")
            delay(50)
            assertEquals("2", MPVLib.getPropertyString("aid"))
            assertEquals("4", MPVLib.getPropertyString("sid"))
        } finally {
            viewModel.engine.destroy()
        }
    }

    @Test
    fun testGlobalPreferredLanguageUsedWhenPerVideoOverridesAreNull() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        prefsRepo.setPreferredAudioLang("ja")
        prefsRepo.setPreferredSubtitleLang("es")

        val path = "/storage/emulated/0/Movies/global_default.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(
                PlaybackStateEntity(
                    videoPath = path,
                    positionSec = 42.0,
                    audioTrackId = null,
                    subtitleTrackId = null,
                    lastUpdated = 1_000L,
                )
            )
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            viewModel.loadFile(path)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

            waitUntil {
                MPVLib.executedCommands.any { it == listOf("seek", "42", "absolute+keyframes") }
            }

            val trackListNode = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 3, type = "sub", lang = "eng", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "spa", selected = false),
                )
            )
            MPVLib.eventProperty("track-list", trackListNode)

            waitUntil {
                MPVLib.getPropertyString("aid") == "2" && MPVLib.getPropertyString("sid") == "4"
            }
            assertEquals("2", MPVLib.getPropertyString("aid"))
            assertEquals("4", MPVLib.getPropertyString("sid"))
        } finally {
            viewModel.engine.destroy()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testPeriodicPositionSaveIsThrottledAndManualTrackSelectionPersists() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val fakeDao = FakePlaybackStateDao()
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = TestScope(UnconfinedTestDispatcher())
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            val path = "/storage/emulated/0/Movies/throttle_test.mp4"
            viewModel.loadFile(path)
            MPVLib.eventProperty("pause", false)
            waitUntil { viewModel.uiState.value.isPlaying == true }

            assertEquals(0, fakeDao.upsertCount)

            // Within 30s window -> no DB write yet
            MPVLib.eventProperty("time-pos", 1.0)
            testScope.advanceTimeBy(1_000L)
            testScope.runCurrent()
            MPVLib.eventProperty("time-pos", 29.9)
            testScope.advanceTimeBy(28_999L)
            testScope.runCurrent()
            assertEquals(0, fakeDao.upsertCount)

            // Reaches 30s interval -> persisted once
            MPVLib.eventProperty("time-pos", 30.0)
            testScope.advanceTimeBy(1L)
            testScope.runCurrent()
            waitUntil { fakeDao.upsertCount == 1 }
            assertEquals(1, fakeDao.upsertCount)
            assertEquals(30.0, fakeDao.getById(path)?.positionSec ?: 0.0, 0.001)

            // Subsequent tick within next 30s -> no DB write yet
            MPVLib.eventProperty("time-pos", 45.0)
            testScope.advanceTimeBy(15_000L)
            testScope.runCurrent()
            delay(20)
            assertEquals(1, fakeDao.upsertCount)

            // Next 30s interval -> persisted
            MPVLib.eventProperty("time-pos", 60.0)
            testScope.advanceTimeBy(15_000L)
            testScope.runCurrent()
            waitUntil { fakeDao.upsertCount == 2 }
            assertEquals(2, fakeDao.upsertCount)
            assertEquals(60.0, fakeDao.getById(path)?.positionSec ?: 0.0, 0.001)

            // Manual track selection persists to Room while keeping positionSec intact
            viewModel.selectAudioTrack(3)
            viewModel.selectSubtitleTrack(6)
            waitUntil {
                fakeDao.getById(path)?.audioTrackId == 3 && fakeDao.getById(path)?.subtitleTrackId == 6
            }
            val saved = fakeDao.getById(path)
            assertEquals(60.0, saved?.positionSec ?: 0.0, 0.001)
            assertEquals(3, saved?.audioTrackId)
            assertEquals(6, saved?.subtitleTrackId)

            // Selecting subtitle Off (null) clears subtitleTrackId override
            viewModel.selectSubtitleTrack(null)
            waitUntil {
                fakeDao.getById(path)?.subtitleTrackId == null
            }
            assertNull(fakeDao.getById(path)?.subtitleTrackId)
            assertEquals(3, fakeDao.getById(path)?.audioTrackId)
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun testPlaybackHistoryPersistsLatestRawPositionEvenWhenUiProgressIsThrottled() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val fakeDao = FakePlaybackStateDao()
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        var fakeWallClockMs = 0L
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        ).apply {
            nowMsProvider = { fakeWallClockMs }
        }

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            val pathA = "/storage/emulated/0/Movies/history_a.mkv"
            val pathB = "/storage/emulated/0/Movies/history_b.mkv"
            viewModel.loadFile(pathA)
            MPVLib.eventProperty("pause", false)
            waitUntil { viewModel.uiState.value.isPlaying == true }

            // Initial UI progress emit
            MPVLib.eventProperty("time-pos", 10.0)
            assertEquals(10.0, viewModel.playbackProgress.value.positionSec, 0.001)

            // Subsequent update inside UI throttle window updates currentPositionSec only
            MPVLib.eventProperty("time-pos", 10.18)
            assertEquals(10.0, viewModel.playbackProgress.value.positionSec, 0.001)
            assertEquals(10.18, viewModel.engine.currentPositionSec, 0.001)

            // Switching files flushes persistCurrentPositionIfReady using latest raw currentPositionSec (10.18, not 10.0)
            viewModel.loadFile(pathB)
            waitUntil { fakeDao.getById(pathA) != null }
            assertEquals(10.18, fakeDao.getById(pathA)?.positionSec ?: 0.0, 0.001)

            // Verify reset on loadFile did not leak pathA's progress into pathB
            assertEquals(0.0, viewModel.playbackProgress.value.positionSec, 0.001)
            assertEquals(0.0, viewModel.engine.currentPositionSec, 0.001)

            // Verify forward and backward ViewModel seeks suppress stale time-pos during seek and emit on PLAYBACK_RESTART
            MPVLib.eventProperty("time-pos", 5.0)
            assertEquals(5.0, viewModel.playbackProgress.value.positionSec, 0.001)

            viewModel.seekTo(50.0)
            assertEquals(listOf("seek", "50", "absolute+exact"), MPVLib.executedCommands.last())
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
            MPVLib.eventProperty("time-pos", 5.2) // stale provisional position suppressed
            assertEquals(5.0, viewModel.playbackProgress.value.positionSec, 0.001)
            MPVLib.eventProperty("time-pos", 50.0)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            assertEquals(50.0, viewModel.playbackProgress.value.positionSec, 0.001)

            viewModel.seekBy(-15.0)
            assertEquals(listOf("seek", "-15", "relative"), MPVLib.executedCommands.last())
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
            MPVLib.eventProperty("time-pos", 35.0)
            assertEquals(50.0, viewModel.playbackProgress.value.positionSec, 0.001)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            assertEquals(35.0, viewModel.playbackProgress.value.positionSec, 0.001)
        } finally {
            viewModel.engine.destroy()
        }
    }

    @Test
    fun doesNotRestorePosition_whenSavedPositionIsZero() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val path = "/storage/emulated/0/Movies/zero_pos.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = path, positionSec = 0.0, audioTrackId = 2))
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()

            viewModel.loadFile(path)
            MPVLib.eventProperty("duration", 120.0)
            // Wait until Loaded state is processed (proven by saved audioTrackId=2 being applied)
            waitUntil { MPVLib.getPropertyString("aid") == "2" }

            assertTrue(
                "No seek command should be issued when saved position is 0.0",
                MPVLib.executedCommands.none { it.firstOrNull() == "seek" },
            )
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun restoresPosition_whenSavedPositionIsPositive() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val path = "/storage/emulated/0/Movies/positive_pos.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = path, positionSec = 75.5))
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()

            viewModel.loadFile(path)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

            waitUntil {
                MPVLib.executedCommands.any { it == listOf("seek", "75.5", "absolute+keyframes") }
            }
            assertEquals(
                "Expected exactly one keyframe seek to saved position 75.5",
                1,
                MPVLib.executedCommands.count { it == listOf("seek", "75.5", "absolute+keyframes") },
            )
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun restoreTrack_doesNotOverrideUserSelection() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        prefsRepo.setPreferredAudioLang("ja")
        prefsRepo.setPreferredSubtitleLang("fr")

        val pathWithSavedTracks = "/storage/emulated/0/Movies/user_override_saved.mkv"
        val pathWithGlobalPrefs = "/storage/emulated/0/Movies/user_override_global.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(
                PlaybackStateEntity(
                    videoPath = pathWithSavedTracks,
                    positionSec = 15.0,
                    audioTrackId = 2,
                    subtitleTrackId = 4,
                )
            )
            seed(
                PlaybackStateEntity(
                    videoPath = pathWithGlobalPrefs,
                    positionSec = 15.0,
                    audioTrackId = null,
                    subtitleTrackId = null,
                )
            )
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }

            val trackListNode = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 5, type = "audio", lang = "fra", selected = false),
                    createTrackMap(id = 3, type = "sub", lang = "spa", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "fra", selected = false),
                    createTrackMap(id = 6, type = "sub", lang = "deu", selected = false),
                )
            )

            // Part 1: Saved per-video tracks apply on load, then user selects 5/6 BEFORE track-list arrives.
            // Late track-list arrival must not re-apply saved tracks 2/4.
            viewModel.loadFile(pathWithSavedTracks)
            waitUntil {
                MPVLib.getPropertyString("aid") == "2" && MPVLib.getPropertyString("sid") == "4"
            }
            viewModel.selectAudioTrack(5)
            viewModel.selectSubtitleTrack(6)
            MPVLib.eventProperty("aid", "5")
            MPVLib.eventProperty("sid", "6")
            MPVLib.eventProperty("track-list", trackListNode)
            withTimeout(2000) {
                viewModel.trackState.first {
                    it.audioTracks.size == 3 && it.selectedAudioId == 5 && it.selectedSubtitleId == 6
                }
            }
            assertEquals("5", MPVLib.getPropertyString("aid"))
            assertEquals("6", MPVLib.getPropertyString("sid"))

            // Part 2: Without saved track overrides, manual selection must not be overridden when
            // global preferred languages actually change ("ja"/"fr" -> "en"/"es") and track-list updates.
            viewModel.loadFile(pathWithGlobalPrefs)
            MPVLib.eventProperty("track-list", trackListNode)
            waitUntil {
                MPVLib.getPropertyString("aid") == "2" && MPVLib.getPropertyString("sid") == "4"
            }

            viewModel.selectAudioTrack(5)
            viewModel.selectSubtitleTrack(6)
            MPVLib.eventProperty("aid", "5")
            MPVLib.eventProperty("sid", "6")

            viewModel.commitAudioLang("en")
            viewModel.commitSubtitleLang("es")
            withTimeout(2000) {
                viewModel.preferredAudioLang.first { it == "en" }
                viewModel.preferredSubtitleLang.first { it == "es" }
            }
            MPVLib.eventProperty("track-list", trackListNode)
            withTimeout(2000) {
                viewModel.trackState.first { it.selectedAudioId == 5 && it.selectedSubtitleId == 6 }
            }

            assertEquals("5", MPVLib.getPropertyString("aid"))
            assertEquals("6", MPVLib.getPropertyString("sid"))
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun restoreTrack_appliesOncePerLoadId() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val pathA = "/storage/emulated/0/Movies/load_a.mkv"
        val pathB = "/storage/emulated/0/Movies/load_b.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = pathA, audioTrackId = 2))
            seed(PlaybackStateEntity(videoPath = pathB, audioTrackId = 3))
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.setPropertyStringCalls.clear()

            // First load restores audio track 2 once
            viewModel.loadFile(pathA)
            waitUntil { MPVLib.setPropertyStringCalls.any { it == ("aid" to "2") } }
            assertEquals(1, MPVLib.setPropertyStringCalls.count { it == ("aid" to "2") })

            // Confirm tracks with track 2 already selected, then emit repeated track updates for same load
            val tracksAWith2Selected = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = false),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = true),
                )
            )
            MPVLib.eventProperty("aid", "2")
            MPVLib.eventProperty("track-list", tracksAWith2Selected)
            MPVLib.eventProperty("aid", "1")
            MPVLib.eventProperty("track-list", tracksAWith2Selected)
            withTimeout(2000) {
                viewModel.trackState.first { it.audioTracks.size == 2 && it.selectedAudioId == 1 }
            }

            assertEquals(
                "Restoration must be applied only once across repeated emissions for the same loadId",
                1,
                MPVLib.setPropertyStringCalls.count { it == ("aid" to "2") },
            )

            // Genuinely new load triggers track restoration again for the new loadId
            viewModel.loadFile(pathB)
            waitUntil { MPVLib.getPropertyString("aid") == "3" }
            assertEquals(1, MPVLib.setPropertyStringCalls.count { it == ("aid" to "3") })
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun saveCurrentProgress_doesNotSaveWhenPositionUnchanged() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val fakeDao = FakePlaybackStateDao()
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = TestScope(UnconfinedTestDispatcher())
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            val pathA = "/storage/emulated/0/Movies/unchanged_pos.mkv"
            val pathB = "/storage/emulated/0/Movies/next_pos.mkv"

            viewModel.loadFile(pathA)
            MPVLib.eventProperty("pause", false)
            waitUntil { viewModel.uiState.value.isPlaying == true }

            // First save at 45.0s after 30s interval
            MPVLib.eventProperty("time-pos", 45.0)
            testScope.advanceTimeBy(30_000L)
            testScope.runCurrent()
            waitUntil { fakeDao.upsertCount == 1 }
            assertEquals(45.0, fakeDao.getById(pathA)?.positionSec ?: 0.0, 0.001)

            // Subsequent periodic trigger after another 30s with unchanged position (distinct Flow emission via duration)
            MPVLib.eventProperty("duration", 120.0)
            withTimeout(2000) { viewModel.playbackProgress.first { it.durationSec == 120.0 } }
            testScope.advanceTimeBy(30_000L)
            testScope.runCurrent()
            assertEquals(1, fakeDao.upsertCount)

            // Unthrottled flush on loadFile() with the same unchanged position must also not save again
            viewModel.loadFile(pathB)
            withTimeout(2000) { viewModel.uiState.first { it.isPlaying == null } }
            assertEquals(1, fakeDao.upsertCount)
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun saveCurrentProgress_resetsNearEndToZeroAndKeepsMidVideoPosition() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val fakeDao = FakePlaybackStateDao()
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = TestScope(UnconfinedTestDispatcher())
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            val path = "/storage/emulated/0/Movies/eof_reset.mkv"

            viewModel.loadFile(path)
            MPVLib.eventProperty("pause", false)
            MPVLib.eventProperty("duration", 120.0)
            waitUntil { viewModel.uiState.value.isPlaying == true && viewModel.playbackProgress.value.durationSec == 120.0 }

            // Mid-video (60.0s / 120.0s) saves real value unchanged.
            MPVLib.eventProperty("time-pos", 60.0)
            testScope.advanceTimeBy(30_000L)
            testScope.runCurrent()
            waitUntil { fakeDao.upsertCount == 1 }
            assertEquals(60.0, fakeDao.getById(path)?.positionSec ?: -1.0, 0.001)

            // Near end (119.5s / 120.0s, within 2.0s epsilon) saves 0.0.
            MPVLib.eventProperty("time-pos", 119.5)
            testScope.advanceTimeBy(30_000L)
            testScope.runCurrent()
            waitUntil { fakeDao.upsertCount == 2 }
            assertEquals(0.0, fakeDao.getById(path)?.positionSec ?: -1.0, 0.001)
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun loadFile_doesNotApplyPreviousFileRestore_whenNewFileLoads() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val pathA = "/storage/emulated/0/Movies/stale_a.mkv"
        val pathB = "/storage/emulated/0/Movies/active_b.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(
                PlaybackStateEntity(
                    videoPath = pathA,
                    positionSec = 111.5,
                    audioTrackId = 2,
                    subtitleTrackId = 4,
                )
            )
            seed(
                PlaybackStateEntity(
                    videoPath = pathB,
                    positionSec = 222.5,
                    audioTrackId = 3,
                    subtitleTrackId = 5,
                )
            )
        }
        val (startedA, gateA, completedA) = fakeDao.gateRead(pathA)
        val (startedB, gateB, completedB) = fakeDao.gateRead(pathB)

        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()
            MPVLib.setPropertyStringCalls.clear()

            // 1-2. Start loading file A while its repository response remains suspended
            viewModel.loadFile(pathA)
            withTimeout(2000) { startedA.await() }

            // Emit MPV events for file A while its restoration is still pending
            val tracksA = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 1, type = "sub", lang = "eng", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "fre", selected = false),
                )
            )
            MPVLib.eventProperty("duration", 300.0)
            MPVLib.eventProperty("aid", "1")
            MPVLib.eventProperty("sid", "1")
            MPVLib.eventProperty("track-list", tracksA)

            // 3. Start loading file B before file A's restoration completes
            viewModel.loadFile(pathB)
            withTimeout(2000) { startedB.await() }
            assertTrue(MPVLib.executedCommands.none { it.firstOrNull() == "seek" })
            assertTrue(MPVLib.setPropertyStringCalls.none { it.first == "aid" || it.first == "sid" })

            // 4. Complete file A's repository response after B is already active -> must be ignored
            gateA.complete(Unit)
            withTimeout(2000) { completedA.await() }
            assertTrue(MPVLib.executedCommands.none { it.firstOrNull() == "seek" })
            assertTrue(MPVLib.setPropertyStringCalls.none { it.first == "aid" || it.first == "sid" })

            // 5. Complete file B's repository response -> only B's saved state is applied
            gateB.complete(Unit)
            withTimeout(2000) { completedB.await() }
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            waitUntil {
                MPVLib.executedCommands.any { it == listOf("seek", "222.5", "absolute+keyframes") } &&
                    MPVLib.getPropertyString("aid") == "3" &&
                    MPVLib.getPropertyString("sid") == "5"
            }

            // 6. Emit MPV events for file B (including tracks matching A's IDs 2 & 4 as well as B's 3 & 5)
            val tracksB = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 3, type = "audio", lang = "spa", selected = false),
                    createTrackMap(id = 1, type = "sub", lang = "eng", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "fre", selected = false),
                    createTrackMap(id = 5, type = "sub", lang = "ger", selected = false),
                )
            )
            MPVLib.eventProperty("duration", 500.0)
            MPVLib.eventProperty("aid", "1")
            MPVLib.eventProperty("sid", "1")
            MPVLib.eventProperty("track-list", tracksB)
            waitUntil {
                MPVLib.setPropertyStringCalls.count { it == ("aid" to "3") } == 2 &&
                    MPVLib.setPropertyStringCalls.count { it == ("sid" to "5") } == 2
            }
            MPVLib.eventProperty("aid", "3")
            MPVLib.eventProperty("sid", "5")
            MPVLib.eventProperty("time-pos", 222.5)

            // 7. Verify A's stale state was never applied and B's state was applied once for seek (no duplicate on duration)
            assertEquals(
                listOf(
                    listOf("seek", "222.5", "absolute+keyframes"),
                ),
                MPVLib.executedCommands.filter { it.firstOrNull() == "seek" },
            )
            assertEquals(
                listOf("3", "3"),
                MPVLib.setPropertyStringCalls.filter { it.first == "aid" }.map { it.second },
            )
            assertEquals(
                listOf("5", "5"),
                MPVLib.setPropertyStringCalls.filter { it.first == "sid" }.map { it.second },
            )
            assertEquals("3", MPVLib.getPropertyString("aid"))
            assertEquals("5", MPVLib.getPropertyString("sid"))
            assertEquals(3, viewModel.trackState.value.selectedAudioId)
            assertEquals(5, viewModel.trackState.value.selectedSubtitleId)
        } finally {
            gateA.complete(Unit)
            gateB.complete(Unit)
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun restoreTrack_appliesSavedSelection_whenTrackListArrivesLate() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val pathA = "/storage/emulated/0/Movies/late_tracks_a.mkv"
        val pathB = "/storage/emulated/0/Movies/late_tracks_b.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(
                PlaybackStateEntity(
                    videoPath = pathA,
                    audioTrackId = 2,
                    subtitleTrackId = 4,
                )
            )
            seed(
                PlaybackStateEntity(
                    videoPath = pathB,
                    audioTrackId = 3,
                    subtitleTrackId = 5,
                )
            )
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.setPropertyStringCalls.clear()

            // 1-2. Load file A and allow saved playback state to load before any track-list arrives
            viewModel.loadFile(pathA)
            waitUntil {
                MPVLib.setPropertyStringCalls.any { it == ("aid" to "2") } &&
                    MPVLib.setPropertyStringCalls.any { it == ("sid" to "4") }
            }
            assertEquals(1, MPVLib.setPropertyStringCalls.count { it == ("aid" to "2") })
            assertEquals(1, MPVLib.setPropertyStringCalls.count { it == ("sid" to "4") })

            // 3. Simulate MPV initially selecting default tracks 1/1 before track-list arrives
            MPVLib.eventProperty("aid", "1")
            MPVLib.eventProperty("sid", "1")
            withTimeout(2000) {
                viewModel.trackState.first { it.selectedAudioId == 1 && it.selectedSubtitleId == 1 }
            }

            // 4-5. Emit track-list only after playback restoration completed; saved selections must re-apply
            val tracksA = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 1, type = "sub", lang = "eng", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "fre", selected = false),
                )
            )
            MPVLib.eventProperty("track-list", tracksA)
            waitUntil {
                MPVLib.getPropertyString("aid") == "2" &&
                    MPVLib.getPropertyString("sid") == "4" &&
                    MPVLib.setPropertyStringCalls.count { it == ("aid" to "2") } == 2 &&
                    MPVLib.setPropertyStringCalls.count { it == ("sid" to "4") } == 2
            }
            MPVLib.eventProperty("aid", "2")
            MPVLib.eventProperty("sid", "4")
            withTimeout(2000) {
                viewModel.trackState.first { it.selectedAudioId == 2 && it.selectedSubtitleId == 4 }
            }
            assertEquals("2", MPVLib.getPropertyString("aid"))
            assertEquals("4", MPVLib.getPropertyString("sid"))

            // 6-7. Emit repeated track-list and selection events for the same load; must not re-apply
            val tracksARepeated = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 2, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 5, type = "audio", lang = "spa", selected = false),
                    createTrackMap(id = 1, type = "sub", lang = "eng", selected = true),
                    createTrackMap(id = 4, type = "sub", lang = "fre", selected = false),
                    createTrackMap(id = 6, type = "sub", lang = "ger", selected = false),
                )
            )
            MPVLib.eventProperty("track-list", tracksA)
            MPVLib.eventProperty("track-list", tracksARepeated)
            MPVLib.eventProperty("aid", "1")
            MPVLib.eventProperty("sid", "1")
            MPVLib.eventProperty("track-list", tracksARepeated)
            MPVLib.eventProperty("aid", "2")
            MPVLib.eventProperty("sid", "4")
            withTimeout(2000) {
                viewModel.trackState.first {
                    it.audioTracks.size == 3 &&
                        it.subtitleTracks.size == 3 &&
                        it.selectedAudioId == 2 &&
                        it.selectedSubtitleId == 4
                }
            }
            assertEquals(2, MPVLib.setPropertyStringCalls.count { it == ("aid" to "2") })
            assertEquals(2, MPVLib.setPropertyStringCalls.count { it == ("sid" to "4") })
            assertEquals("2", MPVLib.getPropertyString("aid"))
            assertEquals("4", MPVLib.getPropertyString("sid"))

            // Verify a new file load performs its own restoration independently
            viewModel.loadFile(pathB)
            waitUntil {
                MPVLib.setPropertyStringCalls.any { it == ("aid" to "3") } &&
                    MPVLib.setPropertyStringCalls.any { it == ("sid" to "5") }
            }
            MPVLib.eventProperty("aid", "1")
            MPVLib.eventProperty("sid", "1")
            val tracksB = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "audio", lang = "eng", selected = true),
                    createTrackMap(id = 3, type = "audio", lang = "jpn", selected = false),
                    createTrackMap(id = 1, type = "sub", lang = "eng", selected = true),
                    createTrackMap(id = 5, type = "sub", lang = "fre", selected = false),
                )
            )
            MPVLib.eventProperty("track-list", tracksB)
            waitUntil {
                MPVLib.setPropertyStringCalls.count { it == ("aid" to "3") } == 2 &&
                    MPVLib.setPropertyStringCalls.count { it == ("sid" to "5") } == 2
            }
            assertEquals("3", MPVLib.getPropertyString("aid"))
            assertEquals("5", MPVLib.getPropertyString("sid"))
            assertEquals(2, MPVLib.setPropertyStringCalls.count { it == ("aid" to "2") })
            assertEquals(2, MPVLib.setPropertyStringCalls.count { it == ("sid" to "4") })
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun selectTracksDuringLoading_persistsToRoomAndOverridesSavedState() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val path = "/storage/emulated/0/Movies/loading_pick.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(
                PlaybackStateEntity(
                    videoPath = path,
                    positionSec = 30.0,
                    audioTrackId = 2,
                    subtitleTrackId = 4,
                )
            )
        }
        val (started, gate, completed) = fakeDao.gateRead(path)
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.setPropertyStringCalls.clear()

            viewModel.loadFile(path)
            withTimeout(2000) { started.await() }

            // User selects tracks while _restoreState is still Loading.
            viewModel.selectAudioTrack(7)
            viewModel.selectSubtitleTrack(9)
            assertEquals("7", MPVLib.getPropertyString("aid"))
            assertEquals("9", MPVLib.getPropertyString("sid"))

            // Finish Room read with old saved tracks (2/4) -> must NOT override user's selection.
            gate.complete(Unit)
            withTimeout(2000) { completed.await() }
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            waitUntil {
                MPVLib.executedCommands.any { it == listOf("seek", "30", "absolute+keyframes") }
            }
            assertEquals("7", MPVLib.getPropertyString("aid"))
            assertEquals("9", MPVLib.getPropertyString("sid"))

            // Verify manual selections persisted to Room using the path from Loading state.
            val persisted = fakeDao.getById(path)
            assertEquals(7, persisted?.audioTrackId)
            assertEquals(9, persisted?.subtitleTrackId)
            assertEquals(30.0, persisted?.positionSec ?: 0.0, 0.001)
        } finally {
            gate.complete(Unit)
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun restorePosition_confirmsAfterDuration_unlessUserSeeked() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val pathA = "/storage/emulated/0/Movies/duration_confirm_a.mkv"
        val pathB = "/storage/emulated/0/Movies/duration_confirm_b.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = pathA, positionSec = 90.0))
            seed(PlaybackStateEntity(videoPath = pathB, positionSec = 120.0))
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()

            // File A: no seek before file init/duration; single keyframe seek once initialized; late duration does not duplicate.
            viewModel.loadFile(pathA)
            delay(20)
            assertEquals(
                0,
                MPVLib.executedCommands.count { it == listOf("seek", "90", "absolute+keyframes") },
            )
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            waitUntil {
                MPVLib.executedCommands.count { it == listOf("seek", "90", "absolute+keyframes") } == 1
            }
            MPVLib.eventProperty("duration", 240.0)
            withTimeout(2000) { viewModel.playbackProgress.first { it.durationSec == 240.0 } }
            delay(30)
            assertEquals(
                1,
                MPVLib.executedCommands.count { it == listOf("seek", "90", "absolute+keyframes") },
            )

            // File B: duration alone also triggers the single keyframe restoration seek without duplicating on FILE_LOADED.
            viewModel.loadFile(pathB)
            MPVLib.eventProperty("duration", 300.0)
            waitUntil {
                MPVLib.executedCommands.count { it == listOf("seek", "120", "absolute+keyframes") } == 1
            }
            viewModel.seekTo(15.0)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            delay(30)
            assertEquals(
                1,
                MPVLib.executedCommands.count { it == listOf("seek", "120", "absolute+keyframes") },
            )
            assertTrue(MPVLib.executedCommands.any { it == listOf("seek", "15", "absolute+exact") })
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun saveCurrentProgress_doesNotOverwriteSavedPositionWithSubSecondPositionAfterRestore() = runBlocking {
        val context = createTestContext()
        val prefsRepo = UserPreferencesRepository(context)
        val path = "/storage/emulated/0/Movies/subsecond_after_restore.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = path, positionSec = 90.0))
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = TestScope(UnconfinedTestDispatcher())
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()

            viewModel.loadFile(path)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            waitUntil {
                MPVLib.executedCommands.count { it == listOf("seek", "90", "absolute+keyframes") } == 1
            }

            // Simulate playback reporting a near-zero (< 1.0s) position after the restore seek already applied.
            MPVLib.eventProperty("pause", false)
            waitUntil { viewModel.uiState.value.isPlaying == true }
            MPVLib.eventProperty("time-pos", 0.5)
            testScope.advanceTimeBy(30_000L)
            testScope.runCurrent()

            assertEquals(0, fakeDao.upsertCount)
            assertEquals(90.0, fakeDao.getById(path)?.positionSec ?: -1.0, 0.001)
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun testSelectSubtitleTrackPersistsEmbeddedAndOffButNotExternal() = runBlocking {
        val context = createTestContext()
        val fakeDao = FakePlaybackStateDao()
        val path = "/storage/emulated/0/Movies/ext_sub_persist.mkv"
        val prefsRepo = UserPreferencesRepository(context).apply {
            setPreferredAudioLang(null)
            setPreferredSubtitleLang("en")
        }
        val playbackRepo = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined)
        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = testScope,
            preferencesRepository = prefsRepo,
            playbackStateRepository = playbackRepo,
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            viewModel.loadFile(path)

            val trackListNode = MPVNode.ArrayNode(
                arrayOf(
                    createTrackMap(id = 1, type = "sub", lang = "eng", title = "Embedded Eng", selected = false, external = false),
                    createTrackMap(id = 2, type = "sub", title = "external.srt", selected = false, external = true),
                )
            )
            MPVLib.eventProperty("track-list", trackListNode)

            // 1. Selecting an embedded subtitle track persists its ID
            viewModel.selectSubtitleTrack(1)
            assertEquals("1", MPVLib.getPropertyString("sid"))
            waitUntil { fakeDao.getById(path)?.subtitleTrackId == 1 }
            val upsertsAfterEmbedded = fakeDao.upsertCount

            // 2. Selecting an external subtitle track dispatches sid but does NOT persist its ID
            viewModel.selectSubtitleTrack(2)
            assertEquals("2", MPVLib.getPropertyString("sid"))
            MPVLib.eventProperty("sid", "2")
            delay(50)
            assertEquals(upsertsAfterEmbedded, fakeDao.upsertCount)
            assertEquals(1, fakeDao.getById(path)?.subtitleTrackId)

            // 3. Manual-selection guard remains active after selecting the external track
            // (preferred language "en" matching embedded track 1 must not override track 2)
            viewModel.commitSubtitleLang("en")
            delay(50)
            assertEquals("2", MPVLib.getPropertyString("sid"))
            assertEquals(upsertsAfterEmbedded, fakeDao.upsertCount)

            // 4. Turning subtitles Off (null) persists null
            viewModel.selectSubtitleTrack(null)
            assertEquals("no", MPVLib.getPropertyString("sid"))
            waitUntil { fakeDao.upsertCount == upsertsAfterEmbedded + 1 }
            assertNull(fakeDao.getById(path)?.subtitleTrackId)
        } finally {
            testScope.cancel()
            viewModel.engine.destroy()
        }
    }

    companion object {
        private val testCounter = AtomicInteger(0)
    }
}

