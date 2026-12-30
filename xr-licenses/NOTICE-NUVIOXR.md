# NuvioXR: open-source work and models

NuvioXR is a modified version of NuvioTV (https://github.com/NuvioMedia/NuvioTV) that runs on Android VR headsets. NuvioXR is free software under the GNU General Public License, version 3 (https://www.gnu.org/licenses/gpl-3.0.html), and comes with no warranty. The licence text is in the file LICENSE of the source code and is also packed into the app file. The source code of every release is published with it at https://github.com/darkflame91/NuvioXR/releases.

This list covers what the VR version adds or relies on, and the libraries that come with NuvioTV. NuvioTV's other credits are in the other sections of the Licenses & Attribution screen and in the notice files of the app.

NuvioXR is an unofficial version, not made or supported by the Nuvio team. Its source code, releases and problem reports are at https://github.com/darkflame91/NuvioXR.

NuvioXR is a non-commercial project: it is free of charge and is not made to earn money. The depth models below are included for that non-commercial use.

## Code from other projects

### ISO Player

- Authors: qualiaware and the ISO Player contributors
- Licence: GNU General Public License, version 3 (https://www.gnu.org/licenses/gpl-3.0.html)
- Source: https://github.com/qualiaware/iso-player (commit ffa53b6)
- Used for: showing Dolby Vision profile 5 and 20 films in normal colours
- Changed from 2026-12-23 on: DoviRpu.kt was moved to another package and extended (profile, base layer range and colour space are kept, a check whether the picture needs the metadata at all, a log description). DoviGl.kt became DoviShader.kt: only the path to standard dynamic range is kept, constants are folded, the tone curve is a tested function and the colour maths is baked into a table. The files name their source at the top.

## Models

### ZipDepth (2D to 3D)

- Authors: Fabio Tosi, Luca Bartolomei, Matteo Poggi and Stefano Mattoccia (University of Bologna)
- Licence: MIT (text below), Copyright (c) 2026 Fabio Tosi
- Source: https://github.com/fabiotosi92/ZipDepth (commit 91f3fd2, checkpoint zipdepth_base_npu)
- What we changed: the checkpoint was exported to ONNX at 384 x 224, and a second copy was reduced to 8-bit (int8). No retraining.
- The authors state that the model was trained with depth maps made by Depth Anything V2 Large. That model is not part of this app.

### ZipDepth EdgePad, widescreen (2D to 3D)

- Authors: the Nightfall authors, from ZipDepth (above)
- Licence: MIT (text below), Copyright (c) 2026 Fabio Tosi (ZipDepth, the weights this model derives from), Copyright (c) 2026 The Nightfall authors (the fine-tuned weights and the exported graph)
- Source: https://github.com/tB0nE/nightfall (release edgepad-models-2026-10-08, files zipdepth_wide_512x288.onnx for the processor and zipdepth-wide-512x288-edgepad-gpu.tflite for the graphics chip)
- What we changed: both files are used as they were published, and a copy of the first was reduced to 8-bit (int8). No retraining.

## Libraries

### Khronos OpenXR loader for Android 1.1.65

- Authors: The Khronos Group Inc. and contributors. Copyright (c) The Khronos Group Inc.
- Licence: Apache-2.0 (text below)
- Source: https://github.com/KhronosGroup/OpenXR-SDK
- Unchanged. The loader contains the three parts below.

### JsonCpp (inside the OpenXR loader)

- Authors: Baptiste Lepilleur and The JsonCpp Authors
- Licence: public domain or MIT (text below)
- Source: https://github.com/open-source-parsers/jsoncpp

### jnipp (inside the OpenXR loader)

- Author: Mitchell Dowd
- Licence: MIT (text below)
- Source: https://github.com/mitchdowd/jnipp

### android-jni-wrappers (inside the OpenXR loader)

- Authors: Collabora, Ltd.
- Licence: Boost Software License 1.0 (https://www.boost.org/LICENSE_1_0.txt)
- Source: https://github.com/KhronosGroup/OpenXR-SDK/tree/release-1.1.65/src/external/android-jni-wrappers

### ONNX Runtime 1.28.2 (runs the depth models)

- Authors: Microsoft Corporation and contributors
- Licence: MIT (text below)
- Source: https://github.com/microsoft/onnxruntime
- Unchanged. The library comes with sherpa-onnx; NuvioXR also builds with its C headers.

### LiteRT 2.5.0 (runs the depth model on the graphics chip)

- Authors: Google LLC and the TensorFlow Authors
- Licence: Apache-2.0 (text below)
- Source: https://github.com/google-ai-edge/LiteRT
- Unchanged, from Google's Maven repository. The notices of the parts inside it are packed into the app file (assets/litert/THIRD_PARTY_NOTICE.txt).

### AndroidX Media3 (ExoPlayer)

- Authors: The Android Open Source Project
- Licence: Apache-2.0 (text below)
- Source: https://github.com/androidx/media
- NuvioXR uses NuvioTV's build of it and adds the 3D and disc handling around it.

### kotlinx.serialization

- Authors: JetBrains and contributors
- Licence: Apache-2.0 (text below)
- Source: https://github.com/Kotlin/kotlinx.serialization

### LLVM C++ standard library (libc++)

- Authors: The LLVM Project contributors
- Licence: Apache-2.0 with LLVM exceptions (https://llvm.org/LICENSE.txt)
- Source: https://github.com/llvm/llvm-project

## Libraries from Nuvio TV

These parts come with NuvioTV and are used as it ships them. Licence texts are at the end of this file. Parts under the GPL "or later", and those under the LGPL-2.1 "or later" (as its section 3 allows), are passed on under the GPL, version 3, like the app itself.

### Players and video

- FFmpeg (sound decoding and downmix, file information, and inside mpv, whose copy with dav1d also decodes AV1 for NuvioXR's own player): Copyright (c) 2000-2026 the FFmpeg developers. LGPL-2.1 or later; the build inside mpv is GPL-3.0 or later. This software is based in part on the work of the Independent JPEG Group. https://git.ffmpeg.org/ffmpeg.git
- Downmix code from Kodi (inside the FFmpeg sound decoder): Copyright (C) 2010-2018 Team Kodi. GPL-2.0 or later. https://github.com/xbmc/xbmc
- mpv / libmpv (second player): Copyright (c) 2000-2026 mpv/MPlayer/mplayer2 projects. GPL-2.0 or later. https://github.com/mpv-player/mpv
- mpv-android library (runs mpv on Android): Copyright (c) 2016 Ilya Zhuravlev, Copyright (c) 2016 sfan5. MIT. Build scripts and versions of all parts inside mpv: https://github.com/abdallahmehiz/mpv-android/tree/v0.2.2
- nextlib mediainfo (reads file information; NuvioTV's own build): Copyright (c) Anil Beesetti and contributors. GPL-3.0. https://github.com/anilbeesetti/nextlib
- libdovi (Dolby Vision metadata): Copyright (c) 2026 quietvoid. MIT. https://github.com/quietvoid/dovi_tool
- Rust parts inside libdovi, MIT: bitvec and wyz, Copyright (c) 2018 myrrlyn (Alexander Payne); funty, Copyright (c) 2020 myrrlyn (Alexander Payne); radium, Copyright (c) 2019 kneecaw (Nika Layzell); tap, Copyright (c) 2017 Elliot Linder. https://github.com/ferrilab/bitvec
- Rust parts inside libdovi, Apache-2.0: the Rust standard library, anyhow, bitstream-io, crc, tinyvec. https://crates.io
- libgav1 (AV1 video), with Abseil and cpu_features: Copyright (c) Google LLC and the authors. Apache-2.0. https://chromium.googlesource.com/codecs/libgav1

### Parts inside mpv

- dav1d (AV1 video): Copyright (c) 2018-2025, VideoLAN and dav1d authors. BSD-2-Clause. https://code.videolan.org/videolan/dav1d
- libplacebo (picture output): Copyright (c) Niklas Haas and contributors. LGPL-2.1 or later. https://github.com/haasn/libplacebo
- shaderc and SPIRV-Tools (shaders): Copyright (c) Google LLC, The Khronos Group Inc. and the authors. Apache-2.0. https://github.com/google/shaderc
- glslang (shaders): Copyright (C) 2002-2005 3Dlabs Inc. Ltd., 2012-2015 LunarG, Inc., 2015-2018 Google, Inc., 2017, 2019 ARM Limited, 2020 The Khronos Group Inc. and others. BSD-3-Clause and similar. https://github.com/KhronosGroup/glslang
- Rubber Band (playback speed): Copyright 2007-2024 Particular Programs Ltd. GPL-2.0 or later. https://github.com/breakfastquay/rubberband
- Mbed TLS (secure connections, also inside nextlib): Copyright The Mbed TLS Contributors. Apache-2.0. https://github.com/Mbed-TLS/mbedtls
- curl: Copyright (c) 1996 - 2026, Daniel Stenberg, daniel@haxx.se, and many contributors. curl licence. https://curl.se
- nghttp2 (HTTP/2): Copyright (c) 2012, 2014, 2015, 2016 Tatsuhiro Tsujikawa, Copyright (c) 2012, 2014, 2015, 2016 nghttp2 contributors. MIT. https://github.com/nghttp2/nghttp2
- libxml2: Copyright (C) 1998-2012 Daniel Veillard, Copyright (C) The Libxml2 Contributors. MIT. https://gitlab.gnome.org/GNOME/libxml2
- Lua 5.2.4 (scripts): Copyright (C) 1994-2015 Lua.org, PUC-Rio. MIT. https://www.lua.org
- fzy (search in mpv's console): Copyright (c) 2020 Seth Warn. MIT. https://github.com/swarn/fzy-lua
- Droid Sans Fallback (font): Copyright (c) 2006 Google Corporation. Apache-2.0. https://android.googlesource.com/platform/frameworks/base
- List of root certificates from Mozilla. MPL-2.0. https://curl.se/docs/caextract.html

### Subtitles

- nuvio-libass (styled subtitles): the NuvioTV team, with work from Plezy by edde746 (GPL-3.0, https://github.com/edde746/plezy) and from libass-android (MIT, Copyright (c) 2025 peerless2012, https://github.com/peerless2012/libass-android). https://github.com/NuvioMedia/nuvio-libass
- libass (in mpv too, like the next five): Copyright (C) 2006-2016 libass contributors. ISC. https://github.com/libass/libass (in nuvio-libass: https://github.com/Laskco/mpvNova-libass)
- FreeType: Portions of this software are copyright (c) 2026 The FreeType Project (www.freetype.org). All rights reserved. FreeType License. https://freetype.org
- FriBidi: Copyright (c) Behdad Esfahbod, Dov Grobgeld, Roozbeh Pournader and others. LGPL-2.1 or later. https://github.com/fribidi/fribidi
- HarfBuzz: copyright notices and "Old MIT" licence below. https://github.com/harfbuzz/harfbuzz
- Fontconfig: copyright notices and licence below. https://gitlab.freedesktop.org/fontconfig/fontconfig
- libunibreak: Copyright (C) Wu Yongwei, Tom Hacohen, Petr Filipsky, Andreas Röver. zlib licence. https://github.com/adah1972/libunibreak
- Expat (only in nuvio-libass): Copyright (c) 1998-2000 Thai Open Source Software Center Ltd and Clark Cooper, Copyright (c) 2001-2026 Expat maintainers. MIT. https://github.com/libexpat/libexpat

### Sound and speech

- libiamf (IAMF sound): Copyright (c) 2022, Alliance for Open Media. BSD-3-Clause-Clear. https://github.com/AOMediaCodec/libiamf
- Speex resampler (inside libiamf): Copyright 2002-2008 Xiph.org Foundation, 2002-2008 Jean-Marc Valin, 2005-2007 Analog Devices Inc., 2005-2008 Commonwealth Scientific and Industrial Research Organisation (CSIRO), 1993, 2002, 2006 David Rowe, 2003 EpicGames, 1992-1994 Jutta Degener, Carsten Bormann. BSD-3-Clause. https://github.com/xiph/speexdsp
- sherpa-onnx 1.13.8 (matches subtitles to speech), with kaldi-decoder, kaldifst, kaldi-native-fbank, OpenFst and simple-sentencepiece: Copyright (c) Xiaomi Corporation and the authors. Apache-2.0. https://github.com/k2-fsa/sherpa-onnx
- eSpeak NG and piper-phonemize (inside sherpa-onnx): Copyright (C) 2005 to 2014 Jonathan Duddington, Copyright (C) 2015-2017 Reece H. Dunn. GPL-3.0 or later. https://github.com/csukuangfj/espeak-ng
- Smaller parts inside sherpa-onnx: Eigen (MPL-2.0, https://gitlab.com/libeigen/eigen); JSON for Modern C++, Copyright (c) 2013-2026 Niels Lohmann (MIT); KISS FFT, Copyright (c) 2003-2010 Mark Borgerding (BSD-3-Clause); hclust-cpp, Copyright (c) 2011 Daniel Müllner, 2018 Christoph Dalitz (BSD-2-Clause); Darts-clone, Copyright (c) 2008-2014, Susumu Yata (BSD-2-Clause)
- Silero VAD (finds speech): Copyright (c) 2020-present Silero Team. MIT. https://github.com/snakers4/silero-vad

### Torrents, Usenet, connections

- Nuvio Engine (torrents), with libtorrent, Boost and OpenSSL: the NuvioTV team. GPL-3.0 or later. Notices and licences of its parts are packed into the app file (META-INF/NUVIO_ENGINE_THIRD_PARTY_NOTICES.md and beside it). https://github.com/NuvioMedia/nuvio-engine
- Nuvio Usenet engine, with the Go libraries it uses: the NuvioTV team. GPL-3.0. Notices and licences of its parts are packed into the app file (assets/Usenet-engine-NOTICE.md and beside it). https://github.com/NuvioMedia/nuvio-usenet-engine
- Conscrypt 2.5.2 (secure connections): Copyright 2016 The Android Open Source Project. Apache-2.0. Contains modified portions of Netty (http://netty.io/) and Apache Harmony (https://harmony.apache.org/), both Apache-2.0. https://github.com/google/conscrypt
- BoringSSL (inside Conscrypt): Copyright (c) 1998-2011 The OpenSSL Project, Copyright (C) 1995-1998 Eric Young, Copyright (c) 2015, Google Inc., Copyright (c) 2015-2016 the fiat-crypto authors. OpenSSL and SSLeay licences, ISC, MIT. This product includes software developed by the OpenSSL Project for use in the OpenSSL Toolkit (http://www.openssl.org/). This product includes cryptographic software written by Eric Young (eay@cryptsoft.com). This product includes software written by Tim Hudson (tjh@cryptsoft.com). https://boringssl.googlesource.com/boringssl
- NanoHTTPD (local web server): Copyright (c) 2012-2013 by Paul S. Hawke, 2001,2005-2013 by Jarno Elonen, 2010 by Konstantinos Togias. BSD-3-Clause. https://github.com/NanoHttpd/nanohttpd
- supabase-kt (account sync): Copyright (c) 2025 Jan Tennert. MIT. https://github.com/supabase-community/supabase-kt
- Public Suffix List (inside OkHttp): Mozilla Foundation. MPL-2.0. https://publicsuffix.org

### Plugins and error reports

- QuickJS-ng 0.14.0 (runs plugins): Copyright (c) 2017-2026 Fabrice Bellard, Copyright (c) 2017-2024 Charlie Gordon, Copyright (c) 2023-2026 Ben Noordhuis, Copyright (c) 2023-2026 Saúl Ibarra Corretgé. MIT. https://github.com/quickjs-ng/quickjs
- quickjs-kt (connects QuickJS to the app; changed by NuvioTV): dokar3 and contributors. Apache-2.0. https://github.com/dokar3/quickjs-kt
- CloudStream library, NiceHttp and NewPipe Extractor (plugins): the CloudStream, NiceHttp and NewPipe authors. GPL-3.0. https://github.com/recloudstream/cloudstream , https://github.com/Blatzar/NiceHttp , https://github.com/TeamNewPipe/NewPipeExtractor
- FuzzyWuzzy for Java (compares titles, comes with CloudStream): the FuzzyWuzzy authors. GPL-2.0. https://github.com/xdrop/fuzzywuzzy
- jsoup (reads web pages): Copyright (c) 2009-2025 Jonathan Hedley. MIT. https://jsoup.org
- crypto-js: Copyright (c) 2009-2013 Jeff Mott, Copyright (c) 2013-2016 Evan Vosberg. MIT. https://github.com/brix/crypto-js
- RE2/J (text search): Copyright (c) 2009 The Go Authors. BSD-3-Clause. https://github.com/google/re2j
- Sentry (error reports): Copyright (c) 2019 Sentry and individual contributors, Copyright (c) 2015 Salomon BRYS for Android ANRWatchDog. MIT. Notices of its parts are packed into the app file (META-INF/SENTRY_THIRD_PARTY_NOTICES.md). https://github.com/getsentry/sentry-java , https://github.com/getsentry/sentry-native
- libunwindstack (inside Sentry): Copyright 2005-2019 The Android Open Source Project, Copyright 2019 Functional Software Inc. Apache-2.0. https://github.com/getsentry/libunwindstack-ndk

### Other libraries and fonts

- SLF4J: Copyright (c) 2004-2022 QOS.ch Sarl (Switzerland). MIT. https://www.slf4j.org
- Epitaph: Copyright (c) 2026 Above Vacant. MIT. https://github.com/abovevacant/epitaph
- Apache-2.0, each with its authors: AndroidX and Jetpack Compose, Kotlin and the kotlinx libraries, Ktor, Dagger and Hilt, Guava, Gson, OkHttp, Okio, Retrofit, Moshi, Coil, Lottie, Haze, AndroidSVG, Accompanist, ZXing, Jackson, nanojson, tmdb-java, Kermit, Multiplatform Settings, KotlinCrypto, JetBrains Markdown, Multiplatform Markdown Renderer.
- Jackson JSON processor: Copyright 2007-, Tatu Saloranta (tatu.saloranta@iki.fi). It was originally written by Tatu Saloranta, has been in development since 2007 and is developed by a community of developers. https://github.com/FasterXML/jackson
- Fonts under the SIL Open Font License 1.1 (https://openfontlicense.org): Inter, Copyright 2016 The Inter Project Authors; DM Sans, Copyright 2014 The DM Sans Project Authors; Open Sans, Copyright 2020 The Open Sans Project Authors.

## Surroundings (scenes, models, textures)

- Camp projector: NuvioXR's own artwork, drawn by code. Licence: GPL-3.0, as the rest of the app.

- Home theater and grand theater: NuvioXR's own models and light, made in Blender. Licence: GPL-3.0, as the rest of the app. Textures used in them, reworked by us, all CC0 1.0 (https://creativecommons.org/publicdomain/zero/1.0/):

### Black Walnut Veneer 02

- Author: Jenelle van Heerden (Poly Haven)
- Source: https://polyhaven.com/a/black_walnut_veneer_02

### Brown Leather

- Author: Rob Tuytel (Poly Haven)
- Source: https://polyhaven.com/a/brown_leather

### Poly Wool Herringbone

- Author: colormass, Rico Cilliers (Poly Haven)
- Source: https://polyhaven.com/a/poly_wool_herringbone

### Velour Velvet

- Author: colormass, Rico Cilliers (Poly Haven)
- Source: https://polyhaven.com/a/velour_velvet

### Carpet012

- Author: Lennart Demes (ambientCG)
- Source: https://ambientcg.com/view?id=Carpet012

## Sound

- Filters for spatial sound: computed by NuvioXR's own program from a simple model of a head, no measurements by others. Licence: GPL-3.0, as the rest of the app.

## Read as a reference, no code included

Parts of NuvioXR were written from the descriptions or formats of these projects.

- VideoFrameVR (H.264 MVC rewriting): https://github.com/seaweeduk/VideoFrameVR
- SharpMediaFoundationInterop (MV-HEVC rewriting): https://github.com/jimm98y/SharpMediaFoundationInterop
- libudfread and libbluray by VideoLAN (disc images and playlists): https://code.videolan.org/videolan/libbluray
- tsMuxer (3D playlist tables): https://github.com/justdan96/tsMuxer
- OFSExtractor (3D subtitle depth): https://github.com/TheGreatMcPain/OFSExtractor
- libdovi and FFmpeg (Dolby Vision metadata layout): https://github.com/quietvoid/dovi_tool

## MIT License

Applies to the parts above that name MIT. The copyright notices of the libraries from Nuvio TV are in their lines above; the others are:

- ZipDepth: Copyright (c) 2026 Fabio Tosi
- ZipDepth EdgePad: Copyright (c) 2026 Fabio Tosi (ZipDepth, the weights these models derive from); Copyright (c) 2026 The Nightfall authors (the fine-tuned weights and the exported graphs)
- ONNX Runtime: Copyright (c) Microsoft Corporation
- JsonCpp: Copyright (c) 2007-2010 Baptiste Lepilleur and The JsonCpp Authors
- jnipp: Copyright (c) 2016 Mitchell Dowd

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## BSD licences

Applies to the parts above that name a BSD licence, with the copyright notices in their lines. All rights reserved by the copyright holders named there.

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.

3. (not in BSD-2-Clause) Neither the name of the copyright holder nor the names of its contributors may be used to endorse or promote products derived from this software without specific prior written permission. The names meant are: Alliance for Open Media (libiamf), the Xiph.org Foundation (Speex), 3Dlabs Inc. Ltd. (glslang), Google Inc. (RE2/J), the NanoHttpd organization (NanoHTTPD), Mark Borgerding (KISS FFT).

BSD-3-Clause-Clear (libiamf) adds: NO EXPRESS OR IMPLIED LICENSES TO ANY PARTY'S PATENT RIGHTS ARE GRANTED BY THIS LICENSE.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

## ISC License

Applies to libass and to Google's own code in BoringSSL.

Permission to use, copy, modify, and/or distribute this software for any purpose with or without fee is hereby granted, provided that the above copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.

## curl licence

Permission to use, copy, modify, and distribute this software for any purpose with or without fee is hereby granted, provided that the above copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF THIRD PARTY RIGHTS. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall not be used in advertising or otherwise to promote the sale, use or other dealings in this Software without prior written authorization of the copyright holder.

## HarfBuzz licence ("Old MIT")

- Copyright © 2010-2022 Google, Inc.
- Copyright © 2015-2020 Ebrahim Byagowi
- Copyright © 2019,2020 Facebook, Inc.
- Copyright © 2012,2015 Mozilla Foundation
- Copyright © 2011 Codethink Limited
- Copyright © 2008,2010 Nokia Corporation and/or its subsidiary(-ies)
- Copyright © 2009 Keith Stribley
- Copyright © 2011 Martin Hosken and SIL International
- Copyright © 2007 Chris Wilson
- Copyright © 2005,2006,2020,2021,2022,2023 Behdad Esfahbod
- Copyright © 2004,2007,2008,2009,2010,2013,2021,2022,2023 Red Hat, Inc.
- Copyright © 1998-2005 David Turner and Werner Lemberg
- Copyright © 2016 Igalia S.L.
- Copyright © 2022 Matthias Clasen
- Copyright © 2018,2021 Khaled Hosny
- Copyright © 2018,2019,2020 Adobe, Inc
- Copyright © 2013-2015 Alexei Podtelezhnikov

Permission is hereby granted, without written agreement and without license or royalty fees, to use, copy, modify, and distribute this software and its documentation for any purpose, provided that the above copyright notice and the following two paragraphs appear in all copies of this software.

IN NO EVENT SHALL THE COPYRIGHT HOLDER BE LIABLE TO ANY PARTY FOR DIRECT, INDIRECT, SPECIAL, INCIDENTAL, OR CONSEQUENTIAL DAMAGES ARISING OUT OF THE USE OF THIS SOFTWARE AND ITS DOCUMENTATION, EVEN IF THE COPYRIGHT HOLDER HAS BEEN ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

THE COPYRIGHT HOLDER SPECIFICALLY DISCLAIMS ANY WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE. THE SOFTWARE PROVIDED HEREUNDER IS ON AN "AS IS" BASIS, AND THE COPYRIGHT HOLDER HAS NO OBLIGATION TO PROVIDE MAINTENANCE, SUPPORT, UPDATES, ENHANCEMENTS, OR MODIFICATIONS.

## Fontconfig licence

- Copyright © 2000,2001,2002,2003,2004,2006,2007 Keith Packard
- Copyright © 2005 Patrick Lam
- Copyright © 2007 Dwayne Bailey and Translate.org.za
- Copyright © 2009 Roozbeh Pournader
- Copyright © 2008,2009,2010,2011,2012,2013,2014,2015,2016,2017,2018,2019,2020 Red Hat, Inc.
- Copyright © 2008 Danilo Šegan
- Copyright © 2012 Google, Inc.

Permission to use, copy, modify, distribute, and sell this software and its documentation for any purpose is hereby granted without fee, provided that the above copyright notice appear in all copies and that both that copyright notice and this permission notice appear in supporting documentation, and that the name of the author(s) not be used in advertising or publicity pertaining to distribution of the software without specific, written prior permission. The authors make no representations about the suitability of this software for any purpose. It is provided "as is" without express or implied warranty.

THE AUTHOR(S) DISCLAIMS ALL WARRANTIES WITH REGARD TO THIS SOFTWARE, INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS, IN NO EVENT SHALL THE AUTHOR(S) BE LIABLE FOR ANY SPECIAL, INDIRECT OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.

## OpenSSL and SSLeay licences

Both apply to the parts of BoringSSL (inside Conscrypt) that come from OpenSSL.

### OpenSSL License

Copyright (c) 1998-2011 The OpenSSL Project. All rights reserved.

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.

3. All advertising materials mentioning features or use of this software must display the following acknowledgment: "This product includes software developed by the OpenSSL Project for use in the OpenSSL Toolkit. (http://www.openssl.org/)"

4. The names "OpenSSL Toolkit" and "OpenSSL Project" must not be used to endorse or promote products derived from this software without prior written permission. For written permission, please contact openssl-core@openssl.org.

5. Products derived from this software may not be called "OpenSSL" nor may "OpenSSL" appear in their names without prior written permission of the OpenSSL Project.

6. Redistributions of any form whatsoever must retain the following acknowledgment: "This product includes software developed by the OpenSSL Project for use in the OpenSSL Toolkit (http://www.openssl.org/)"

THIS SOFTWARE IS PROVIDED BY THE OpenSSL PROJECT ``AS IS'' AND ANY EXPRESSED OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE OpenSSL PROJECT OR ITS CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

This product includes cryptographic software written by Eric Young (eay@cryptsoft.com). This product includes software written by Tim Hudson (tjh@cryptsoft.com).

### Original SSLeay License

Copyright (C) 1995-1998 Eric Young (eay@cryptsoft.com) All rights reserved.

This package is an SSL implementation written by Eric Young (eay@cryptsoft.com). The implementation was written so as to conform with Netscapes SSL.

This library is free for commercial and non-commercial use as long as the following conditions are aheared to. The following conditions apply to all code found in this distribution, be it the RC4, RSA, lhash, DES, etc., code; not just the SSL code. The SSL documentation included with this distribution is covered by the same copyright terms except that the holder is Tim Hudson (tjh@cryptsoft.com).

Copyright remains Eric Young's, and as such any Copyright notices in the code are not to be removed. If this package is used in a product, Eric Young should be given attribution as the author of the parts of the library used. This can be in the form of a textual message at program startup or in documentation (online or textual) provided with the package.

Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the copyright notice, this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.

3. All advertising materials mentioning features or use of this software must display the following acknowledgement: "This product includes cryptographic software written by Eric Young (eay@cryptsoft.com)" The word 'cryptographic' can be left out if the rouines from the library being used are not cryptographic related :-).

4. If you include any Windows specific code (or a derivative thereof) from the apps directory (application code) you must include an acknowledgement: "This product includes software written by Tim Hudson (tjh@cryptsoft.com)"

THIS SOFTWARE IS PROVIDED BY ERIC YOUNG ``AS IS'' AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE AUTHOR OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

The licence and distribution terms for any publically available version or derivative of this code cannot be changed. i.e. this code cannot simply be copied and put under another distribution licence [including the GNU Public Licence.]

## Apache License 2.0

Apache License
Version 2.0, January 2004
http://www.apache.org/licenses/

TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

1. Definitions.

"License" shall mean the terms and conditions for use, reproduction,
and distribution as defined by Sections 1 through 9 of this document.

"Licensor" shall mean the copyright owner or entity authorized by
the copyright owner that is granting the License.

"Legal Entity" shall mean the union of the acting entity and all
other entities that control, are controlled by, or are under common
control with that entity. For the purposes of this definition,
"control" means (i) the power, direct or indirect, to cause the
direction or management of such entity, whether by contract or
otherwise, or (ii) ownership of fifty percent (50%) or more of the
outstanding shares, or (iii) beneficial ownership of such entity.

"You" (or "Your") shall mean an individual or Legal Entity
exercising permissions granted by this License.

"Source" form shall mean the preferred form for making modifications,
including but not limited to software source code, documentation
source, and configuration files.

"Object" form shall mean any form resulting from mechanical
transformation or translation of a Source form, including but
not limited to compiled object code, generated documentation,
and conversions to other media types.

"Work" shall mean the work of authorship, whether in Source or
Object form, made available under the License, as indicated by a
copyright notice that is included in or attached to the work
(an example is provided in the Appendix below).

"Derivative Works" shall mean any work, whether in Source or Object
form, that is based on (or derived from) the Work and for which the
editorial revisions, annotations, elaborations, or other modifications
represent, as a whole, an original work of authorship. For the purposes
of this License, Derivative Works shall not include works that remain
separable from, or merely link (or bind by name) to the interfaces of,
the Work and Derivative Works thereof.

"Contribution" shall mean any work of authorship, including
the original version of the Work and any modifications or additions
to that Work or Derivative Works thereof, that is intentionally
submitted to Licensor for inclusion in the Work by the copyright owner
or by an individual or Legal Entity authorized to submit on behalf of
the copyright owner. For the purposes of this definition, "submitted"
means any form of electronic, verbal, or written communication sent
to the Licensor or its representatives, including but not limited to
communication on electronic mailing lists, source code control systems,
and issue tracking systems that are managed by, or on behalf of, the
Licensor for the purpose of discussing and improving the Work, but
excluding communication that is conspicuously marked or otherwise
designated in writing by the copyright owner as "Not a Contribution."

"Contributor" shall mean Licensor and any individual or Legal Entity
on behalf of whom a Contribution has been received by Licensor and
subsequently incorporated within the Work.

2. Grant of Copyright License. Subject to the terms and conditions of
this License, each Contributor hereby grants to You a perpetual,
worldwide, non-exclusive, no-charge, royalty-free, irrevocable
copyright license to reproduce, prepare Derivative Works of,
publicly display, publicly perform, sublicense, and distribute the
Work and such Derivative Works in Source or Object form.

3. Grant of Patent License. Subject to the terms and conditions of
this License, each Contributor hereby grants to You a perpetual,
worldwide, non-exclusive, no-charge, royalty-free, irrevocable
(except as stated in this section) patent license to make, have made,
use, offer to sell, sell, import, and otherwise transfer the Work,
where such license applies only to those patent claims licensable
by such Contributor that are necessarily infringed by their
Contribution(s) alone or by combination of their Contribution(s)
with the Work to which such Contribution(s) was submitted. If You
institute patent litigation against any entity (including a
cross-claim or counterclaim in a lawsuit) alleging that the Work
or a Contribution incorporated within the Work constitutes direct
or contributory patent infringement, then any patent licenses
granted to You under this License for that Work shall terminate
as of the date such litigation is filed.

4. Redistribution. You may reproduce and distribute copies of the
Work or Derivative Works thereof in any medium, with or without
modifications, and in Source or Object form, provided that You
meet the following conditions:

(a) You must give any other recipients of the Work or
Derivative Works a copy of this License; and

(b) You must cause any modified files to carry prominent notices
stating that You changed the files; and

(c) You must retain, in the Source form of any Derivative Works
that You distribute, all copyright, patent, trademark, and
attribution notices from the Source form of the Work,
excluding those notices that do not pertain to any part of
the Derivative Works; and

(d) If the Work includes a "NOTICE" text file as part of its
distribution, then any Derivative Works that You distribute must
include a readable copy of the attribution notices contained
within such NOTICE file, excluding those notices that do not
pertain to any part of the Derivative Works, in at least one
of the following places: within a NOTICE text file distributed
as part of the Derivative Works; within the Source form or
documentation, if provided along with the Derivative Works; or,
within a display generated by the Derivative Works, if and
wherever such third-party notices normally appear. The contents
of the NOTICE file are for informational purposes only and
do not modify the License. You may add Your own attribution
notices within Derivative Works that You distribute, alongside
or as an addendum to the NOTICE text from the Work, provided
that such additional attribution notices cannot be construed
as modifying the License.

You may add Your own copyright statement to Your modifications and
may provide additional or different license terms and conditions
for use, reproduction, or distribution of Your modifications, or
for any such Derivative Works as a whole, provided Your use,
reproduction, and distribution of the Work otherwise complies with
the conditions stated in this License.

5. Submission of Contributions. Unless You explicitly state otherwise,
any Contribution intentionally submitted for inclusion in the Work
by You to the Licensor shall be under the terms and conditions of
this License, without any additional terms or conditions.
Notwithstanding the above, nothing herein shall supersede or modify
the terms of any separate license agreement you may have executed
with Licensor regarding such Contributions.

6. Trademarks. This License does not grant permission to use the trade
names, trademarks, service marks, or product names of the Licensor,
except as required for reasonable and customary use in describing the
origin of the Work and reproducing the content of the NOTICE file.

7. Disclaimer of Warranty. Unless required by applicable law or
agreed to in writing, Licensor provides the Work (and each
Contributor provides its Contributions) on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
implied, including, without limitation, any warranties or conditions
of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
PARTICULAR PURPOSE. You are solely responsible for determining the
appropriateness of using or redistributing the Work and assume any
risks associated with Your exercise of permissions under this License.

8. Limitation of Liability. In no event and under no legal theory,
whether in tort (including negligence), contract, or otherwise,
unless required by applicable law (such as deliberate and grossly
negligent acts) or agreed to in writing, shall any Contributor be
liable to You for damages, including any direct, indirect, special,
incidental, or consequential damages of any character arising as a
result of this License or out of the use or inability to use the
Work (including but not limited to damages for loss of goodwill,
work stoppage, computer failure or malfunction, or any and all
other commercial damages or losses), even if such Contributor
has been advised of the possibility of such damages.

9. Accepting Warranty or Additional Liability. While redistributing
the Work or Derivative Works thereof, You may choose to offer,
and charge a fee for, acceptance of support, warranty, indemnity,
or other liability obligations and/or rights consistent with this
License. However, in accepting such obligations, You may act only
on Your own behalf and on Your sole responsibility, not on behalf
of any other Contributor, and only if You agree to indemnify,
defend, and hold each Contributor harmless for any liability
incurred by, or claims asserted against, such Contributor by reason
of your accepting any such warranty or additional liability.

END OF TERMS AND CONDITIONS
