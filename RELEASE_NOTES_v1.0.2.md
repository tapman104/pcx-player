# PCX Player v1.0.2

**Version:** `1.0.2` (`versionCode 4`)  
**Previous release:** `v1.0.1` (`3cb0d42`)  
**Commit range:** `v1.0.1..55c27ad` (`44d8cb5`, `55c27ad`)

## Changed

- **Lower battery usage during video playback:** Reduced seek bar progress updates from ~5 times/second to once every 2 seconds when player controls are hidden or during Picture-in-Picture, while keeping smooth 200ms updates when controls are visible or the seek bar is being dragged. Showing controls again immediately displays the latest playback position instead of waiting for the next tick.
- **More efficient background work while paused and playing:** Saved playback position now runs on a 30-second timer only while video is actively playing (zero wakeups when paused), and removed redundant background listeners for subtitle, audio, and decoder preference changes.

## Fixed

- **Accurate double-tap and swipe seek starting point:** Gesture seeks now read the live playback position instead of the throttled seek bar value, so double-tapping forward or backward while controls are hidden jumps by the exact expected amount.
- **More reliable track restoration:** Guarded audio and subtitle track restoration so unrelated player state updates cannot trigger redundant restores.

## Added

- None.

## Internal Changes

- Updated `EngineEventHandler` with `PROGRESS_THROTTLE_IDLE_MS = 2_000L` and `setHighFrequencyUpdates(enabled: Boolean)`, keeping `currentPositionSec`, `isSeeking` suppression, and immediate publish on `MPV_EVENT_PLAYBACK_RESTART` / `MPV_EVENT_END_FILE` intact.
- Forwarded UI visibility flags directly via `PlayerViewModel.setProgressUiState(...)` from `PlayScreen`'s `LaunchedEffect`, and added `PlayerViewModel.currentRawPositionSec()` for gesture seek anchors (`durationSec` intentionally continues to read from `playbackProgress.value` because duration is deduplicated rather than time-throttled).
- Added unit tests for idle throttling, flush-on-transition, `isSeeking` interaction, and PiP override across `EngineEventHandlerTest`, `MpvEngineTest`, `PlayerViewModelTest`, and `PlaybackStateTest`, and added `kotlinx-coroutines-test:1.8.1` for unit tests.
- Updated `version.properties` (`1.0.2` / `versionCode 4`) and `changelog.txt`.

## Release Artifacts

| ABI | File | Size |
|---|---|---|
| `arm64-v8a` | `app-arm64-v8a-release.apk` | 19,236,828 bytes (18.35 MiB) |
| `armeabi-v7a` | `app-armeabi-v7a-release.apk` | 18,238,880 bytes (17.39 MiB) |
| `x86` | `app-x86-release.apk` | 20,324,608 bytes (19.38 MiB) |
| `x86_64` | `app-x86_64-release.apk` | 20,674,060 bytes (19.72 MiB) |
