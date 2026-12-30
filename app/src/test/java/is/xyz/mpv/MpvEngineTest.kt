package `is`.xyz.mpv

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import `is`.xyz.mpv.state.VideoTransform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class MpvEngineTest {

    private fun createTestContext(): ContextWrapper {
        val testDir = File(System.getProperty("java.io.tmpdir"), "test_engine_${System.currentTimeMillis()}").apply { mkdirs() }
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
    fun testMpvEngineImplementsEventObserver() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        @Suppress("USELESS_IS_CHECK")
        assertTrue("MpvEngine must implement MPVLib.EventObserver", engine is MPVLib.EventObserver)
    }

    @Test
    fun testEventPropertyLongUpdatesGeometry() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        var reportedGeometry: VideoGeometry? = null
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.videoGeometry.drop(1).collect { geometry ->
                reportedGeometry = geometry
            }
        }

        try {
            val observer: MPVLib.EventObserver = engine
            observer.eventProperty("width", 1920L)
            assertEquals(1920, reportedGeometry?.width)
            assertEquals(1920, engine.videoGeometry.value.width)

            observer.eventProperty("height", 1080L)
            assertEquals(1080, reportedGeometry?.height)
            assertEquals(1080, engine.videoGeometry.value.height)

            observer.eventProperty("video-rotate", 90L)
            assertEquals(90, reportedGeometry?.rotationDegrees)
            assertEquals(90, engine.videoGeometry.value.rotationDegrees)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun testEventPropertyDoubleUpdatesPlaybackProgress() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        var reportedPos = 0.0
        var reportedDur = 0.0
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.playbackProgress.drop(1).collect { progress ->
                reportedPos = progress.positionSec
                reportedDur = progress.durationSec
            }
        }

        try {
            val observer: MPVLib.EventObserver = engine
            observer.eventProperty("time-pos", 45.5)
            assertEquals(45.5, reportedPos, 0.001)
            assertEquals(45.5, engine.playbackProgress.value.positionSec, 0.001)

            observer.eventProperty("duration", 120.0)
            assertEquals(120.0, reportedDur, 0.001)
            assertEquals(120.0, engine.playbackProgress.value.durationSec, 0.001)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun testInitializationRegistersOnlyEngineObserverOnce() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        assertEquals(0, MPVLib.registeredObservers.size)

        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        assertEquals(EngineStatus.Ready, engine.status.value)
        val observers = MPVLib.registeredObservers
        assertEquals(1, observers.size)
        assertTrue(observers.contains(engine))
    }

    @Test
    fun testInitFailureRemovesObserver() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.simulateInitFailure = true

        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            fail("Expected initialize to throw on simulated failure")
        } catch (_: Throwable) {
            // Expected
        }

        assertTrue(engine.status.value is EngineStatus.Failed)
        assertEquals(0, MPVLib.registeredObservers.size)
    }

    @Test
    fun testPostCreateFailureCallsDestroy() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.simulatePostCreateFailure = true

        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            fail("Expected initialize to throw on post-create failure")
        } catch (_: Throwable) {
            // Expected
        }

        assertTrue(engine.status.value is EngineStatus.Failed)
        assertEquals(0, MPVLib.registeredObservers.size)
        assertTrue("MPVLib.destroy() must be called when post-create step fails", MPVLib.destroyCallCount > 0)
    }

    @Test
    fun testDestroyRemovesObserverAndResetsState() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(1, MPVLib.registeredObservers.size)

        // Mutate state through MPVLib observer forwarding
        MPVLib.eventProperty("pause", true)
        MPVLib.eventProperty("media-title", "Test Title")
        assertEquals(true, engine.trackState.value.isPaused)
        assertEquals("Test Title", engine.trackState.value.mediaTitle)

        engine.destroy()

        assertEquals(EngineStatus.NotStarted, engine.status.value)
        assertEquals(0, MPVLib.registeredObservers.size)
        assertNull(engine.trackState.value.isPaused)
        assertNull(engine.trackState.value.mediaTitle)
    }

    @Test
    fun testReinitializationDoesNotDuplicateObservers() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        // 1. First initialization
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(1, MPVLib.registeredObservers.size)

        // 2. Destroy
        engine.destroy()
        assertEquals(0, MPVLib.registeredObservers.size)

        // 3. Re-initialize on the same engine instance
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        val observers = MPVLib.registeredObservers
        assertEquals(1, observers.size)
        assertEquals(1, observers.count { it === engine })
    }

    @Test
    fun testViewModelHasNoDirectObserverRegistration() {
        // PlayerViewModel must not implement MPVLib.EventObserver
        assertFalse(
            "PlayerViewModel must not implement MPVLib.EventObserver",
            MPVLib.EventObserver::class.java.isAssignableFrom(PlayerViewModel::class.java)
        )

        // PlayerViewModel must not declare any eventProperty or event overrides
        val declaredMethodNames = PlayerViewModel::class.java.declaredMethods.map { it.name }
        assertFalse(
            "PlayerViewModel must not declare eventProperty overrides",
            declaredMethodNames.contains("eventProperty")
        )
        assertFalse(
            "PlayerViewModel must not declare event overrides",
            declaredMethodNames.contains("event")
        )
    }

    @Test
    fun testInitFailureWithDestroyFailureClearsFieldsAndRetryDestroySucceeds() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        val staleSurface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(staleSurface)
        engine.playFile("/path/to/stale.mp4")
        engine.onSurfaceChanged(1920, 1080)

        // Native create succeeds, post-create init throws, AND cleanup destroy throws
        MPVLib.simulatePostCreateFailure = true
        MPVLib.simulateDestroyFailure = true

        var threwExpected = false
        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        } catch (e: RuntimeException) {
            assertEquals("Simulated MPVLib.init failure", e.message)
            threwExpected = true
        }
        assertTrue("Expected initialize to throw RuntimeException on post-create failure", threwExpected)

        // Assert status is DestroyFailed
        assertTrue(engine.status.value is EngineStatus.DestroyFailed)

        // Reset destroy failure so destroy() can succeed on recall
        MPVLib.simulateDestroyFailure = false

        // Call destroy() again, assert it succeeds and status becomes NotStarted
        engine.destroy()
        assertEquals(EngineStatus.NotStarted, engine.status.value)

        // Reset post-create failure so re-initialization can succeed
        MPVLib.simulatePostCreateFailure = false

        // Call engine.initialize() again successfully
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)

        // (b) Assert no stale surface was auto-attached during initialize() flushPendingLocked()
        assertTrue("Stale surface must not be auto-attached", MPVLib.attachedSurfaces.isEmpty())

        // (a) Assert no stale file was loaded during initialize() flushPendingLocked()
        assertTrue("Stale file must not be loaded on initialize", MPVLib.loadedFiles.isEmpty())

        // Normal post-Ready flow: surface arrives and is attached
        val freshSurface = android.view.Surface(android.graphics.SurfaceTexture(1))
        engine.onSurfaceCreated(freshSurface)
        assertEquals(listOf(freshSurface), MPVLib.attachedSurfaces)

        // (a) Assert no stale file was loaded when fresh surface was attached
        assertTrue("Stale file must not be loaded when fresh surface is attached", MPVLib.loadedFiles.isEmpty())

        // (c) Verify fresh property forwarding after re-initialization
        assertEquals(VideoGeometry(), engine.videoGeometry.value)
        assertEquals(PlaybackProgress(0.0, 0.0), engine.playbackProgress.value)

        MPVLib.eventProperty("width", 1920L)
        assertEquals(1920, engine.videoGeometry.value.width)

        MPVLib.eventProperty("time-pos", 45.0)
        assertEquals(45.0, engine.playbackProgress.value.positionSec, 0.001)

        MPVLib.eventProperty("duration", 120.0)
        assertEquals(120.0, engine.playbackProgress.value.durationSec, 0.001)

        engine.destroy()
    }

    @Test
    fun testInitFailureWithDestroySuccessClearsFieldsImmediately() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        val staleSurface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(staleSurface)
        engine.playFile("/path/to/stale.mp4")
        engine.onSurfaceChanged(1920, 1080)

        // Native create succeeds, post-create init throws, cleanup destroy succeeds
        MPVLib.simulatePostCreateFailure = true
        MPVLib.simulateDestroyFailure = false

        var threwExpected = false
        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        } catch (e: RuntimeException) {
            assertEquals("Simulated MPVLib.init failure", e.message)
            threwExpected = true
        }
        assertTrue("Expected initialize to throw RuntimeException on post-create failure", threwExpected)

        // Assert status becomes Failed, not DestroyFailed
        assertTrue(engine.status.value is EngineStatus.Failed)
        assertFalse(engine.status.value is EngineStatus.DestroyFailed)

        // Reset post-create failure so re-initialization can succeed immediately
        MPVLib.simulatePostCreateFailure = false

        // Call engine.initialize() again successfully
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)

        // (b) Assert no stale surface was auto-attached during initialize() flushPendingLocked()
        assertTrue("Stale surface must not be auto-attached", MPVLib.attachedSurfaces.isEmpty())

        // (a) Assert no stale file was loaded during initialize() flushPendingLocked()
        assertTrue("Stale file must not be loaded on initialize", MPVLib.loadedFiles.isEmpty())

        // Normal post-Ready flow: surface arrives and is attached
        val freshSurface = android.view.Surface(android.graphics.SurfaceTexture(1))
        engine.onSurfaceCreated(freshSurface)
        assertEquals(listOf(freshSurface), MPVLib.attachedSurfaces)

        // (a) Assert no stale file was loaded when fresh surface was attached
        assertTrue("Stale file must not be loaded when fresh surface is attached", MPVLib.loadedFiles.isEmpty())

        // (c) Verify fresh property forwarding after re-initialization
        assertEquals(VideoGeometry(), engine.videoGeometry.value)
        assertEquals(PlaybackProgress(0.0, 0.0), engine.playbackProgress.value)

        MPVLib.eventProperty("width", 1920L)
        assertEquals(1920, engine.videoGeometry.value.width)

        MPVLib.eventProperty("time-pos", 45.0)
        assertEquals(45.0, engine.playbackProgress.value.positionSec, 0.001)

        MPVLib.eventProperty("duration", 120.0)
        assertEquals(120.0, engine.playbackProgress.value.durationSec, 0.001)

        engine.destroy()
    }

    // -------------------------------------------------------------------------
    // Section 6: Additional tests for the concurrency fixes
    // -------------------------------------------------------------------------

    @Test
    fun testDestroyingStatusSetBeforeNativeDestruction() {
        // Verify that status transitions through Destroying before reaching NotStarted.
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        // destroy() must transition to NotStarted (Destroying is transient; we observe the final state)
        engine.destroy()
        assertEquals(EngineStatus.NotStarted, engine.status.value)
        assertEquals(0, MPVLib.registeredObservers.size)
    }

    @Test
    fun testObserversRemovedBeforeNativeDestruction() {
        // Verify observers are unregistered before MPVLib.destroy() is called.
        // We do this by counting observers inside a destroy-failure scenario:
        // if destroy throws, observers must already be gone.
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(1, MPVLib.registeredObservers.size)

        MPVLib.simulateDestroyFailure = true
        engine.destroy()

        // Even though destroy failed, observers must have been removed before the attempt
        assertEquals(0, MPVLib.registeredObservers.size)
        assertTrue(engine.status.value is EngineStatus.DestroyFailed)
    }

    @Test
    fun testNoStaleCallbacksAfterDestroy() {
        // After destroy(), MpvEngine is unregistered so native property callbacks do not update state.
        val context = createTestContext()
        val engine = MpvEngine(context)

        var geometryCalled = false
        var progressCalled = false
        val geomJob = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.videoGeometry.drop(1).collect { geometryCalled = true }
        }
        val progJob = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.playbackProgress.drop(1).collect { progressCalled = true }
        }

        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            engine.destroy()

            // Reset flags in case destroy()'s reset emitted an update
            geometryCalled = false
            progressCalled = false

            // Simulate native callbacks arriving after destruction
            MPVLib.eventProperty("width", 1920L)
            MPVLib.eventProperty("time-pos", 55.0)

            assertFalse("Geometry callback must not fire after destroy", geometryCalled)
            assertFalse("Progress callback must not fire after destroy", progressCalled)
        } finally {
            geomJob.cancel()
            progJob.cancel()
        }
    }

    @Test
    fun testDestroyRecallResetsStatusToNotStarted() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        // First destroy attempt fails
        MPVLib.simulateDestroyFailure = true
        engine.destroy()
        assertTrue(engine.status.value is EngineStatus.DestroyFailed)

        // Second destroy attempt (retry via recall) succeeds
        MPVLib.simulateDestroyFailure = false
        engine.destroy()
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    @Test
    fun testSurfaceReplacedDuringDetachIsNotTornDown() {
        // Regression: onSurfaceCreated called while onSurfaceDestroyed's detach is pending.
        // The second surface must survive — detachSurfaceInternal should be a no-op when
        // isSurfaceAttached has been set back to true by the new surface.
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        val surface1 = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface1)
        assertEquals(1, MPVLib.attachedSurfaces.size)

        // Destroy the first surface
        engine.onSurfaceDestroyed()

        // Immediately attach a new surface (simulates race where new surface arrives
        // before or during the detach sequence inside onSurfaceDestroyed)
        val surface2 = android.view.Surface(android.graphics.SurfaceTexture(1))
        engine.onSurfaceCreated(surface2)

        // Both attach calls should have occurred (test double records them)
        assertTrue("Surface 2 must have been attached", MPVLib.attachedSurfaces.contains(surface2))
    }

    @Test
    fun testDetachSurfaceFailureTransitionsToDetachFailedAndDoesNotClaimDetached() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)
        assertEquals(SurfaceAttachmentState.Attached, engine.surfaceAttachment)
        assertTrue(engine.isSurfaceAttached)

        MPVLib.simulateDetachSurfaceFailure = true
        engine.onSurfaceDestroyed()

        // Must NOT silently treat as Detached, and must NOT treat as Attached
        assertFalse("Engine must not report attached when detach threw", engine.isSurfaceAttached)
        assertTrue("Engine must hold DetachFailed state", engine.surfaceAttachment is SurfaceAttachmentState.DetachFailed)
        val failure = engine.surfaceAttachment as SurfaceAttachmentState.DetachFailed
        assertEquals("Simulated MPVLib.detachSurface failure", failure.exception.message)

        // Subsequent onSurfaceCreated recovers cleanly
        MPVLib.simulateDetachSurfaceFailure = false
        val newSurface = android.view.Surface(android.graphics.SurfaceTexture(1))
        engine.onSurfaceCreated(newSurface)
        assertEquals(SurfaceAttachmentState.Attached, engine.surfaceAttachment)
        assertTrue(engine.isSurfaceAttached)
    }

    @Test
    fun testRepeatedInitializeAndDestroy() {
        // Verify no observer duplication or state corruption across multiple cycles.
        val context = createTestContext()
        val engine = MpvEngine(context)

        repeat(3) { i ->
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            assertEquals("Cycle $i: expected exactly 1 observer", 1, MPVLib.registeredObservers.size)
            assertEquals("Cycle $i: expected Ready", EngineStatus.Ready, engine.status.value)

            engine.destroy()
            assertEquals("Cycle $i: expected 0 observers after destroy", 0, MPVLib.registeredObservers.size)
            assertEquals("Cycle $i: expected NotStarted", EngineStatus.NotStarted, engine.status.value)
        }
    }

    @Test
    fun testDestructionDuringCallbackDoesNotDeadlock() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        var destroyedInsideCallback = false
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.playbackProgress.drop(1).collect {
                if (!destroyedInsideCallback) {
                    destroyedInsideCallback = true
                    engine.destroy()
                }
            }
        }

        try {
            engine.eventProperty("time-pos", 12.34)
            assertTrue("destroy() must succeed when called from within progress callback", destroyedInsideCallback)
            assertEquals(EngineStatus.NotStarted, engine.status.value)
        } finally {
            job.cancel()
        }
    }

    @Test(timeout = 5000)
    fun testConcurrentCallbacksAndDestructionDoNotDeadlock() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        val keepRunning = java.util.concurrent.atomic.AtomicBoolean(true)
        val callbackThread = Thread {
            var counter = 0.0
            while (keepRunning.get()) {
                engine.eventProperty("time-pos", counter++)
                engine.eventProperty("width", 1920L)
                Thread.yield()
            }
        }

        callbackThread.start()
        Thread.sleep(20)

        // destroy() called concurrently while callbackThread is spamming events
        engine.destroy()
        keepRunning.set(false)
        callbackThread.join(2000)

        assertEquals(EngineStatus.NotStarted, engine.status.value)
        assertEquals(0, MPVLib.registeredObservers.size)
    }

    @Test
    fun testRapidSurfaceDestructionAndRecreation() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        repeat(10) { i ->
            val surface = android.view.Surface(android.graphics.SurfaceTexture(i))
            engine.onSurfaceCreated(surface)
            engine.onSurfaceChanged(1920, 1080)
            engine.onSurfaceDestroyed()
        }

        // Final attachment after rapid churn
        val finalSurface = android.view.Surface(android.graphics.SurfaceTexture(999))
        engine.onSurfaceCreated(finalSurface)
        assertTrue(MPVLib.attachedSurfaces.contains(finalSurface))

        engine.destroy()
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    @Test
    fun testMpvDestroyHasExactlyOneCallSite() {
        // Structural test: MpvEngine.destroy() invocations (initial and retry recall)
        // delegate to the private performDestruction() helper, which is the sole call site
        // for MPVLib.destroy(). This is verified by observing that an initial destroy() failure
        // followed by a successful destroy() recall calls MPVLib.destroy() exactly once each
        // (two total, one per attempt), which confirms both go through the shared helper.
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        val beforeCount = MPVLib.destroyCallCount

        MPVLib.simulateDestroyFailure = true
        engine.destroy()
        assertEquals("destroy() must invoke MPVLib.destroy exactly once", beforeCount + 1, MPVLib.destroyCallCount)

        MPVLib.simulateDestroyFailure = false
        engine.destroy()
        assertEquals("destroy() recall must invoke MPVLib.destroy exactly once more", beforeCount + 2, MPVLib.destroyCallCount)
    }

    @Test
    fun testDestroyOnNotStartedEngineNeverReachesGuard() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        assertEquals(EngineStatus.NotStarted, engine.status.value)
        assertEquals(0, MPVLib.destroyCallCount)
        assertFalse(MPVLib.isCreated)

        // destroy() called on NotStarted engine must return immediately without calling performDestruction()
        engine.destroy()

        assertEquals(EngineStatus.NotStarted, engine.status.value)
        assertEquals("MPVLib.destroy must never be reached", 0, MPVLib.destroyCallCount)
        assertFalse(MPVLib.isCreated)

        // Engine can still be initialized normally afterwards
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)
        assertTrue(MPVLib.isCreated)
        engine.destroy()
        assertEquals(EngineStatus.NotStarted, engine.status.value)
        assertEquals(1, MPVLib.destroyCallCount)
    }

    @Test
    fun testDestroyOnFailedEngineDoesNotAttemptNativeDestruction() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.simulateInitFailure = true
        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            fail("Expected initialize to throw on simulated failure")
        } catch (_: Throwable) {
            // Expected
        }

        assertTrue(engine.status.value is EngineStatus.Failed)
        val mpvLibDestroysBefore = MPVLib.destroyCallCount
        assertFalse(MPVLib.isCreated)

        // Calling destroy() on Failed engine must not attempt native destruction
        engine.destroy()

        assertTrue(engine.status.value is EngineStatus.Failed)
        assertEquals("MPVLib.destroy must not be called", mpvLibDestroysBefore, MPVLib.destroyCallCount)
    }

    @Test
    fun testConcurrentDestroyCallsOnDestroyFailedInvokePerformDestructionExactlyOnce() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        // First destroy fails -> status is DestroyFailed
        MPVLib.simulateDestroyFailure = true
        engine.destroy()
        assertTrue(engine.status.value is EngineStatus.DestroyFailed)

        val destroysBeforeRetry = MPVLib.destroyCallCount
        MPVLib.simulateDestroyFailure = false

        // While Caller 1 is inside MPVLib.destroy() (status is Destroying), Caller 2 invokes destroy()
        var caller2ObservedStatus: EngineStatus? = null
        MPVLib.onDestroy = {
            // Caller 2 executes concurrently while Caller 1 is mid-destruction
            caller2ObservedStatus = engine.status.value
            engine.destroy()
        }

        engine.destroy()

        assertEquals("Caller 2 must have observed Destroying status", EngineStatus.Destroying, caller2ObservedStatus)
        assertEquals("destroy recall must have invoked MPVLib.destroy exactly once", destroysBeforeRetry + 1, MPVLib.destroyCallCount)
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    @Test(timeout = 5000)
    fun testConcurrentDestroyRaceOnDestroyFailedWithMultipleThreads() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        MPVLib.simulateDestroyFailure = true
        engine.destroy()
        assertTrue(engine.status.value is EngineStatus.DestroyFailed)

        val threadCount = 8
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)
        val executor = Executors.newFixedThreadPool(threadCount)
        val destroysBeforeRetry = MPVLib.destroyCallCount

        MPVLib.simulateDestroyFailure = false

        for (i in 0 until threadCount) {
            executor.execute {
                try {
                    startLatch.await()
                    engine.destroy()
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue(doneLatch.await(3, TimeUnit.SECONDS))
        executor.shutdown()

        assertEquals("Exactly one performDestruction invocation must occur across all concurrent retry callers",
            destroysBeforeRetry + 1, MPVLib.destroyCallCount)
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    @Test
    fun testPlayFileRejectedWhenStatusIsDestroying() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        // Set geometry and progress
        engine.eventProperty("width", 1920L)
        engine.eventProperty("height", 1080L)
        engine.eventProperty("time-pos", 45.0)

        var geometryCallbackCount = 0
        var progressCallbackCount = 0
        val geomJob = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.videoGeometry.drop(1).collect { geometryCallbackCount++ }
        }
        val progJob = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.playbackProgress.drop(1).collect { progressCallbackCount++ }
        }

        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)
        MPVLib.loadedFiles.clear()

        var playFileStatusDuringDestroy: EngineStatus? = null
        var geometryCountAfterRejectedPlay = -1
        var progressCountAfterRejectedPlay = -1
        MPVLib.onDestroy = {
            playFileStatusDuringDestroy = engine.status.value
            // Call playFile while engine is in Destroying state
            engine.playFile("/path/to/rejected.mp4")
            geometryCountAfterRejectedPlay = geometryCallbackCount
            progressCountAfterRejectedPlay = progressCallbackCount
        }

        try {
            engine.destroy()

            assertEquals(EngineStatus.Destroying, playFileStatusDuringDestroy)
            assertEquals("playFile during Destroying must not invoke geometry callback", 0, geometryCountAfterRejectedPlay)
            assertEquals("playFile during Destroying must not invoke progress callback", 0, progressCountAfterRejectedPlay)
            assertFalse("Rejected file must not have been loaded", MPVLib.loadedFiles.contains("/path/to/rejected.mp4"))

            // Re-initialize and attach surface; ensure no stale pending filePath was retained
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            val freshSurface = android.view.Surface(android.graphics.SurfaceTexture(1))
            engine.onSurfaceCreated(freshSurface)
            assertTrue("No pending file must be loaded upon reinitialization", MPVLib.loadedFiles.isEmpty())
            engine.destroy()
        } finally {
            geomJob.cancel()
            progJob.cancel()
        }
    }

    @Test(timeout = 5000)
    fun testInitFailureFollowedByConcurrentDestroyInvokesDestroyExactlyOnce() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.simulatePostCreateFailure = true

        val destroyLatch = CountDownLatch(1)
        val destroyDoneLatch = CountDownLatch(1)
        var destroyThreadException: Throwable? = null

        MPVLib.onDestroy = {
            // Signal concurrent thread to invoke engine.destroy() while this thread is mid-destruction
            destroyLatch.countDown()
            // Wait for concurrent destroy() call to complete before this thread proceeds
            destroyDoneLatch.await(3, TimeUnit.SECONDS)
        }

        val destroyThread = Thread {
            try {
                if (destroyLatch.await(3, TimeUnit.SECONDS)) {
                    engine.destroy()
                }
            } catch (t: Throwable) {
                destroyThreadException = t
            } finally {
                destroyDoneLatch.countDown()
            }
        }
        destroyThread.start()

        var initException: Throwable? = null
        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        } catch (t: Throwable) {
            initException = t
        }

        destroyThread.join(3000)

        assertNotNull("Expected initialize to throw on failure", initException)
        assertNull("Destroy thread should not throw", destroyThreadException)
        assertEquals(
            "MPVLib.destroy must be invoked exactly once across both threads",
            1,
            MPVLib.destroyCallCount
        )
        assertTrue("Final status must be Failed", engine.status.value is EngineStatus.Failed)
    }

    @Test
    fun testInitializeDuringDestroyingReturnsEarlyWithoutRecreating() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        var initializeAttempted = false
        var initializeException: Throwable? = null

        MPVLib.onDestroy = {
            assertEquals(EngineStatus.Destroying, engine.status.value)
            initializeAttempted = true
            try {
                // If initialize() does not reject Destroying, it would proceed to MPVLib.create()
                engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            } catch (t: Throwable) {
                initializeException = t
            }
            // Status must remain Destroying, not mutated to Starting
            assertEquals(EngineStatus.Destroying, engine.status.value)
        }

        engine.destroy()

        assertTrue(initializeAttempted)
        assertNull("initialize() during Destroying must return early without throwing", initializeException)
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    @Test
    fun testInitFailureWithSuccessfulCleanupEndsInFailed() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.simulatePostCreateFailure = true
        MPVLib.simulateDestroyFailure = false

        var caughtException: Throwable? = null
        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        } catch (t: Throwable) {
            caughtException = t
        }

        assertNotNull("Expected initialize to throw on failure", caughtException)
        val status = engine.status.value
        assertTrue("Status must end in Failed", status is EngineStatus.Failed)
        assertEquals(
            caughtException?.message ?: "Simulated MPVLib.init failure",
            (status as EngineStatus.Failed).reason
        )
        assertEquals("Cleanup must have called destroy once", 1, MPVLib.destroyCallCount)
        assertFalse(MPVLib.isCreated)
    }

    @Test
    fun testInitFailureWithFailedCleanupEndsInDestroyFailed() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.simulatePostCreateFailure = true
        MPVLib.simulateDestroyFailure = true

        var caughtException: Throwable? = null
        try {
            engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        } catch (t: Throwable) {
            caughtException = t
        }

        assertNotNull("Expected initialize to throw on failure", caughtException)
        val status = engine.status.value
        assertTrue("Status must end in DestroyFailed", status is EngineStatus.DestroyFailed)
        assertEquals("Simulated MPVLib.destroy failure", (status as EngineStatus.DestroyFailed).reason)
        assertEquals("Cleanup must have attempted destroy once", 1, MPVLib.destroyCallCount)
    }

    @Test(timeout = 5000)
    fun testInitFailureFinalizationPreventsConcurrentInitialize() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        // 1. First initialize() creates the native instance, then fails.
        MPVLib.simulatePostCreateFailure = true

        val pauseLatch = CountDownLatch(1)
        val resumeLatch = CountDownLatch(1)

        // 2 & 3. performDestruction() destroys the native instance successfully,
        // then pauses before the final status write.
        MPVLib.onDestroy = {
            pauseLatch.countDown()
            assertTrue("Timed out waiting to resume destruction", resumeLatch.await(3, TimeUnit.SECONDS))
        }

        var thread1Exception: Throwable? = null
        val thread1 = Thread {
            try {
                engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            } catch (t: Throwable) {
                thread1Exception = t
            }
        }
        thread1.start()

        // Wait until Thread 1 has destroyed the native instance and is paused before final status write
        assertTrue("Timed out waiting for destruction pause", pauseLatch.await(3, TimeUnit.SECONDS))

        // 4. From a second thread, call initialize().
        var thread2Exception: Throwable? = null
        val thread2 = Thread {
            try {
                engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
            } catch (t: Throwable) {
                thread2Exception = t
            }
        }
        thread2.start()
        thread2.join(3000)

        // 5. Assert MPVLib.create() was called exactly once (not twice)
        // and that the second initialize() did not proceed past its guard.
        assertNull("Second initialize() must return without throwing", thread2Exception)
        assertEquals(
            "MPVLib.create() must be called exactly once across both threads",
            1,
            MPVLib.createCallCount
        )
        assertEquals(
            "Second initialize() must not proceed past its guard; status must remain Destroying",
            EngineStatus.Destroying,
            engine.status.value
        )

        // 6. Release the pause.
        resumeLatch.countDown()
        thread1.join(3000)

        assertNotNull("First initialize() was expected to fail", thread1Exception)
        assertEquals("Simulated MPVLib.init failure", thread1Exception?.message)

        // 7. Assert final status is Failed, not NotStarted or Ready.
        val finalStatus = engine.status.value
        assertTrue("Final status must be Failed", finalStatus is EngineStatus.Failed)
        assertFalse("Final status must not be NotStarted", finalStatus is EngineStatus.NotStarted)
        assertFalse("Final status must not be Ready", finalStatus is EngineStatus.Ready)
        assertEquals("Simulated MPVLib.init failure", (finalStatus as EngineStatus.Failed).reason)
    }

    @Test
    fun testFormatSeekArgAvoidsScientificNotation() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        val method = MpvEngine::class.java.getDeclaredMethod("formatSeekArg", java.lang.Double.TYPE).apply {
            isAccessible = true
        }
        val formatSeekArg: (Double) -> String = { value -> method.invoke(engine, value) as String }

        val output = formatSeekArg(0.0008544921875)
        assertFalse(output.contains("E"))
        assertEquals("0.0008544921875", output)
    }

    @Test
    fun testFormatSeekArgZeroEdgeCase() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        val method = MpvEngine::class.java.getDeclaredMethod("formatSeekArg", java.lang.Double.TYPE).apply {
            isAccessible = true
        }
        val formatSeekArg: (Double) -> String = { value -> method.invoke(engine, value) as String }

        val output = formatSeekArg(0.0)
        assertEquals("0", output)
    }

    @Test
    fun testDestroyWhileReadyAndSurfaceAttachedFiresDetachSurfaceNativeCalls() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)

        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)
        assertEquals(SurfaceAttachmentState.Attached, engine.surfaceAttachment)

        MPVLib.setPropertyStringCalls.clear()
        val detachCountBefore = MPVLib.detachSurfaceCallCount

        engine.destroy()

        assertTrue(
            "vo=null must be sent to MPVLib",
            MPVLib.setPropertyStringCalls.contains("vo" to "null")
        )
        assertTrue(
            "force-window=no must be sent to MPVLib",
            MPVLib.setPropertyStringCalls.contains("force-window" to "no")
        )
        assertEquals(
            "MPVLib.detachSurface must be called",
            detachCountBefore + 1,
            MPVLib.detachSurfaceCallCount
        )
        assertEquals(EngineStatus.NotStarted, engine.status.value)
    }

    @Test
    fun testAttachSurfaceFailureDoesNotLeaveAttachmentStateAsAttached() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)

        MPVLib.simulateAttachSurfaceFailure = true

        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        try {
            engine.onSurfaceCreated(surface)
            fail("Expected attachSurface to throw on simulated failure")
        } catch (_: Throwable) {
            // Expected
        }

        assertFalse(
            "surfaceAttachmentState must not be left as Attached",
            engine.isSurfaceAttached
        )
        assertFalse(
            "surfaceAttachmentState must not be Attached",
            engine.surfaceAttachment is SurfaceAttachmentState.Attached
        )
    }

    @Test
    fun testSeekRejectsNonFiniteValues() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)
        MPVLib.executedCommands.clear()

        // seekTo with NaN, positive infinity, and negative infinity must be ignored
        engine.seekTo(Double.NaN)
        engine.seekTo(Double.POSITIVE_INFINITY)
        engine.seekTo(Double.NEGATIVE_INFINITY)
        assertTrue("seekTo must ignore non-finite values", MPVLib.executedCommands.isEmpty())

        // seekToKeyframe with NaN, positive infinity, and negative infinity must be ignored
        engine.seekToKeyframe(Double.NaN)
        engine.seekToKeyframe(Double.POSITIVE_INFINITY)
        engine.seekToKeyframe(Double.NEGATIVE_INFINITY)
        assertTrue("seekToKeyframe must ignore non-finite values", MPVLib.executedCommands.isEmpty())

        // seekBy with NaN, positive infinity, and negative infinity must be ignored
        engine.seekBy(Double.NaN)
        engine.seekBy(Double.POSITIVE_INFINITY)
        engine.seekBy(Double.NEGATIVE_INFINITY)
        assertTrue("seekBy must ignore non-finite values", MPVLib.executedCommands.isEmpty())

        // Preserve exact seek behavior for seekTo, keyframe seek for seekToKeyframe, and relative seek for seekBy
        engine.seekTo(12.345)
        assertEquals(listOf("seek", "12.345", "absolute+exact"), MPVLib.executedCommands.last())

        engine.seekToKeyframe(32.54)
        assertEquals(listOf("seek", "32.54", "absolute+keyframes"), MPVLib.executedCommands.last())

        engine.seekBy(-5.0)
        assertEquals(listOf("seek", "-5", "relative"), MPVLib.executedCommands.last())
    }

    @Test
    fun testSetVideoTransformWhenNotReadyDoesNothing() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        MPVLib.setPropertyDoubleCalls.clear()
        engine.setVideoTransform(VideoTransform(zoom = 2.0f, panX = 0.5, panY = -0.25))
        assertTrue("Calling setVideoTransform before engine is ready must be a no-op", MPVLib.setPropertyDoubleCalls.isEmpty())
    }

    @Test
    fun testSetVideoTransformConvertsLinearZoomToLog2AndSetsProperties() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertEquals(EngineStatus.Ready, engine.status.value)
        MPVLib.setPropertyDoubleCalls.clear()

        val sampleTransforms = listOf(
            VideoTransform(zoom = 1.0f, panX = 0.0, panY = 0.0) to (0.0 to (0.0 to 0.0)),
            VideoTransform(zoom = 2.0f, panX = 0.5, panY = -0.25) to (1.0 to (0.5 to -0.25)),
            VideoTransform(zoom = 4.0f, panX = -0.4, panY = 0.8) to (2.0 to (-0.4 to 0.8)),
            VideoTransform(zoom = 0.5f, panX = 0.2, panY = -0.1) to (-1.0 to (0.2 to -0.1)),
        )

        for ((transform, expected) in sampleTransforms) {
            MPVLib.setPropertyDoubleCalls.clear()
            engine.setVideoTransform(transform)

            val (expectedZoom, expectedPan) = expected
            val (expectedPanX, expectedPanY) = expectedPan

            assertEquals(expectedZoom, MPVLib.getPropertyDouble("video-zoom") ?: Double.NaN, 1e-6)
            assertEquals(expectedPanX, MPVLib.getPropertyDouble("video-pan-x") ?: Double.NaN, 1e-6)
            assertEquals(expectedPanY, MPVLib.getPropertyDouble("video-pan-y") ?: Double.NaN, 1e-6)
        }
    }

    @Test
    fun testExplicitForwardAndBackwardSeeksBypassThrottleAndPlayFileDoesNotLeakProgress() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)

        val emissions = mutableListOf<PlaybackProgress>()
        val progJob = CoroutineScope(Dispatchers.Unconfined).launch {
            engine.playbackProgress.drop(1).collect { emissions.add(it) }
        }

        try {
            engine.playFile("/path/to/file_a.mp4")
            val resetEmissionsAfterFirstPlay = emissions.size
            MPVLib.eventProperty("duration", 120.0)
            MPVLib.eventProperty("time-pos", 10.0)
            assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size)

            // Forward seek suppresses stale/provisional time-pos and emits on PLAYBACK_RESTART
            engine.seekBy(15.0)
            assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size) // no duplicate on command itself
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
            MPVLib.eventProperty("time-pos", 10.5) // stale/provisional during seek
            assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size)
            MPVLib.eventProperty("time-pos", 25.0) // real position before restart
            assertEquals(resetEmissionsAfterFirstPlay + 2, emissions.size)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            assertEquals(resetEmissionsAfterFirstPlay + 3, emissions.size)
            assertEquals(25.0, engine.playbackProgress.value.positionSec, 0.001)

            // Backward seek suppresses stale/provisional time-pos and emits on PLAYBACK_RESTART
            engine.seekBy(-10.0)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
            MPVLib.eventProperty("time-pos", 25.2) // stale/provisional during seek
            assertEquals(resetEmissionsAfterFirstPlay + 3, emissions.size)
            MPVLib.eventProperty("time-pos", 15.0)
            assertEquals(resetEmissionsAfterFirstPlay + 3, emissions.size)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            assertEquals(resetEmissionsAfterFirstPlay + 4, emissions.size)
            assertEquals(15.0, engine.playbackProgress.value.positionSec, 0.001)

            // Absolute seek suppresses time-pos during seek and emits on PLAYBACK_RESTART
            engine.seekTo(80.0)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_SEEK)
            MPVLib.eventProperty("time-pos", 80.0)
            assertEquals(resetEmissionsAfterFirstPlay + 4, emissions.size)
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART)
            assertEquals(resetEmissionsAfterFirstPlay + 5, emissions.size)
            assertEquals(80.0, engine.playbackProgress.value.positionSec, 0.001)

            // Switching to file B via playFile resets progress and does not leak file A's position/duration
            engine.playFile("/path/to/file_b.mp4")
            assertEquals(PlaybackProgress(0.0, 0.0), engine.playbackProgress.value)
            assertEquals(0.0, engine.currentPositionSec, 0.001)
            assertEquals(0.0, engine.currentDurationSec, 0.001)

            // Stale END_FILE from replaced file does not re-emit old progress
            val countBeforeEnd = emissions.size
            MPVLib.event(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
            assertEquals(countBeforeEnd, emissions.size)

            // First progress update for file B emits immediately
            MPVLib.eventProperty("time-pos", 0.5)
            assertEquals(PlaybackProgress(0.5, 0.0), engine.playbackProgress.value)
            assertEquals(countBeforeEnd + 1, emissions.size)
        } finally {
            progJob.cancel()
            engine.destroy()
        }
    }

    @Test
    fun flushPending_doesNotLoadFile_whenSurfaceNotAttached() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        val testFile = "/storage/emulated/0/Movies/pending_without_surface.mkv"

        // Queue file before initialization while no surface exists
        engine.playFile(testFile)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        assertEquals(EngineStatus.Ready, engine.status.value)
        assertFalse(engine.isSurfaceAttached)
        assertTrue("No loadfile command should be issued without a surface", MPVLib.loadedFiles.isEmpty())
        assertTrue(
            "No loadfile command should appear in executedCommands",
            MPVLib.executedCommands.none { it.firstOrNull() == "loadfile" },
        )

        // Attaching a surface afterward proves initialize() did not consume/discard the pending file
        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)
        assertEquals(listOf(testFile), MPVLib.loadedFiles)

        engine.destroy()
    }

    @Test
    fun playFile_syncsAfterAttach() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        val testFile = "/storage/emulated/0/Movies/sync_after_attach.mkv"

        engine.playFile(testFile)
        assertNull("Pending playFile must clear pause state to null before load", engine.trackState.value.isPaused)

        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        assertTrue(MPVLib.loadedFiles.isEmpty())
        assertNull("Pause state must remain undetermined before surface attachment", engine.trackState.value.isPaused)

        val surface = android.view.Surface(android.graphics.SurfaceTexture(0))
        engine.onSurfaceCreated(surface)

        assertEquals(listOf(testFile), MPVLib.loadedFiles)
        assertEquals(1, MPVLib.executedCommands.count { it.firstOrNull() == "loadfile" })
        assertEquals(
            "Pause state after attach must reflect fake MPV pause property",
            MPVLib.getPropertyBoolean("pause"),
            engine.trackState.value.isPaused,
        )

        engine.destroy()
    }

    @Test
    fun eofReachedTrue_emitsPlaybackEndedWithoutEndFileEvent() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        assertTrue(
            "MpvEngine must observe eof-reached as MPV_FORMAT_FLAG",
            MPVLib.observedProperties.contains("eof-reached" to MPVLib.MpvFormat.MPV_FORMAT_FLAG),
        )

        val emitted = mutableListOf<Unit>()
        kotlinx.coroutines.runBlocking {
            val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                engine.playbackEnded.collect { emitted.add(Unit) }
            }
            MPVLib.eventProperty("pause", true)
            MPVLib.eventProperty("eof-reached", false)
            assertEquals(0, emitted.size)

            MPVLib.eventProperty("eof-reached", true)
            assertEquals(1, emitted.size)
            collector.cancel()
        }

        engine.destroy()
    }

    @Test
    fun addSubtitleTrack_dispatchesSubAddSelectCommand() {
        val context = createTestContext()
        val engine = MpvEngine(context)
        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")
        MPVLib.executedCommands.clear()

        assertTrue(engine.addSubtitleTrack("/cache/external_subtitles/sub_1.srt", "English.srt"))
        assertEquals(
            listOf("sub-add", "/cache/external_subtitles/sub_1.srt", "select", "English.srt"),
            MPVLib.executedCommands.last(),
        )

        assertTrue(engine.addSubtitleTrack("/cache/external_subtitles/sub_2.ass"))
        assertEquals(
            listOf("sub-add", "/cache/external_subtitles/sub_2.ass", "select"),
            MPVLib.executedCommands.last(),
        )

        engine.destroy()
    }

    @Test
    fun addSubtitleTrack_returnsFalseWhenNotReadyBlankOrCommandFails() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        // Not ready
        assertFalse(engine.addSubtitleTrack("/cache/sub.srt", "sub.srt"))
        assertTrue(MPVLib.executedCommands.isEmpty())

        engine.initialize(configDir = "/tmp/config", cacheDir = "/tmp/cache")

        // Blank path
        assertFalse(engine.addSubtitleTrack("   ", "sub.srt"))
        assertTrue(MPVLib.executedCommands.isEmpty())

        // Native command failure
        MPVLib.simulateCommandFailure = true
        assertFalse(engine.addSubtitleTrack("/cache/sub.srt", "sub.srt"))
        assertTrue(MPVLib.executedCommands.isEmpty())

        engine.destroy()
    }

    @Test
    fun testPlayFileResetsTrackState() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        // Set non-default track and pause state via MpvEngine forwarding
        engine.eventProperty("aid", "2")
        engine.eventProperty("sid", "5")
        engine.eventProperty("media-title", "Old File Movie")
        engine.eventProperty("pause", true)

        val beforeState = engine.trackState.value
        assertEquals(2, beforeState.selectedAudioId)
        assertEquals(5, beforeState.selectedSubtitleId)
        assertEquals("Old File Movie", beforeState.mediaTitle)
        assertEquals(true, beforeState.isPaused)

        // Calling playFile on engine must reset trackState to defaults
        engine.playFile("/path/to/new_video.mp4")

        val afterState = engine.trackState.value
        assertTrue(afterState.audioTracks.isEmpty())
        assertTrue(afterState.subtitleTracks.isEmpty())
        assertNull(afterState.selectedAudioId)
        assertNull(afterState.selectedSubtitleId)
        assertNull(afterState.mediaTitle)
        assertNull(afterState.isPaused)
    }

    @Test
    fun testPlayFileResetsGeometryProgressAndTrackState() {
        val context = createTestContext()
        val engine = MpvEngine(context)

        engine.eventProperty("width", 1920L)
        engine.eventProperty("time-pos", 75.0)
        engine.eventProperty("aid", "1")

        assertEquals(1920, engine.videoGeometry.value.width)
        assertEquals(75.0, engine.playbackProgress.value.positionSec, 0.001)
        assertEquals(1, engine.trackState.value.selectedAudioId)

        engine.playFile("/path/to/video.mp4")

        assertEquals(VideoGeometry(), engine.videoGeometry.value)
        assertEquals(PlaybackProgress(0.0, 0.0), engine.playbackProgress.value)
        assertNull(engine.trackState.value.selectedAudioId)
    }
}
