# Probing a device

`GaplessProbe`, in its own artifact, measures what a device's video decoders, display and memory manage, and suggests a configuration from it. It's for apps that run on hardware nobody has tested: run it once on the device, keep the result, and start the players from it.

```kotlin
dependencies {
    implementation("io.screenly.labs:gapless:2026.12.2")
    implementation("io.screenly.labs:gapless-probe:2026.12.2")
}
```

Use the same version for both.

## Running it

```kotlin
val result = GaplessProbe.run(context, GaplessProbeOptions(plays4K = true))
Log.i("Probe", result.summary())

val decoders = result.newDecoders()      // give this to every GaplessPlayer on the screen
val videoConfig = result.videoConfig
```

It decodes four short test clips (H.264 and HEVC, at 1080p and 4K, 61 KB in all) into surfaces nobody sees, so nothing shows on screen. It does use the decoders a player would, so run it while nothing plays, such as at first start. On the devices tested it took 9 to 35 seconds.

Keep the result rather than running the probe at every start. `measured.fingerprint` is the device's `Build.FINGERPRINT`, which changes with a firmware update, and decoders change with firmware, so run it again when the fingerprint changes.

The library never applies the result itself. Whether to use it, adjust it, or keep a config of the app's own for a device is the app's call.

## What it measures

