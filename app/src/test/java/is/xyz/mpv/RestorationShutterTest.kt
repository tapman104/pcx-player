package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import `is`.xyz.mpv.feature.room.PlaybackStateDao
import `is`.xyz.mpv.feature.room.PlaybackStateEntity
import `is`.xyz.mpv.feature.room.PlaybackStateRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RestorationShutterTest {

    private class FakePlaybackStateDao : PlaybackStateDao {
        private val store = mutableMapOf<String, PlaybackStateEntity>()
        private val readGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val readStarted = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val readCompleted = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun getById(videoPath: String): PlaybackStateEntity? {
            readStarted.remove(videoPath)?.complete(Unit)
            readGates.remove(videoPath)?.await()
            val result = store[videoPath]
            readCompleted.remove(videoPath)?.complete(Unit)
            return result
        }

        override suspend fun upsert(state: PlaybackStateEntity) {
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
            "test_shutter_${System.currentTimeMillis()}_$id",
        ).apply { mkdirs() }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = testDir
            override fun getCacheDir(): File = testDir
            override fun getDataDir(): File = testDir
        }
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
    fun shutterTurnsOnAtLoadFileAndOffOnFirstPlaybackRestart() = runBlocking {
        val context = createTestContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = scope,
            preferencesRepository = UserPreferencesRepository(context),
            playbackStateRepository = PlaybackStateRepository(context, FakePlaybackStateDao(), Dispatchers.Unconfined),
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            viewModel.loadFile("/storage/emulated/0/Movies/fresh.mkv")
            assertTrue(viewModel.isShutterVisible.value)

            // Pause/track-list and FILE_LOADED alone must not dismiss the shutter
            MPVLib.eventProperty("pause", false)
            assertFalse(viewModel.isLoadingNewFile.value)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            delay(20)
            assertTrue(viewModel.isShutterVisible.value)

            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            waitUntil { !viewModel.isShutterVisible.value }
            assertFalse(viewModel.isShutterVisible.value)
        } finally {
            scope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun restoreSeekUsesKeyframesOnceWithoutDuplicatingOnLateDuration() = runBlocking {
        val context = createTestContext()
        val path = "/storage/emulated/0/Movies/saved.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = path, positionSec = 90.0))
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = scope,
            preferencesRepository = UserPreferencesRepository(context),
            playbackStateRepository = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined),
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()

            viewModel.loadFile(path)
            delay(20)
            assertTrue(MPVLib.executedCommands.none { it.firstOrNull() == "seek" })

            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            waitUntil {
                MPVLib.executedCommands.count { it == listOf("seek", "90", "absolute+keyframes") } == 1
            }

            // Late duration must not trigger a duplicate seek
            MPVLib.eventProperty("duration", 300.0)
            withTimeout(2000) { viewModel.playbackProgress.first { it.durationSec == 300.0 } }
            delay(20)
            assertEquals(1, MPVLib.executedCommands.count { it.firstOrNull() == "seek" })
            assertEquals(listOf("seek", "90", "absolute+keyframes"), MPVLib.executedCommands.single { it.firstOrNull() == "seek" })

            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            waitUntil { !viewModel.isShutterVisible.value }
            assertFalse(viewModel.isShutterVisible.value)
        } finally {
            scope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun newFileLoad_bumpsGenerationAndIgnoresStaleRestore() = runBlocking {
        val context = createTestContext()
        val pathA = "/storage/emulated/0/Movies/old_a.mkv"
        val pathB = "/storage/emulated/0/Movies/new_b.mkv"
        val fakeDao = FakePlaybackStateDao().apply {
            seed(PlaybackStateEntity(videoPath = pathA, positionSec = 50.0))
            seed(PlaybackStateEntity(videoPath = pathB, positionSec = 150.0))
        }
        val (startedA, gateA, completedA) = fakeDao.gateRead(pathA)
        val (startedB, gateB, completedB) = fakeDao.gateRead(pathB)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = scope,
            preferencesRepository = UserPreferencesRepository(context),
            playbackStateRepository = PlaybackStateRepository(context, fakeDao, Dispatchers.Unconfined),
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            MPVLib.executedCommands.clear()

            viewModel.loadFile(pathA)
            withTimeout(2000) { startedA.await() }
            val genA = viewModel.eventHandler.lifecycleState.value.loadGeneration

            viewModel.loadFile(pathB)
            withTimeout(2000) { startedB.await() }
            assertTrue(viewModel.eventHandler.lifecycleState.value.loadGeneration > genA)
            assertTrue(viewModel.isShutterVisible.value)

            gateA.complete(Unit)
            withTimeout(2000) { completedA.await() }
            delay(20)
            assertTrue(MPVLib.executedCommands.none { it.firstOrNull() == "seek" })

            gateB.complete(Unit)
            withTimeout(2000) { completedB.await() }
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            waitUntil {
                MPVLib.executedCommands.any { it == listOf("seek", "150", "absolute+keyframes") }
            }
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            waitUntil { !viewModel.isShutterVisible.value }
            assertFalse(viewModel.isShutterVisible.value)
        } finally {
            gateA.complete(Unit)
            gateB.complete(Unit)
            scope.cancel()
            viewModel.engine.destroy()
        }
    }

    @Test
    fun endFile_dismissesShutterSoScreenCannotStayBlack() = runBlocking {
        val context = createTestContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(
            appContext = context,
            coroutineScope = scope,
            preferencesRepository = UserPreferencesRepository(context),
            playbackStateRepository = PlaybackStateRepository(context, FakePlaybackStateDao(), Dispatchers.Unconfined),
        )

        try {
            withTimeout(2000) { viewModel.engine.status.first { it is EngineStatus.Ready } }
            viewModel.loadFile("/storage/emulated/0/Movies/broken.mkv")
            assertTrue(viewModel.isShutterVisible.value)

            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
            waitUntil { !viewModel.isShutterVisible.value }
            assertFalse(viewModel.isShutterVisible.value)
        } finally {
            scope.cancel()
            viewModel.engine.destroy()
        }
    }

    companion object {
        private val testCounter = AtomicInteger(0)
    }
}
