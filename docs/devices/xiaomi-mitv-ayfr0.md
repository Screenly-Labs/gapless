# Xiaomi MiTV-AYFR0

Android 11 (API 30), soul. Measured on 2026-12-12 at commit 563aa13 with `devicetest/run.py`, on a display refreshing at 60 Hz.

Skipped, since no decoder declares it can play their clips, or they run only with --risky: beyond_caps_tried_texture, uhd_mixed_texture, uhd_surface, uhd_texture, uhd_unsized_texture.

## Cuts and smoothness

Times in ms. Late is from a cut being due to the new clip's first frame on screen; freeze is how long the last frame before a cut stayed up beyond its own duration; lost is frames of the new clip never shown at its start. `docs/device-scenarios.md` defines each number.

| scenario | cuts | frames | late p50 | late p95 | freeze p95 | lost max | skipped max | stutters/min | unshown/min | dropped/min | UI stall p95 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| animated_texture | 19 image, 4 seamless | drawn | 10 | 14 | n/a | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| audio_only_texture | 4 seamless | drawn | 0 | 0 | n/a | 0 | 1 | 88.8 | 0.0 | 0.0 | 17 |
| background_surface | 1 image, 4 seamless, 1 web | codec | 90 | 90 | 384 | 0 | 0 | 14.4 | 51.7 | 0.0 | 17 |
| background_texture | 1 image, 4 seamless, 1 web | drawn | 5 | 5 | 33 | 0 | 8 | 0.0 | 0.0 | 0.0 | 17 |
| beyond_caps_texture | 2 seamless, 1 video | drawn | 2 | 2 | 33 | 0 | 2 | 0.0 | 0.0 | 0.0 | 17 |
| broken_pages_texture | 1 seamless, 4 web | drawn | 25 | 25 | n/a | 0 | 1 | 0.0 | 0.0 | n/a | 33 |
| broken_texture | 1 image, 3 seamless, 2 video | drawn | 4 | 4 | 33 | 0 | 1 | 5.7 | 2.8 | 0.0 | 17 |
| config_change_surface | 6 seamless | codec | 129 | 151 | 450 | 1 | 0 | 13.8 | 42.9 | 0.0 | 50 |
| config_change_texture | 6 seamless | drawn | 3 | 17 | 50 | 0 | 1 | 5.8 | 1.4 | 37.4 | 17 |
| content_surface | 1 image, 4 seamless, 1 web | codec | 97 | 103 | 400 | 1 | 0 | 24.1 | 83.1 | 0.0 | 83 |
| content_texture | 1 image, 4 seamless, 1 web | drawn | 11 | 16 | 33 | 0 | 11 | 2.5 | 17.6 | 0.0 | 50 |
| fast_surface | 15 seamless | codec | 104 | 111 | 434 | 1 | 0 | 0.0 | 0.0 | 0.0 | 33 |
| fast_texture | 15 seamless | drawn | 13 | 16 | 50 | 0 | 2 | 0.0 | 0.0 | 0.0 | 17 |
| hard_cuts_surface | 6 hard | codec | 325 | 334 | 617 | 0 | 1 | 12.3 | 49.0 | 0.0 | 83 |
| hard_cuts_texture | 6 hard | drawn | 251 | 252 | 284 | 0 | 1 | 0.0 | 0.0 | 0.0 | 83 |
| images_texture | 15 image | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | 17 |
| layers_budget_surface | 10 hard | codec | 367 | 490 | 751 | 0 | 3 | 18.8 | 64.4 | 0.0 | 100 |
| layers_budget_texture | 10 hard | drawn | 351 | 403 | 434 | 0 | 2 | 0.8 | 0.0 | 0.0 | 83 |
| layers_pages_texture | 3 image, 2 seamless, 5 web | drawn | 2 | 2 | n/a | 0 | 5 | 236.1 | 311.4 | 0.0 | 100 |
| layers_reject_texture | 2 hard, 2 video | drawn, none | 235 | 235 | 267 | 0 | 1 | 0.0 | 0.0 | 0.0 | 67 |
| layers_surface | 10 seamless | codec | 92 | 105 | 384 | 0 | 2 | 23.1 | 65.0 | 0.0 | 17 |
| layers_texture | 10 seamless | drawn | 7 | 11 | 50 | 0 | 2 | 9.2 | 4.2 | 47.0 | 17 |
| layouts_texture | 2 seamless | drawn, none | 14 | 14 | 0 | 0 | 1 | 15.8 | 7.9 | 59.3 | 17 |
| mixed_surface | 7 seamless | codec | 91 | 115 | 444 | 1 | 7 | 67.0 | 229.3 | 0.0 | 17 |
| mixed_texture | 7 seamless | drawn | 4 | 13 | 50 | 0 | 5 | 1.3 | 1.3 | 0.0 | 17 |
| one_decoder_images_texture | 1 hard, 2 image, 2 seamless | drawn | 5 | 5 | 300 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| one_decoder_surface | 6 hard | codec | 298 | 310 | 601 | 0 | 0 | 4.6 | 18.3 | 0.0 | 83 |
| one_decoder_texture | 6 hard | drawn | 234 | 236 | 267 | 0 | 1 | 0.0 | 0.0 | 0.0 | 67 |
| page_sound_texture | 3 image, 3 seamless, 2 web | drawn | 22 | 22 | n/a | 0 | 1 | 0.0 | 0.0 | 0.0 | 33 |
| page_video_under_texture |  | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a |
| pages_texture | 1 image, 6 web | none | n/a | n/a | n/a | n/a | n/a | n/a | n/a | n/a | 50 |
| recreate_texture | 1 image, 4 seamless, 1 web | drawn | 10 | 10 | 33 | 0 | 8 | 0.0 | 0.0 | 0.0 | 33 |
| reuse_fast_texture | 15 queued | drawn | 40 | 54 | 83 | 3 | 0 | 0.0 | 0.0 | 0.0 | 17 |
| reuse_hard_cuts_texture | 6 queued | drawn | -34 | -31 | 0 | 0 | 0 | 1.4 | 0.0 | 0.0 | 17 |
| reuse_mixed_texture | 7 seamless | drawn | 3 | 5 | 43 | 0 | 4 | 6.3 | 6.3 | 0.0 | 17 |
| reuse_same_surface | 6 queued | codec | 73 | 79 | 0 | 0 | 0 | 16.1 | 64.4 | 0.0 | 17 |
| reuse_same_texture | 6 queued | drawn | -33 | -30 | 0 | 0 | 0 | 0.0 | 0.0 | 0.0 | 17 |
| rotated | 3 seamless | drawn | 2 | 2 | 33 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| same_surface | 6 seamless | codec | 96 | 102 | 400 | 0 | 0 | 3.1 | 12.3 | 0.0 | 17 |
| same_texture | 6 seamless | drawn | 3 | 4 | 33 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| short_cut_texture | 6 seamless | drawn | 10 | 15 | 50 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| sound_surface | 4 seamless | codec | 114 | 124 | 260 | 0 | 6 | 128.7 | 170.3 | 0.0 | 17 |
| sound_texture | 4 seamless | drawn | 1 | 14 | 0 | 0 | 2 | 85.4 | 0.0 | 0.0 | 17 |
| strip_surface | 2 image, 3 seamless, 1 video, 2 web | codec, none | 129 | 129 | 400 | 1 | 0 | 16.1 | 50.8 | 0.0 | 50 |
| strip_texture | 2 image, 3 seamless, 1 video, 2 web | drawn, none | 10 | 10 | 50 | 0 | 3 | 25.2 | 17.6 | 0.0 | 50 |
| synced_reuse_texture | 6 seek | drawn | -9039 | -4462 | 83 | 1 | 1 | 10.6 | 0.0 | 0.0 | 17 |
| synced_texture | 6 seamless | drawn | -8924 | -4402 | 67 | 2 | 1 | 13.6 | 0.0 | 0.0 | 17 |
| trigger_reuse_texture | 6 seek | drawn | 124 | 126 | 100 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| trigger_surface | 6 seamless | codec | 97 | 105 | 100 | 1 | 0 | 12.4 | 49.6 | 0.0 | 17 |
| trigger_texture | 6 seamless | drawn | 12 | 16 | 0 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |
| trim_memory_texture | 1 image, 4 seamless, 1 web | drawn | 4 | 13 | 33 | 0 | 5 | 0.0 | 0.0 | 0.0 | 50 |
| uhd_shapes_surface | 2 hard, 5 seamless, 2 video | codec | 103 | 302 | 569 | 0 | 0 | 2.7 | 10.7 | 0.0 | 67 |
| uhd_shapes_texture | 2 hard, 5 seamless, 2 video | drawn | 13 | 253 | 284 | 0 | 5 | 7.2 | 2.9 | 0.0 | 133 |
| unstaged_texture | 6 seamless | drawn | 203 | 220 | 250 | 0 | 1 | 0.0 | 0.0 | 0.0 | 17 |

