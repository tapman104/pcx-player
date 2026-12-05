package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class DecoderModeTest {

    private val testCounter = AtomicInteger(0)

    private fun createTestContext(): ContextWrapper {
        val id = testCounter.incrementAndGet()
        val testDir = File(System.getProperty("java.io.tmpdir"), "test_dec_${System.currentTimeMillis()}_$id").apply { mkdirs() }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = testDir
            override fun getCacheDir(): File = testDir
            override fun getDataDir(): File = testDir
        }
    }

    @Before
    fun setUp() = runBlocking {
        MPVLib.clearObservers()
        MPVLib.setOptionStringCalls.clear()
        MPVLib.setPropertyStringCalls.clear()
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)
        repo.setDecoderMode(DecoderMode.HW_PLUS)
    }

    @Test
    fun testDecoderDisplayNames() {
        assertEquals("HW+", DecoderMode.HW_PLUS.displayName)
        assertEquals("HW", DecoderMode.HW.displayName)
        assertEquals("SW", DecoderMode.SW.displayName)
    }

    @Test
    fun testEachModeMapsToCorrectMpvOption() {
        assertEquals("mediacodec", MpvOptionsConfigurator.hwdecOptionValue(DecoderMode.HW_PLUS))
        assertEquals("mediacodec-copy", MpvOptionsConfigurator.hwdecOptionValue(DecoderMode.HW))
        assertEquals("no", MpvOptionsConfigurator.hwdecOptionValue(DecoderMode.SW))
    }

    @Test
    fun testAllThreeModesSavedAndRestored() = runBlocking {
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)

        // Reset and verify HW_PLUS
        repo.setDecoderMode(DecoderMode.HW_PLUS)
        assertEquals(DecoderMode.HW_PLUS, repo.decoderMode.first { it == DecoderMode.HW_PLUS })

        // Save and restore HW
        repo.setDecoderMode(DecoderMode.HW)
        assertEquals(DecoderMode.HW, repo.decoderMode.first { it == DecoderMode.HW })

        // Save and restore SW
        repo.setDecoderMode(DecoderMode.SW)
        assertEquals(DecoderMode.SW, repo.decoderMode.first { it == DecoderMode.SW })

        // Save and restore HW_PLUS
        repo.setDecoderMode(DecoderMode.HW_PLUS)
        assertEquals(DecoderMode.HW_PLUS, repo.decoderMode.first { it == DecoderMode.HW_PLUS })
    }

    @Test
    fun testMpvOptionsConfiguratorConfiguresHwdecCorrectly() {
        val context = createTestContext()
        val configurator = MpvOptionsConfigurator(context)

        for (mode in DecoderMode.entries) {
            MPVLib.setOptionStringCalls.clear()
            configurator.configure(MpvOptions(hardwareDecoding = mode))
            val expectedOption = MpvOptionsConfigurator.hwdecOptionValue(mode)
            assertTrue(
                "Configurator must set hwdec=$expectedOption for $mode",
                MPVLib.setOptionStringCalls.contains("hwdec" to expectedOption)
            )
        }
    }

    @Test
    fun testEngineSetDecoderModeAppliesRuntimeProperty() {
        val context = createTestContext()
        val eventHandler = EngineEventHandler()
        val engine = MpvEngine(context, eventHandler)

        engine.initialize(
            configDir = "/tmp/config",
            cacheDir = "/tmp/cache",
            options = MpvOptions(hardwareDecoding = DecoderMode.HW_PLUS),
        )

        assertEquals(EngineStatus.Ready, engine.status.value)

        for (mode in DecoderMode.entries) {
            engine.setDecoderMode(mode)
            val expectedValue = MpvOptionsConfigurator.hwdecOptionValue(mode)
            assertEquals(
                expectedValue,
                MPVLib.setPropertiesString["hwdec"]
            )
        }

        engine.destroy()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5000, condition: suspend () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                throw AssertionError("Condition not met within ${timeoutMs}ms")
            }
            kotlinx.coroutines.delay(10)
        }
    }

    @Test
    fun testSingleSourceOfTruthBetweenScreensAndPlayerViewModel() = runBlocking {
        val context = createTestContext()
        val repo = UserPreferencesRepository(context)

        // 1. User selects HW in main settings
        repo.setDecoderMode(DecoderMode.HW)

        val testScope = CoroutineScope(Dispatchers.Unconfined)
        val viewModel = PlayerViewModel(context, coroutineScope = testScope, preferencesRepository = repo)

        // Keep active subscriber on decoderMode StateFlow (as Compose UI does via collectAsState)
        val subscriptionJob = testScope.launch { viewModel.decoderMode.collect {} }

        try {
            waitUntil { viewModel.engine.status.value is EngineStatus.Ready }
            waitUntil { viewModel.decoderMode.value == DecoderMode.HW }
            waitUntil { MPVLib.setPropertiesString["hwdec"] == "mediacodec-copy" }
            assertEquals(DecoderMode.HW, viewModel.decoderMode.value)
            assertEquals("mediacodec-copy", MPVLib.setPropertiesString["hwdec"])

            // 2. User changes to HW+ in player menu (MoreOptionsSheet)
            viewModel.setDecoderMode(DecoderMode.HW_PLUS)

            // Single source of truth: repository and viewModel both update to HW_PLUS
            waitUntil { repo.decoderMode.first() == DecoderMode.HW_PLUS }
            waitUntil { viewModel.decoderMode.value == DecoderMode.HW_PLUS }
            waitUntil { MPVLib.setPropertiesString["hwdec"] == "mediacodec" }
            // Engine runtime property was updated on the fly
            assertEquals("mediacodec", MPVLib.setPropertiesString["hwdec"])

            // 3. User changes to SW in player menu
            viewModel.setDecoderMode(DecoderMode.SW)
            waitUntil { repo.decoderMode.first() == DecoderMode.SW }
            waitUntil { viewModel.decoderMode.value == DecoderMode.SW }
            waitUntil { MPVLib.setPropertiesString["hwdec"] == "no" }
            assertEquals("no", MPVLib.setPropertiesString["hwdec"])
        } finally {
            subscriptionJob.cancel()
            viewModel.engine.destroy()
        }
    }
}
