#!/bin/bash
# Records the device's screen and lays the frames around each cut out as strips, to look for a
# black frame, a stale frame or a picture at the wrong size.
#
#   samples/check/record.sh [seconds]      # the app must already be playing
#
# Default 30 seconds, at most 180. Needs ffmpeg. Writes record-<date>/screen.mp4 and one
# cut-NN.png per scene change: twelve frames, from four before the change to seven after. Then
# scans every frame for green or black (frames.py), which a decoder can show at a cut.
#
# Recording loads the device. One with little memory can kill the app while it records (a Fire TV
# Stick 4K does), and then the recording says nothing about the library: check that the app is
# still running afterwards. Screenshots are no substitute: adb takes over half a second for one
# and it lands a second or two late.

set -u
SECS=${1:-30}
SERIAL=${ANDROID_SERIAL:-$(adb devices | awk 'NR>1 && $2=="device"{print $1; exit}')}
[ -n "$SERIAL" ] || { echo "no device"; exit 2; }
command -v ffmpeg >/dev/null || { echo "needs ffmpeg"; exit 2; }
OUT=${RECORD_OUT:-record-$(date +%Y%m%d-%H%M%S)}
mkdir -p "$OUT"

pid=$(adb -s "$SERIAL" shell pidof io.screenly.labs.gapless.sample:player | tr -d '\r')
adb -s "$SERIAL" shell screenrecord --size 640x360 --bit-rate 3000000 --time-limit "$SECS" /data/local/tmp/gapless-rec.mp4
adb -s "$SERIAL" pull /data/local/tmp/gapless-rec.mp4 "$OUT/screen.mp4" >/dev/null
adb -s "$SERIAL" shell rm /data/local/tmp/gapless-rec.mp4
[ "$pid" = "$(adb -s "$SERIAL" shell pidof io.screenly.labs.gapless.sample:player | tr -d '\r')" ] ||
    echo "warning: the player process changed while recording; the device may have killed it"

# Frame numbers where the picture changes a lot, which is every cut and the odd busy frame.
cuts=$(ffmpeg -hide_banner -i "$OUT/screen.mp4" -vf "select='gt(scene,0.25)',showinfo" -fps_mode passthrough -f null - 2>&1 |
    sed -n 's/.*pts_time:\([0-9.]*\).*/\1/p')
n=0
last=-10
for t in $cuts; do
    # Skip changes within a second of the last one: they belong to the same cut.
    [ "$(awk "BEGIN{print ($t - $last > 1)}")" = 1 ] || continue
    last=$t
    n=$((n + 1))
    start=$(awk "BEGIN{s = $t - 0.2; print (s < 0 ? 0 : s)}")
    ffmpeg -hide_banner -loglevel error -y -ss "$start" -i "$OUT/screen.mp4" -frames:v 12 -vf "tile=6x2" \
        "$OUT/cut-$(printf %02d $n).png"
done
echo "$n cuts in $OUT/"
python3 "$(dirname "$0")/frames.py" "$OUT/screen.mp4"
