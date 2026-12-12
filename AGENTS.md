# Notes for AI agents

Gapless is an Android library (Kotlin, Jetpack Compose, Media3 ExoPlayer) for playing video, images and web pages back to back with no gap, for digital signage. `library/` is the library, `app/` the sample app, `devicetest/` the device scenarios, `samples/` the sample media and test scripts.

## Building a signage player with it

Start with [docs/signage](docs/signage/README.md). It covers what the library does and what the app has to do, how to choose a configuration for a device, how to prepare content, how to react to events, and the traps we've hit on real devices. The README is the API reference. [docs/devices](docs/devices/README.md) has what works on each device we've tested.

## Working on the library

The library is infrastructure for building signage players, not a player. It makes sure what it's asked to play actually plays, and reports what happened through `GaplessEvent`. Choices that depend on the content, the customer or the device fleet belong in the app: what to play and when, memory policy, per-device settings, which files to accept. Before adding behaviour, check [responsibilities](docs/signage/responsibilities.md): a new automatic decision in the library is usually better as an event the app can act on.

Checks:

- `./gradlew :library:testDebugUnitTest` runs the unit tests. The engine tests drive the video state machine with scripted players.
- `./gradlew :app:assembleDebug :devicetest:assembleDebug :devicetest:assembleDebugAndroidTest` builds the sample and scenario apps.
- On a device, `devicetest/run.py` plays every scenario and reports what was measured. See [device scenarios](docs/device-scenarios.md), and the `device-test` skill in `.claude/skills/` for which test to run when.

When a change alters behaviour, update the README section for it, and the guide in `docs/signage` if it changes advice.

Keep details of any one test setup out of the repo: device addresses, which devices share a TV, local network layout. Device pages describe the model, not the bench it sat on.
