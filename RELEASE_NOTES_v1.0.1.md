# PCX Player v1.0.1

**Version:** `1.0.1` (`versionCode 3`)  
**Previous release:** `v1.0.0` (`1d3f271`)  
**Commit range:** `v1.0.0..cbc4a81` (`8bc945a`, `cbc4a81`)

## New Features

- None.

## Improvements

- **Startup/resume visual shutter:** Covers the video surface with an opaque black overlay while a file opens or restores its saved playback position, hiding stale initial frames until playback restarts for the current video. The underlying video surface stays mounted and attached.
- **Faster seek bar sync timeout:** Reduced the seek bar pending timeout from 750 ms to 350 ms.

## Bug Fixes

- **Close automatically at end of video:** Fixed playback failing to trigger close when a video ends naturally while `keep-open` is enabled by observing mpv's `eof-reached` state directly.
- **Eliminate resume restart freeze:** Fixed a ~700 ms stall/flash when reopening a video closed mid-playback.

## Performance

- **Keyframe resume seeking:** Automatic resume-on-reopen now uses keyframe seeking instead of decoding forward frame-by-frame to an exact timestamp. Resume position may drift by approximately 1–2 seconds depending on video keyframe spacing; manual seeks from the player UI are unchanged.

## Internal Changes

- Replaced the multi-phase shutter state machine with a single load-generation check and reduced `PlaybackLifecycleState` to 4 fields (`loadGeneration`, `fileLoaded`, `hasRestarted`, `hasEnded`).
- Added `RestorationShutterTest`, added `eofReachedTrue_emitsPlaybackEndedWithoutEndFileEvent` in `MpvEngineTest`, and updated restore-path assertions in `PlaybackStateTest` to expect keyframe seeking.
- Updated `changelog.txt` and bumped `version.properties` to `VERSION_NAME=1.0.1` / `VERSION_CODE=3`.
- Known note: temporary `SeekTiming` log lines from `8bc945a` are still present in `PlayerSeekBar.kt` and `EngineEventHandler.kt`, and 2 pre-existing manual-seek unit tests still assert `absolute+keyframes` while `MpvEngine.seekTo()` sends `absolute+exact`.

## Release Artifacts

| ABI | File | Size |
|---|---|---|
| `arm64-v8a` | `app-arm64-v8a-release.apk` | 19,235,984 bytes (18.34 MiB) |
| `armeabi-v7a` | `app-armeabi-v7a-release.apk` | 18,238,040 bytes (17.39 MiB) |
| `x86` | `app-x86-release.apk` | 20,323,764 bytes (19.38 MiB) |
| `x86_64` | `app-x86_64-release.apk` | 20,673,220 bytes (19.72 MiB) |