| Measured | How | Decides |
| --- | --- | --- |
| How many 1080p decoders run at once, H.264 and HEVC | Opens them one at a time, up to `maxDecodersToTry` (4) and never more than the decoder declares, each playing a clip in a loop at its own speed. After each one opens, every decoder open has to keep drawing two thirds of its frames. A decoder that opens but draws nothing doesn't count. A step that fails is tried once more before the test stops. | `maxVideoDecoders` |
| Whether 4K decodes, and whether two 4K decoders run at once | The same way, up to two; see [two 4K decoders](#two-4k-decoders) | `maxLargeVideoDecoders` |
| Whether the decoders still work after the tests | One 1080p H.264 decoder, opened last | a note to reboot, and one 4K decoder |
| The app's window against the display's largest mode | `Display.getRealSize` and the display's modes | a note on SurfaceView and the window |
| How long a decoder takes to open | Timed while opening | a note on `reuseDecoder` |
| Memory, and whether Android calls the device low-RAM | `ActivityManager`, `isLowRamDevice` | two 4K decoders not tried on a low-RAM device, and a note |
| Whether a hung page's renderer can be replaced | Android version and WebView's multi-process mode | a note |
| The device's maker and chip | `Build.MANUFACTURER`, `Build.SOC_MODEL` on Android 12 and later, `Build.HARDWARE` before | `surfaceControlLayers`, and a note |

## What it suggests

| Found | Suggestion |
| --- | --- |
| 4 or more 1080p decoders at once | no limit: seamless cuts, two players of video included |
| 2 or 3 | `maxVideoDecoders` that many, shared by every player through one `GaplessDecoders` |
| 1 | `maxVideoDecoders = 1`: hard cuts, with a note that `reuseDecoder` makes them clean for clips encoded alike |
| no 4K decoder | `maxLargeVideoDecoders = 1` and a note to encode for 1080p |
| two 4K decoders ran, for every codec with a 4K decoder | `maxLargeVideoDecoders = 2`, with a note to soak it first |
| two 4K decoders ran for one codec only | `maxLargeVideoDecoders = 1`, with a note naming the codec that could use 2 |
| a decoder no longer drew after the tests | `maxLargeVideoDecoders = 1`, and a first note that the device needs a reboot before it plays video |
| 4K content (`plays4K`) that the device plays | `surfaceView = true`: on TextureView every 4K frame is also drawn through the GPU, which costs memory and frames. A stick with 1.7 GB ran out of memory with 10-bit HEVC 4K on TextureView; a TV with 4.6 GB played it on both. A rotated player stays on TextureView, since SurfaceView doesn't rotate |
| 4K content and a window smaller than the display | also a note that only SurfaceView shows 4K at 4K there |
| a window under 1080p on a 1080p display | a note: TextureView draws 1080p video at the window's size |
| SurfaceView suggested, on an Amazon device with a MediaTek chip and Android 10 or later | `surfaceControlLayers = true` |
| a TCL TV with a MediaTek T56 | a note to leave `surfaceControlLayers` off |

The codec with the fewest decoders sets each limit, since a playlist can mix codecs. `reasons` has a line for every choice and every note, in plain words, for a log or a support screen. `measured` has the numbers behind them.

## What it can't see

- Visual faults. On MediaTek TVs SurfaceView can blink at cuts; see [choosing a configuration](../signage/configuration.md).
- Anything that only shows after hours, such as a stick with a MediaTek MT8696 leaking video memory on SurfaceView.

## Rules by chip

Two settings depend on faults that leave no trace offscreen, so the probe goes by what was found on the devices tested. Each rule matches both the maker and the chip, since either could be the cause and only that combination was tried: one maker ships devices on several chips, and one chip goes into several makers' devices.

- On an Amazon stick with a MediaTek MT8696, plain SurfaceView lost 1 to 2 MB of video memory per clip until a reboot, and `surfaceControlLayers` stopped it. So where the probe suggests SurfaceView on an Amazon device with a MediaTek chip, it suggests `surfaceControlLayers` too. Media3 works around surface changes on other Fire models as well, but only this one was tested, so soak it on yours.
- On a TCL TV with a MediaTek T56, `surfaceControlLayers` made the hardware video plane close at every other cut, which showed as a black blink. The probe never suggests it there, and says to leave it off.

Other T56 TVs, other TCL TVs and other MediaTek TV chips may behave the same; nobody has tried yet, so the probe says nothing about them.
- Two 4K decoders over many cuts. On a stick with an Amlogic S4 two 4K decoders ran side by side, but hard cuts between 4K clips ran out of video memory after a few clips. A few seconds of two 4K decoders is not proof, which is why that suggestion asks for a soak.

## Two 4K decoders

The library holds 4K to one decoder by default, because two are more than most TV chips manage. The probe tries two, which on the devices tested did no harm: a second 4K decoder that the chip can't run either fails to open, draws nothing, or reports an error, and the probe counts one. It has three guards against leaving a device worse off:

- It never opens more 4K decoders than the decoder declares it can run.
- It doesn't try two with less than `minFreeMemoryForTwoLargeMb` (500 MB) free. Nor on a device that calls itself low on memory (`ActivityManager.isLowRamDevice`): Android TV's [memory guide](https://developer.android.com/training/tv/playback/memory) budgets those for one video stream, and includes 1.5 GB devices that play 4K. `measured.twoLargeNotTriedBecause` says when it skipped them.
- Last, it checks that a 1080p decoder still opens and draws (`measured.decodersWorkAfter`). If one doesn't, the first line of `reasons` says to reboot the device before it plays video, and to run the probe again with `tryTwoLargeDecoders = false`.

Free memory moves, so the memory guard can give different answers on one device: on a stick with 1.7 GB of memory, one run had 600 MB free and tried two 4K decoders, and the next, started straight after, had 482 MB and didn't. Run the probe soon after the device starts if the answer matters.

## On the tested devices

| Device | 1080p decoders at once | 4K | Window, display | Suggestion |
| --- | --- | --- | --- | --- |
| Android 14 TV, MediaTek T56 | 2 (H.264 and HEVC) | none declared | 1280x720, 1920x1080 | `maxVideoDecoders = 2` |
| Android 11 stick, MediaTek MT8696 | 4 | two, H.264 and HEVC | 1920x1080, 1920x1080 | `maxLargeVideoDecoders = 2`; with 4K content, SurfaceView and `surfaceControlLayers` too |
| Android 11 stick, Amlogic S4 | 4 | two for HEVC, one for H.264 | 1920x1080, 1920x1080 | defaults |

The 1080p results match what the [device scenarios](../device-scenarios.md) found on each device. Two 4K decoders weren't covered by the scenarios on these devices, and on the Amlogic stick two 4K decoders ran out of video memory over several cuts in an earlier test, so treat a suggestion of 2 as a starting point to soak. On the MT8696 stick, the config it suggests for 4K played 104 cuts between 4K HEVC clips, all seamless, in a 10-minute run. The sample app runs the probe with `--ez probe true`; see [the sample app's options](../../samples/README.md).
