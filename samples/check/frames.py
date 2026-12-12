#!/usr/bin/env python3
"""Scans a screen recording frame by frame for green and black frames.

    samples/check/frames.py screen.mp4

A decoder that shows its output before the first full picture can give a frame of bright green
(an all-zero YUV picture) or black. Frames are shrunk to 32 by 18 and each one counts as green
when most of it is a saturated green, and as black when nearly all of it is. Dark green in the
clip itself, like the VP9 sample's background, doesn't count. The black stretch at the start,
before the app drew, is skipped. Exits with 1 if any frame looked wrong. Needs ffmpeg.
"""
import subprocess
import sys

W, H = 32, 18


def main(path):
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", path, "-vf", f"scale={W}:{H}", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
        capture_output=True, check=True,
    ).stdout
    size = W * H * 3
    n = len(raw) // size
    rate = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "stream=avg_frame_rate", "-of", "csv=p=0", path],
        capture_output=True, text=True,
    ).stdout.strip()
    try:
        num, den = rate.split("/")
        fps = float(num) / float(den)
    except ValueError:
        fps = 30.0

    def frame(i):
        f = raw[i * size:(i + 1) * size]
        return [(f[j], f[j + 1], f[j + 2]) for j in range(0, size, 3)]

    lead = 0
    while lead < n and sum(raw[lead * size:(lead + 1) * size]) / size < 10:
        lead += 1
    bad = []
    for i in range(lead, n):
        px = frame(i)
        green = sum(1 for r, g, b in px if g > r + 60 and g > b + 60) / len(px)
        black = sum(1 for r, g, b in px if r + g + b < 30) / len(px)
        if green > 0.3:
            bad.append(f"{i / fps:.2f} s: green")
        elif black > 0.9:
            bad.append(f"{i / fps:.2f} s: black")
    print(f"{n - lead} frames after the app drew, at {fps:.1f} a second: "
          + (f"{len(bad)} look wrong: " + ", ".join(bad[:20]) if bad else "no green or black frames"))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
