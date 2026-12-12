# Amazon AFTKM

Android 11 (API 30), karat. Measured on 2026-12-12 at commit 563aa13 with `devicetest/run.py`, on a display refreshing at 60 Hz.

## Cuts and smoothness

Times in ms. Late is from a cut being due to the new clip's first frame on screen; freeze is how long the last frame before a cut stayed up beyond its own duration; lost is frames of the new clip never shown at its start. `docs/device-scenarios.md` defines each number.

| scenario | cuts | frames | late p50 | late p95 | freeze p95 | lost max | skipped max | stutters/min | unshown/min | dropped/min | UI stall p95 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| animated_texture | 19 image, 4 seamless | drawn | 10 | 11 | n/a | 0 | 2 | 2.5 | 0.0 | 0.0 | 33 |
| background_texture | 1 image, 4 seamless, 1 web | drawn | 13 | 13 | 33 | 0 | 11 | 13.6 | 92.6 | 0.0 | 17 |
| beyond_caps_texture | 2 seamless, 1 video | drawn | 14 | 14 | 50 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| config_change_surface | 6 seamless | codec | 77 | 82 | 367 | 1 | 0 | 1.5 | 0.0 | 0.0 | 17 |
| config_change_texture | 6 seamless | drawn | 3 | 16 | 50 | 0 | 1 | 0.0 | 0.0 | 0.0 | 33 |
| fast_texture | 15 seamless | drawn | 12 | 15 | 50 | 0 | 2 | 0.0 | 0.0 | 0.0 | 17 |
| hard_cuts_texture | 6 hard | drawn | 259 | 277 | 317 | 0 | 2 | 2.9 | 0.0 | 0.0 | 50 |
| images_texture | 15 image | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | 17 |
| layers_pages_texture | 3 image, 2 seamless, 5 web | drawn | 4 | 4 | n/a | 0 | 9 | 306.4 | 316.4 | 0.0 | 83 |
| layers_texture | 10 seamless | drawn | 8 | 16 | 50 | 0 | 5 | 26.0 | 41.1 | 2.5 | 267 |
| mixed_surface | 7 seamless | codec | 76 | 126 | 510 | 10 | 10 | 63.8 | 194.2 | 0.0 | 33 |
| mixed_texture | 7 seamless | drawn | 4 | 14 | 50 | 0 | 7 | 13.9 | 13.9 | 0.0 | 17 |
| one_decoder_texture | 6 hard | drawn | 218 | 221 | 250 | 0 | 1 | 2.9 | 0.0 | 0.0 | 50 |
| page_sound_texture | 3 image, 3 seamless, 2 web | drawn | 28 | 28 | n/a | 0 | 1 | 3.4 | 0.0 | 0.0 | 33 |
| pages_texture | 1 image, 6 web | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | 33 |
| reuse_same_texture | 6 queued | drawn | -34 | -29 | 0 | 0 | 2 | 5.7 | 0.0 | 0.0 | 17 |
| same_surface | 6 seamless | codec | 78 | 80 | 367 | 1 | 0 | 1.5 | 0.0 | 0.0 | 17 |
| same_texture | 6 seamless | drawn | 11 | 12 | 50 | 0 | 1 | 2.9 | 0.0 | 0.0 | 17 |
| sound_texture | 4 seamless | drawn | 8 | 16 | 67 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| trigger_texture | 6 seamless | drawn | 13 | 14 | 0 | 0 | 1 | 8.8 | 0.0 | 0.0 | 17 |
| trim_memory_texture | 1 image, 4 seamless, 1 web | drawn | 7 | 9 | 50 | 0 | 7 | 2.5 | 0.0 | 0.0 | 67 |
| unstaged_texture | 6 seamless | drawn | 252 | 285 | 317 | 0 | 1 | 5.8 | 0.0 | 0.0 | 33 |

## Video decoders

OMX.MTK.VIDEO.DECODER.AV1, OMX.MTK.VIDEO.DECODER.AVC, OMX.MTK.VIDEO.DECODER.DVHE.STN, OMX.MTK.VIDEO.DECODER.DVHE.STH, OMX.MTK.VIDEO.DECODER.DVAV.SER, OMX.MTK.VIDEO.DECODER.DVHE.DTR, OMX.MTK.VIDEO.DECODER.DVAV1, OMX.MTK.VIDEO.DECODER.H263, OMX.MTK.VIDEO.DECODER.HEVC, OMX.MTK.VIDEO.DECODER.MPEG2, OMX.MTK.VIDEO.DECODER.MPEG4, OMX.MTK.VIDEO.DECODER.VPX, OMX.MTK.VIDEO.DECODER.VP9, c2.android.av1.decoder, c2.android.avc.decoder, OMX.google.h264.decoder, c2.android.h263.decoder, OMX.google.h263.decoder, c2.android.hevc.decoder, OMX.google.hevc.decoder, c2.android.mpeg4.decoder, OMX.google.mpeg4.decoder, c2.android.vp8.decoder, OMX.google.vp8.decoder, c2.android.vp9.decoder, OMX.google.vp9.decoder.
