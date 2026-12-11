# On-device tests

The tests in `library/src/androidTest` play real media on a connected device, through its own decoders, surfaces and WebView. Each one drives a `GaplessController` the way an app does and waits on its events. A clip that freezes, never starts or never ends shows up as a missing event and fails the test.

The unit tests in `library/src/test` run the engine against fake players, so they can't catch a bug that only shows with a real decoder or a real `SurfaceView`. These tests can.

## Running them

```bash
ANDROID_SERIAL=<device serial> ./gradlew :library:connectedDebugAndroidTest
```

The whole set takes about two minutes. Without `ANDROID_SERIAL` they run on every connected device at once. Results go to `library/build/outputs/androidTest-results/connected/debug/`, one XML file per device.

Run them after any change to the video engine, the controller or the web layer, and before a release. They complement the checks in `samples/check/`: those measure how long cuts take and look for problems over minutes or hours, while these answer yes or no in seconds.

## What they cover

| Test | Fails when |
| --- | --- |
| `cutsBetweenVideosOnTextureViews`, `...OnSurfaceViews`, `...ReusingOneDecoder` | the second of two clips doesn't start within 2 s of `play()`, or doesn't play to its end |
| `cutsFromAnImageToAVideoOnSurfaceViews` | the same, for a video after an image |
| `aSettingAppliedInPlaceLeavesTheVideoPlaying` | changing a setting that needs no new players restarts the clip or stops it |
| `rebuiltPlayersResumeTheVideoWhereItWas` | after a change that rebuilds the players, the clip doesn't show again, starts over, or doesn't play to its end |
| `rebuiltPlayersStillShowAPage` | a page staged before a rebuild fails or doesn't show |

Every test also fails on any `PlaybackError` or `PreloadError`.

## Adding a test

Use `PlayerHarness`. It puts a `GaplessPlayer` on screen in `PlayerTestActivity`, records every event, and gives the clips in `src/androidTest/assets/media/`. `await<T>(timeoutMs) { ... }` returns the first matching event, already sent or still to come, or null on timeout. Assert on null with a message that says what the viewer would have seen.

Keep test media small and local: no network, so a failure is the library's and not the connection's.

## Traps

- The Gradle test runner talks to the adb server on the default port, 5037, and ignores `ANDROID_ADB_SERVER_PORT`. If you run adb on another port, connect the device to the default server as well (`adb -P 5037 connect <ip>:5555`).
- A device the runner can't reach gives "0 tests" and a successful build, not a failure. Check the XML file's `tests` count.
- The tests turn the screen on and play video full screen. A device in use by something else will show them.
