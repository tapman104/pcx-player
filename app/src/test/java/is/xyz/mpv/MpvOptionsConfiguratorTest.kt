package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class MpvOptionsConfiguratorTest {

    private fun createTestContext(): ContextWrapper {
        val id = testCounter.incrementAndGet()
        val testDir = File(
            System.getProperty("java.io.tmpdir"),
            "test_opts_${System.currentTimeMillis()}_$id"
        ).apply { mkdirs() }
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
    fun releaseConfigOverridesNativeMsgLevelToWarnBeforeInit() {
        val context = createTestContext()
        val configurator = MpvOptionsConfigurator(context, isDebugBuild = false)
        val engine = object : MpvEngine(context, EngineEventHandler()) {
            override fun initOptions(options: MpvOptions) {
                configurator.configure(options)
            }
        }

        engine.initialize(
            configDir = "/tmp/config",
            cacheDir = "/tmp/cache",
            options = MpvOptions(),
        )

        val preInitOptions = MPVLib.setOptionStringCalls.take(MPVLib.optionsBeforeInitCount)
        assertTrue(
            "Release builds must set msg-level=all=warn before MPVLib.init()",
            preInitOptions.contains("msg-level" to MpvOptionsConfigurator.RELEASE_MPV_MSG_LEVEL)
        )
        assertTrue(preInitOptions.contains("vo" to "gpu"))
        assertTrue(preInitOptions.contains("hwdec" to "mediacodec"))
        assertTrue(preInitOptions.contains("ao" to "audiotrack,opensles"))

        engine.destroy()
    }

    @Test
    fun debugConfigPreservesNativeMsgLevel() {
        val context = createTestContext()
        val configurator = MpvOptionsConfigurator(context, isDebugBuild = true)

        configurator.configure(MpvOptions())

        assertFalse(
            "Debug builds must not override native msg-level",
            MPVLib.setOptionStringCalls.any { it.first == "msg-level" }
        )
        assertEquals("gpu", MPVLib.setOptionStringCalls.first { it.first == "vo" }.second)
    }

    companion object {
        private val testCounter = AtomicInteger(0)
    }
}
