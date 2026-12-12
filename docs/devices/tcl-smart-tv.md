# TCL Smart TV

Android 14 (API 34), Mediatek t56. Measured on 2026-12-12 at commit 563aa13 with `devicetest/run.py`, on a display refreshing at 30 Hz, 60 Hz.

Skipped, since no decoder declares it can play their clips, or they run only with --risky: beyond_caps_tried_texture, uhd_mixed_texture, uhd_shapes_surface, uhd_shapes_texture, uhd_surface, uhd_texture, uhd_unsized_texture.

## Cuts and smoothness

Times in ms. Late is from a cut being due to the new clip's first frame on screen; freeze is how long the last frame before a cut stayed up beyond its own duration; lost is frames of the new clip never shown at its start. `docs/device-scenarios.md` defines each number.

| scenario | cuts | frames | late p50 | late p95 | freeze p95 | lost max | skipped max | stutters/min | unshown/min | dropped/min | UI stall p95 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| animated_texture | 19 image, 4 seamless | drawn | 4 | 11 | n/a | 0 | 2 | 0.0 | 0.0 | 0.0 | 50 |
| audio_only_texture | 4 seamless | drawn | 12 | 12 | n/a | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| background_surface | 1 image, 4 seamless, 1 web | codec | 72 | 72 | 120 | 0 | 0 | 2.9 | 0.0 | 5.7 | 50 |
| background_texture | 1 image, 4 seamless, 1 web | drawn | 15 | 15 | 50 | 0 | 11 | 17.4 | 46.3 | 0.0 | 33 |
| beyond_caps_texture | 2 seamless, 1 video | drawn | 2 | 2 | 34 | 0 | 2 | 0.0 | 3.4 | 0.0 | 18 |
| broken_pages_texture | 1 seamless, 4 web | drawn | 50 | 50 | n/a | 0 | 1 | 0.0 | 0.0 | n/a | 67 |
| broken_texture | 1 image, 3 seamless, 2 video | drawn | 10 | 10 | 50 | 0 | 4 | 8.5 | 14.2 | 0.0 | 50 |
| config_change_surface | 6 seamless | codec | 91 | 149 | 171 | 0 | 0 | 0.0 | 0.0 | 0.0 | 83 |
| config_change_texture | 6 seamless | drawn | 3 | 15 | 50 | 0 | 3 | 0.0 | 7.2 | 5.8 | 27 |
| content_surface | 1 image, 4 seamless, 1 web | codec | 83 | 90 | 110 | 0 | 0 | 2.5 | 0.0 | 12.6 | 50 |
| content_texture | 1 image, 4 seamless, 1 web | drawn | 14 | 16 | 50 | 0 | 11 | 10.0 | 20.1 | 0.0 | 133 |
| fast_surface | 15 seamless | codec | 94 | 104 | 127 | 0 | 0 | 0.0 | 0.0 | 0.0 | 67 |
| fast_texture | 15 seamless | drawn | 14 | 16 | 50 | 0 | 2 | 0.0 | 7.9 | 7.9 | 33 |
| hard_cuts_surface | 6 hard | codec | 255 | 283 | 289 | 0 | 0 | 0.0 | 0.0 | 0.0 | 67 |
| hard_cuts_texture | 6 hard | drawn | 261 | 282 | 317 | 0 | 2 | 0.0 | 0.0 | 0.0 | 83 |
| images_texture | 15 image | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | 33 |
| layers_budget_surface | 10 hard | codec | 409 | 759 | 817 | 1 | 0 | 0.8 | 0.0 | 2.5 | 217 |
| layers_budget_texture | 10 hard | drawn | 327 | 385 | 451 | 0 | 8 | 6.7 | 9.2 | 0.8 | 167 |
| layers_pages_texture | 3 image, 2 seamless, 5 web | drawn | 9 | 9 | n/a | 0 | 13 | 366.7 | 537.4 | 0.0 | 184 |
| layers_reject_texture | 2 hard, 2 video | drawn, none | 252 | 252 | 284 | 0 | 1 | 0.0 | 0.0 | 0.0 | 50 |
| layers_surface | 10 hard | codec | 263 | 301 | 329 | 0 | 0 | 0.0 | 0.0 | 0.0 | 167 |
| layers_texture | 10 hard | drawn | 313 | 419 | 517 | 0 | 6 | 10.9 | 13.5 | 0.8 | 150 |
| layouts_texture | 2 seamless | drawn, none | 13 | 13 | 0 | 0 | 1 | 27.6 | 23.7 | 43.4 | 17 |
| mixed_surface | 7 seamless | codec | 98 | 109 | 125 | 0 | 0 | 0.0 | 0.0 | 0.0 | 117 |
| mixed_texture | 7 seamless | drawn | 13 | 16 | 50 | 0 | 8 | 5.0 | 5.0 | 12.6 | 33 |
| one_decoder_images_texture | 1 hard, 2 image, 2 seamless | drawn | 14 | 14 | 283 | 0 | 1 | 0.0 | 0.0 | 0.0 | 33 |
| one_decoder_surface | 6 hard | codec | 234 | 239 | 253 | 0 | 0 | 0.0 | 0.0 | 0.0 | 67 |
| one_decoder_texture | 6 hard | drawn | 261 | 270 | 301 | 0 | 1 | 0.0 | 0.0 | 0.0 | 50 |
| page_sound_texture | 3 image, 3 seamless, 2 web | drawn | 31 | 31 | n/a | 0 | 1 | 0.0 | 0.0 | 0.0 | 50 |
| page_video_under_texture |  | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a |
| pages_texture | 1 image, 6 web | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | 67 |
| recreate_texture | 1 image, 4 seamless, 1 web | drawn | 15 | 15 | 50 | 0 | 11 | 13.7 | 30.0 | 0.0 | 67 |
| reuse_fast_texture | 15 queued | drawn | -34 | -27 | 0 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| reuse_hard_cuts_texture | 6 queued | drawn | -40 | -31 | 0 | 0 | 1 | 2.9 | 2.9 | 1.4 | 50 |
| reuse_mixed_texture | 7 seamless | drawn | 9 | 16 | 50 | 0 | 9 | 5.0 | 12.6 | 0.0 | 33 |
| reuse_same_surface | 6 queued | codec | -14 | -8 | 0 | 0 | 0 | 0.0 | 0.0 | 0.0 | 34 |
| reuse_same_texture | 6 queued | drawn | -39 | -33 | 0 | 0 | 1 | 0.0 | 0.0 | 0.0 | 33 |
| rotated | 3 seamless | drawn | 7 | 7 | 50 | 0 | 2 | 2.5 | 2.5 | 5.0 | 17 |
| same_surface | 6 seamless | codec | 97 | 104 | 123 | 0 | 0 | 0.0 | 0.0 | 0.0 | 50 |
| same_texture | 6 seamless | drawn | 6 | 16 | 50 | 0 | 2 | 1.4 | 1.4 | 0.0 | 17 |
| short_cut_texture | 6 seamless | drawn | 11 | 13 | 50 | 0 | 4 | 5.8 | 11.6 | 5.8 | 33 |
| sound_surface | 4 seamless | codec | 153 | 158 | 178 | 0 | 0 | 1.9 | 0.0 | 0.0 | 50 |
| sound_texture | 4 seamless | drawn | 13 | 13 | 60 | 0 | 2 | 15.7 | 15.7 | 5.9 | 33 |
| strip_surface | 2 image, 3 seamless, 1 video, 2 web | codec, none | 139 | 139 | 159 | 0 | 0 | 0.0 | 0.0 | 2.5 | 100 |
| strip_texture | 2 image, 3 seamless, 1 video, 2 web | drawn, none | 5 | 5 | 50 | 0 | 3 | 57.8 | 90.5 | 0.0 | 100 |
| synced_reuse_texture | 6 seek | drawn | -9043 | -4412 | 100 | 1 | 3 | 16.0 | 0.0 | 0.0 | 17 |
| synced_texture | 6 seamless | drawn | -8933 | -4380 | 67 | 2 | 1 | 15.1 | 3.0 | 3.0 | 17 |
| trigger_reuse_texture | 6 seek | drawn | 79 | 92 | 50 | 0 | 2 | 0.0 | 0.0 | 0.0 | 17 |
| trigger_surface | 6 seamless | codec | 108 | 114 | 59 | 0 | 0 | 0.0 | 0.0 | 0.0 | 67 |
| trigger_texture | 6 seamless | drawn | 10 | 15 | 0 | 0 | 1 | 0.0 | 0.0 | 0.0 | 33 |
| trim_memory_texture | 1 image, 4 seamless, 1 web | drawn | 3 | 15 | 50 | 0 | 11 | 2.5 | 5.0 | 0.0 | 200 |
| unstaged_texture | 6 seamless | drawn | 265 | 287 | 317 | 0 | 1 | 1.4 | 1.4 | 0.0 | 33 |

## Video decoders

c2.mtk.av1.decoder, c2.mtk.avc.decoder, c2.mtk.avs.decoder, c2.mtk.flv.decoder, c2.mtk.h263.decoder, c2.mtk.hevc.decoder, c2.mtk.mjpeg.decoder, c2.mtk.mpeg2.decoder, c2.mtk.mpeg4.decoder, c2.mtk.vc1.decoder, c2.mtk.vp8.decoder, c2.mtk.vp9.decoder, c2.mtk.wmv3.decoder, c2.android.av1.decoder, c2.android.avc.decoder, OMX.google.h264.decoder, c2.android.h263.decoder, OMX.google.h263.decoder, c2.android.hevc.decoder, OMX.google.hevc.decoder, c2.android.mpeg4.decoder, OMX.google.mpeg4.decoder, c2.android.vp8.decoder, OMX.google.vp8.decoder, c2.android.vp9.decoder, OMX.google.vp9.decoder.
