package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MpvBuiltInProfilesTest {

    private fun createTestContext(): ContextWrapper {
        val id = testCounter.incrementAndGet()
        val testDir = File(System.getProperty("java.io.tmpdir"), "test_prof_${System.currentTimeMillis()}_$id").apply { mkdirs() }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = testDir
            override fun getCacheDir(): File = testDir
            override fun getDataDir(): File = testDir
        }
    }

    @Before
    fun setUp() {
        MPVLib.clearObservers()
    }

    @Test
    fun testDefaultProfileResolvesWhenNullOrEmpty() {
        val nullResult = MpvBuiltInProfiles.fromId(null)
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, nullResult)
        assertEquals("mpv_default", nullResult.id)
        assertNull(nullResult.videoScale)
        assertNull(nullResult.videoDownscale)

        val emptyResult = MpvBuiltInProfiles.fromId("")
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, emptyResult)
    }

    @Test
    fun testInvalidStoredIdFallsBackSafelyToDefault() {
        val invalidResult = MpvBuiltInProfiles.fromId("unknown_custom_id_123")
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, invalidResult)
        assertEquals("mpv_default", invalidResult.id)
        assertNull(invalidResult.videoScale)
        assertNull(invalidResult.videoDownscale)

        // Legacy profile IDs migrate cleanly
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, MpvBuiltInProfiles.fromId("default"))
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, MpvBuiltInProfiles.fromId("custom"))
        assertEquals(MpvBuiltInProfiles.FAST, MpvBuiltInProfiles.fromId("mobile_performance"))
    }

    @Test
    fun testAllBuiltInProfilesExistWithDistinctIdsAndOptions() {
        val profiles = MpvBuiltInProfiles.ALL
        assertEquals(4, profiles.size)

        val ids = profiles.map { it.id }
        assertEquals(4, ids.distinct().size)

        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, MpvBuiltInProfiles.fromId("mpv_default"))
        assertEquals(MpvBuiltInProfiles.FAST, MpvBuiltInProfiles.fromId("fast"))
        assertEquals(MpvBuiltInProfiles.BALANCED, MpvBuiltInProfiles.fromId("balanced"))
        assertEquals(MpvBuiltInProfiles.HIGH_QUALITY, MpvBuiltInProfiles.fromId("high_quality"))

        // MPV Default leaves optional scaling unset
        assertNull(MpvBuiltInProfiles.MPV_DEFAULT.videoScale)
        assertNull(MpvBuiltInProfiles.MPV_DEFAULT.videoDownscale)

        // Fast uses bilinear scaling for upscaling and downscaling
        assertEquals("bilinear", MpvBuiltInProfiles.FAST.videoScale)
        assertEquals("bilinear", MpvBuiltInProfiles.FAST.videoDownscale)

        // Balanced uses mitchell scaling for upscaling and downscaling
        assertEquals("mitchell", MpvBuiltInProfiles.BALANCED.videoScale)
        assertEquals("mitchell", MpvBuiltInProfiles.BALANCED.videoDownscale)

        // High Quality uses ewa_lanczossharp scaling and leaves downscaling at MPV default
        assertEquals("ewa_lanczossharp", MpvBuiltInProfiles.HIGH_QUALITY.videoScale)
        assertNull(MpvBuiltInProfiles.HIGH_QUALITY.videoDownscale)
    }

    @Test
    fun testUserPreferencesRepositoryDefaultAndPersistence() = runBlocking {
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)

        // 1. Initial / default read
        assertEquals("mpv_default", repo.playbackProfileId.first())
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, repo.playbackProfile.first())

        // 2. Persist valid profile
        repo.setPlaybackProfileId("high_quality")
        assertEquals("high_quality", repo.playbackProfileId.first())
        assertEquals(MpvBuiltInProfiles.HIGH_QUALITY, repo.playbackProfile.first())

        // 3. Persist fast profile
        repo.setPlaybackProfileId("fast")
        assertEquals("fast", repo.playbackProfileId.first())
        assertEquals(MpvBuiltInProfiles.FAST, repo.playbackProfile.first())

        // 4. Stored invalid ID falls back safely to MPV Default
        repo.setPlaybackProfileId("corrupted_profile_value")
        assertEquals("mpv_default", repo.playbackProfileId.first())
        assertEquals(MpvBuiltInProfiles.MPV_DEFAULT, repo.playbackProfile.first())
    }

    @Test
    fun testProfileOptionsReachConfiguratorAndAreAppliedBeforeMpvLibInit() {
        val context = createTestContext()
        val eventHandler = EngineEventHandler()
        val engine = MpvEngine(context, eventHandler)

        val profile = MpvBuiltInProfiles.HIGH_QUALITY
        engine.initialize(
            configDir = "/tmp/config",
            cacheDir = "/tmp/cache",
            options = MpvOptions(
                videoScale = profile.videoScale,
                videoDownscale = profile.videoDownscale,
            ),
        )

        assertEquals(EngineStatus.Ready, engine.status.value)
        assertTrue("MPVLib.init() must have been called", MPVLib.isInitialized)

        val optionCalls = MPVLib.setOptionStringCalls.toList()
        assertTrue("Options must have been configured before init", MPVLib.optionsBeforeInitCount > 0)

        // High Quality scaling + default renderer/decoder options
        assertTrue("vo=gpu must be set", optionCalls.contains("vo" to "gpu"))
        assertTrue("scale=ewa_lanczossharp must be set", optionCalls.contains("scale" to "ewa_lanczossharp"))
        assertFalse("dscale should not be set when videoDownscale is null", optionCalls.any { it.first == "dscale" })
        assertTrue("hwdec=mediacodec must be set", optionCalls.contains("hwdec" to "mediacodec"))

        // Hardcoded options remain unconditionally present
        assertTrue("profile=fast must be unconditionally set", optionCalls.contains("profile" to "fast"))
        assertTrue("gpu-context=android must be set", optionCalls.contains("gpu-context" to "android"))
        assertTrue("opengl-es=yes must be set", optionCalls.contains("opengl-es" to "yes"))

        engine.destroy()
    }

    @Test
    fun testFastProfileOptionsReachMpv() {
        val context = createTestContext()
        val eventHandler = EngineEventHandler()
        val engine = MpvEngine(context, eventHandler)

        val profile = MpvBuiltInProfiles.FAST
        engine.initialize(
            configDir = "/tmp/config",
            cacheDir = "/tmp/cache",
            options = MpvOptions(
                videoScale = profile.videoScale,
                videoDownscale = profile.videoDownscale,
            ),
        )

        assertEquals(EngineStatus.Ready, engine.status.value)
        val optionCalls = MPVLib.setOptionStringCalls.toList()

        assertTrue("vo=gpu must be set", optionCalls.contains("vo" to "gpu"))
        assertTrue("scale=bilinear must be set", optionCalls.contains("scale" to "bilinear"))
        assertTrue("dscale=bilinear must be set", optionCalls.contains("dscale" to "bilinear"))
        assertTrue("hwdec=mediacodec must be set", optionCalls.contains("hwdec" to "mediacodec"))

        engine.destroy()
    }

    @Test
    fun testBalancedOptionsReachesMpv() {
        val context = createTestContext()
        val eventHandler = EngineEventHandler()
        val engine = MpvEngine(context, eventHandler)

        val profile = MpvBuiltInProfiles.BALANCED
        engine.initialize(
            configDir = "/tmp/config",
            cacheDir = "/tmp/cache",
            options = MpvOptions(
                videoScale = profile.videoScale,
                videoDownscale = profile.videoDownscale,
            ),
        )

        assertEquals(EngineStatus.Ready, engine.status.value)
        val optionCalls = MPVLib.setOptionStringCalls.toList()

        assertTrue("vo=gpu must be set", optionCalls.contains("vo" to "gpu"))
        assertTrue("scale=mitchell must be set", optionCalls.contains("scale" to "mitchell"))
        assertTrue("dscale=mitchell must be set", optionCalls.contains("dscale" to "mitchell"))
        assertTrue("hwdec=mediacodec must be set", optionCalls.contains("hwdec" to "mediacodec"))

        engine.destroy()
    }

    @Test
    fun testPlayerViewModelInitializesWithActiveProfileOptions() = runBlocking {
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)
        repo.setPlaybackProfileId("high_quality")

        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope, preferencesRepository = repo)

        withTimeout(2000) {
            viewModel.engine.status.first { it is EngineStatus.Ready }
        }

        assertTrue("Engine must be ready", viewModel.engine.isReady)
        assertTrue("MPVLib.init must have been called", MPVLib.isInitialized)

        val optionCalls = MPVLib.setOptionStringCalls.toList()
        assertTrue("vo=gpu must have been set from selected renderer", optionCalls.contains("vo" to "gpu"))
        assertTrue("scale=ewa_lanczossharp must have been set from selected profile", optionCalls.contains("scale" to "ewa_lanczossharp"))

        viewModel.engine.destroy()
    }

    @Test
    fun testPlayerViewModelDoesNotLogSuccessWhenInitFails() = runBlocking {
        val context = createTestContext()
        MPVLib.simulateInitFailure = true
        AppLogger.clear()

        try {
            val testScope = CoroutineScope(Dispatchers.Unconfined)
            val viewModel = PlayerViewModel(context, coroutineScope = testScope)

            withTimeout(2000) {
                viewModel.engine.status.first { it is EngineStatus.Failed }
            }
            withTimeout(2000) {
                while (AppLogger.getLogs().none { it.message.contains("Engine init failed") }) {
                    kotlinx.coroutines.delay(10)
                }
            }

            assertFalse("Engine must not be ready", viewModel.engine.isReady)
            val successLogs = AppLogger.getLogs().filter { it.message.contains("Engine init success") }
            assertTrue("Must not log init success when engine is not ready", successLogs.isEmpty())
            val errorLogs = AppLogger.getLogs().filter { it.message.contains("Engine init failed") }
            assertTrue("Must log init failure", errorLogs.isNotEmpty())
        } finally {
            MPVLib.simulateInitFailure = false
        }
    }

    @Test
    fun testEngineLifecycleAndPlaybackFunctionalityPreserved() {
        val context = createTestContext()
        val eventHandler = EngineEventHandler()
        val engine = MpvEngine(context, eventHandler)

        val profile = MpvBuiltInProfiles.BALANCED
        engine.initialize(
            configDir = "/tmp/config",
            cacheDir = "/tmp/cache",
            options = MpvOptions(
                videoScale = profile.videoScale,
                videoDownscale = profile.videoDownscale,
            ),
        )
        assertEquals(EngineStatus.Ready, engine.status.value)

        // Attach surface
        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)
        assertTrue(engine.isSurfaceAttached)

        // Play file
        engine.playFile("/path/to/movie.mkv")
        assertTrue(MPVLib.loadedFiles.contains("/path/to/movie.mkv"))

        // Seek
        engine.seekTo(42.0)
        assertEquals(listOf("seek", "42", "absolute+exact"), MPVLib.executedCommands.last())

        // Destroy
        engine.destroy()
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    companion object {
        private val testCounter = AtomicInteger(0)
    }
}
