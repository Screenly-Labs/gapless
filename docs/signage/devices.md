# Running on a device

A signage player runs for months on a screen nobody looks after. Most of what keeps it running is the app's job, outside the library. This page lists what we've found matters.

## Keep the player in its own process

A crash inside a vendor's video codec, or an ANR, takes the process down with it, and no code in that process can catch it. The sample app runs the player activity in a `:player` process, with a watchdog service in the main process that brings it back when it dies. On Android 10 and later the watchdog needs permission to draw over other apps to bring an activity to the front from the background. See `app/src/main/AndroidManifest.xml` and the sample's `WatchdogService`.

## Start on boot and stay in front

- Start the player on `BOOT_COMPLETED`. Some boxes deliver it late or not at all, so starting from a launcher activity that is the device's home screen is more dependable.
- Something else can come to the front: an update dialog, the vendor's input switcher, a system app. Check periodically that the player is on top, and bring it back.
- For a locked-down screen, a device owner app with lock task mode stops users and other apps from leaving the player. That's set up once per device, usually at provisioning.

## Keep the screen on

- Keep the window on with `FLAG_KEEP_SCREEN_ON`. Disable the screensaver (daydream) and any sleep timer in the device's settings or through device policy.
- TVs and sticks talk HDMI-CEC. A stick that starts can switch the TV's input to itself, and a TV that turns off can turn the stick off. Both are useful in a single-screen setup and surprising when the TV is shared. They are settings on the device and the TV.
- Some TVs drop into standby after hours with no remote input, separate from Android's own sleep. That is a TV setting, often called auto power off or eco mode.

## Memory

- Devices with 1 to 2 GB of memory are common. A staged clip holds a second decoder, a page holds a renderer process, and both count.
- Memory isn't the same after weeks as after a reboot. A Fire TV Stick 4K that had been up for a long time started with under 200 MB free, and Android killed the player. A reboot cleared it. A scheduled nightly reboot, through device policy or the vendor's tools, avoids a class of slow failures.
- Watch the player's memory over days in a soak (`samples/soak/soak.sh`), not only over a test run. A climb that flattens after the first hour is caches filling; a climb that keeps going is a leak.

## The display

- On many boxes the app's window is 1080p even on a 4K display. TextureView video is drawn into that window, so it shows at 1080p. Only a SurfaceView puts 4K on screen.
- The display's refresh rate decides how many frames a second can show. A 60 fps clip on a display mode at 30 Hz shows 30. Leave mode switching to the app, and expect a few seconds of blank screen when it happens.
- A display mode change while playing blanks the screen for a moment on most TVs. The device scenarios report one as a note.

## Network

- Players lose the network. Cache content on the device and play from the cache. The library plays local files and HTTP URLs the same way.
- A stream that stops is reconnected by the library, but a playlist that waits on downloads isn't the library's to fix.
- ADB over the network, which test scripts use, drops when the device sleeps or changes network. Don't rely on it in production.

## Before shipping on a new model

1. Run the device scenarios: `devicetest/run.py`. See [device scenarios](../device-scenarios.md).
2. Fix the config for what fails, with [configuration](configuration.md).
3. Soak it for at least 8 hours in the mode it will ship with.
4. Watch some cuts, or record them (`samples/check/record.sh`), since logs can't see a stale or blank frame.
5. Add it to [tested devices](../devices/README.md).
