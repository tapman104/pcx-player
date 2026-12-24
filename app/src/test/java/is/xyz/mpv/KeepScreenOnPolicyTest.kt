package `is`.xyz.mpv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepScreenOnPolicyTest {

    @Test
    fun keepScreenOnOnlyWhenEngineReadyPlayingAndNotLoading() {
        assertTrue(
            shouldKeepScreenOn(
                PlayerUiState(
                    isPlaying = true,
                    engineStatus = EngineStatus.Ready,
                    isLoadingNewFile = false,
                )
            )
        )
    }

    @Test
    fun clearScreenOnWhenPausedOrUndetermined() {
        assertFalse(
            shouldKeepScreenOn(
                PlayerUiState(
                    isPlaying = false,
                    engineStatus = EngineStatus.Ready,
                    isLoadingNewFile = false,
                )
            )
        )
        assertFalse(
            shouldKeepScreenOn(
                PlayerUiState(
                    isPlaying = null,
                    engineStatus = EngineStatus.Ready,
                    isLoadingNewFile = false,
                )
            )
        )
    }

    @Test
    fun clearScreenOnWhenLoadingOrNotReady() {
        assertFalse(
            shouldKeepScreenOn(
                PlayerUiState(
                    isPlaying = true,
                    engineStatus = EngineStatus.Ready,
                    isLoadingNewFile = true,
                )
            )
        )

        val nonReadyStatuses = listOf(
            EngineStatus.NotStarted,
            EngineStatus.Starting,
            EngineStatus.Destroying,
            EngineStatus.Failed("init failed"),
            EngineStatus.DestroyFailed("destroy failed"),
        )
        for (status in nonReadyStatuses) {
            assertFalse(
                "Expected false for engineStatus=$status",
                shouldKeepScreenOn(
                    PlayerUiState(
                        isPlaying = true,
                        engineStatus = status,
                        isLoadingNewFile = false,
                    )
                )
            )
        }
    }
}