## Video decoders

OMX.amlogic.vp9.decoder.awesome2, OMX.amlogic.vp6a.decoder.sw, OMX.amlogic.vp6f.decoder.sw, OMX.amlogic.av1.decoder.awesome2, OMX.amlogic.avc.decoder.awesome2, OMX.amlogic.avs.decoder.awesome, OMX.amlogic.avs2.decoder.awesome, OMX.amlogic.dolby-vision.dvhe.decoder.awesome2, OMX.amlogic.dolby-vision.dvav.decoder.awesome2, OMX.amlogic.dolby-vision.dav1.decoder.awesome2, OMX.amlogic.hevc.decoder.awesome2, OMX.amlogic.mjpeg.decoder.awesome2, OMX.amlogic.mpeg2.decoder.awesome2, OMX.amlogic.mpeg4.decoder.awesome2, OMX.amlogic.rm10.decoder.sw, OMX.amlogic.rm20.decoder.sw, OMX.amlogic.rm30.decoder.sw, OMX.amlogic.rm40.decoder.sw, OMX.amlogic.vc1.decoder.awesome, OMX.amlogic.vp8.decoder.sw, OMX.amlogic.wmv3.decoder.sw, OMX.amlogic.wmv1.decoder.sw, OMX.amlogic.wmv2.decoder.sw, OMX.amlogic.wvc1.decoder.awesome, c2.android.h263.decoder, OMX.google.h263.decoder, c2.android.hevc.decoder, OMX.google.hevc.decoder, c2.android.mpeg4.decoder, OMX.google.mpeg4.decoder, c2.android.vp8.decoder, OMX.google.vp8.decoder, c2.android.vp9.decoder, OMX.google.vp9.decoder, OMX.google.h264.decoder.
