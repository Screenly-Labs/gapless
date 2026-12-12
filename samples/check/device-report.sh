#!/bin/bash
# Gathers what we need to look into a playback problem on a device: what the device is, its
# memory, display and video decoders, the WebView, the app, and the recent logs. Attach the
# archive it writes to an issue.
#
#   samples/check/device-report.sh --verbose          # before reproducing the problem
#   samples/check/device-report.sh [app package] [--no-logs]
#
# Many devices drop the library's debug lines. --verbose turns them on, until the next reboot,
# and exits: run it, reproduce the problem, then run the report. The app package defaults to the
# sample app. Run the report soon after the problem, since the device's log buffer only holds
# the last few minutes to hours. It writes device-report-<model>-<date>/
# and the same as a .tar.gz.
#
# It reads only what adb can read without root, and leaves out the device's serial number, its
# network addresses and its accounts. The logs are the whole system log, since decoder errors
# are logged by the codec, not the app, so they can hold other apps' messages and URLs your app
# played: read logcat.txt before you post it, or pass --no-logs and send the library's lines
# from your own logging instead.

set -u
PACKAGE=io.screenly.labs.gapless.sample
LOGS=1
VERBOSE=0
TAGS="GaplessPlayer GaplessVideo GaplessTimeline WebStateMachine"
for arg in "$@"; do
    case "$arg" in
        --no-logs) LOGS=0 ;;
        --verbose) VERBOSE=1 ;;
        -*) echo "unknown option $arg"; exit 2 ;;
        *) PACKAGE=$arg ;;
    esac
done

SERIAL=${ANDROID_SERIAL:-$(adb devices | awk 'NR>1 && $2=="device"{print $1; exit}')}
[ -n "$SERIAL" ] || { echo "no device: connect one, or set ANDROID_SERIAL"; exit 2; }
sh() { adb -s "$SERIAL" shell "$@" 2>/dev/null | tr -d '\r'; }

if [ "$VERBOSE" = 1 ]; then
    for t in $TAGS; do sh setprop "log.tag.$t" VERBOSE; done
    echo "The library logs everything now, until the device reboots. Reproduce the problem, then run this again without --verbose."
    exit 0
fi

MODEL=$(sh getprop ro.product.model | tr -c 'A-Za-z0-9\n' '-')
OUT=${REPORT_OUT:-device-report-$MODEL-$(date +%Y%m%d-%H%M%S)}
mkdir -p "$OUT"
echo "Reading $(sh getprop ro.product.manufacturer) $(sh getprop ro.product.model) into $OUT"

# What the device is. Only named properties: the full list holds the serial number and addresses.
{
    for p in ro.product.manufacturer ro.product.brand ro.product.model ro.product.device \
        ro.soc.manufacturer ro.soc.model ro.board.platform ro.hardware ro.product.cpu.abilist \
        ro.build.version.release ro.build.version.sdk ro.build.version.security_patch \
        ro.build.fingerprint ro.build.type ro.config.low_ram ro.vendor.build.fingerprint \
        ro.hdmi.device_type persist.sys.hdmi.keep_awake; do
        printf '%s=%s\n' "$p" "$(sh getprop "$p")"
    done
    echo
    echo "uptime: $(sh cat /proc/uptime | awk '{printf "%.1f hours", $1/3600}')"
    echo "cpu cores: $(sh 'ls -d /sys/devices/system/cpu/cpu[0-9]*' | wc -l | tr -d ' ')"
    sh 'grep -m1 -iE "^(Hardware|model name)" /proc/cpuinfo'
} > "$OUT/device.txt"

# Memory and storage: how close the device runs to Android killing apps.
{
    sh 'grep -E "MemTotal|MemFree|MemAvailable|Cached|SwapTotal|SwapFree|CmaTotal|CmaFree|ION" /proc/meminfo'
    echo
    sh dumpsys meminfo | grep -E "Total RAM|Free RAM|Used RAM|Lost RAM|ZRAM"
    echo
    sh df -h /data
} > "$OUT/memory.txt"

# The display: modes, refresh rates and HDR, and what the app's window gets.
{
    sh dumpsys display | grep -E "DisplayDeviceInfo|mActiveModeId|mDefaultModeId|mUserPreferredModeId"
    echo
    echo "window: $(sh wm size | tr '\n' ' ') $(sh wm density | tr '\n' ' ')"
} > "$OUT/display.txt"

# Video and audio decoders, with the sizes, rates and profiles each declares. The library
# refuses a clip no decoder declares, so this is the first thing to check for a refused clip.
sh dumpsys media.player | sed -n '/Decoder infos/,/Encoder infos/p' > "$OUT/decoders.txt"
mkdir -p "$OUT/media_codecs"
for f in $(sh 'ls /vendor/etc/media_codecs*.xml /odm/etc/media_codecs*.xml /system/etc/media_codecs*.xml 2>/dev/null'); do
    sh cat "$f" > "$OUT/media_codecs/$(echo "$f" | tr '/' '_' | sed 's/^_//')"
done

# The WebView pages are drawn with.
sh dumpsys webviewupdate | grep -E "Current WebView package|versionName" > "$OUT/webview.txt"

# Things that put a screen to sleep or take it over.
{
    echo "stay on while plugged in: $(sh settings get global stay_on_while_plugged_in)"
    echo "screen off timeout: $(sh settings get system screen_off_timeout)"
    echo "screensaver enabled: $(sh settings get secure screensaver_enabled)"
    echo "wakefulness: $(sh dumpsys power | grep -m1 -o 'mWakefulness=[A-Za-z]*')"
    echo "on top: $(sh dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity' | sed 's/^ *//')"
    echo "device owner: $(sh dumpsys device_policy | grep -m1 -A1 'Device Owner' | tail -1 | sed 's/^ *//')"
} > "$OUT/power.txt"

# The app: its version, and its memory if it's running.
{
    sh dumpsys package "$PACKAGE" | grep -m4 -E "versionName|versionCode|firstInstallTime|lastUpdateTime"
    for proc in $(sh "ps -A -o NAME" | grep "^$PACKAGE"); do
        echo
        echo "== $proc"
        sh dumpsys meminfo "$proc" | grep -E "TOTAL PSS|TOTAL RSS|Native Heap|Graphics|Views:|WebViews:" | head -8
    done
} > "$OUT/app.txt"

if [ "$LOGS" = 1 ]; then
    adb -s "$SERIAL" logcat -d -v threadtime > "$OUT/logcat.txt" 2>/dev/null
    adb -s "$SERIAL" logcat -d -b crash -v threadtime > "$OUT/crashes.txt" 2>/dev/null
    # The library's own lines, for reading first.
    grep -E " [VDIWEF] ($(echo $TAGS | tr ' ' '|')) *:" "$OUT/logcat.txt" > "$OUT/gapless.txt"
    first=$(grep -m1 -v '^-' "$OUT/logcat.txt" | awk '{print $1, $2}')
    last=$(tail -1 "$OUT/logcat.txt" | awk '{print $1, $2}')
    echo "Logs cover $first to $last, with $(wc -l < "$OUT/gapless.txt" | tr -d ' ') lines from the library; read logcat.txt before posting it"
    [ "$(sh getprop log.tag.GaplessVideo)" = VERBOSE ] || echo "The library's debug lines were off: next time run with --verbose first"
fi

tar -czf "$OUT.tar.gz" "$OUT"
echo "Wrote $OUT.tar.gz"
