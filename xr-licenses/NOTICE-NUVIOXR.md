# NuvioXR: open-source work and models

NuvioXR is a modified version of NuvioTV (https://github.com/NuvioMedia/NuvioTV) that runs on Android VR headsets. The changes were made from December 2026 on. NuvioXR is free software under the GNU General Public License, version 3 (https://www.gnu.org/licenses/gpl-3.0.html), and comes with no warranty. The licence text is in the file LICENSE of the source code and is also packed into the app file. The source code of a build is published with the release it came from.

This list covers what the VR version adds or relies on. NuvioTV's own credits are in the other sections of the Licenses & Attribution screen and in the notice files of the app.

NuvioXR is an unofficial version, not made or supported by the Nuvio team. Its source code, releases and problem reports are at https://github.com/darkflame91/NuvioXR.

NuvioXR is a non-commercial project: it is free of charge and is not made to earn money. The depth models below are included for that non-commercial use.

## Code from other projects

### ISO Player

- Authors: qualiaware and the ISO Player contributors
- Licence: GNU General Public License, version 3 (https://www.gnu.org/licenses/gpl-3.0.html)
- Source: https://github.com/qualiaware/iso-player (commit ffa53b6)
- Used for: showing Dolby Vision profile 5 and 20 films in normal colours
- Changed on 2026-12-23: DoviRpu.kt was moved to another package and extended (profile, base layer range and colour space are kept, a check whether the picture needs the metadata at all, a log description). DoviGl.kt became DoviShader.kt: only the path to standard dynamic range is kept, constants are folded, the tone curve is a tested function and the colour maths is baked into a table. The files name their source at the top.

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

## Read as a reference, no code included

Parts of NuvioXR were written from the descriptions or formats of these projects.

- VideoFrameVR (H.264 MVC rewriting): https://github.com/seaweeduk/VideoFrameVR
- SharpMediaFoundationInterop (MV-HEVC rewriting): https://github.com/jimm98y/SharpMediaFoundationInterop
- libudfread and libbluray by VideoLAN (disc images and playlists): https://code.videolan.org/videolan/libbluray
- tsMuxer (3D playlist tables): https://github.com/justdan96/tsMuxer
- OFSExtractor (3D subtitle depth): https://github.com/TheGreatMcPain/OFSExtractor
- libdovi and FFmpeg (Dolby Vision metadata layout): https://github.com/quietvoid/dovi_tool

## MIT License

Applies to the parts above that name MIT, with these copyright notices:

- ZipDepth: Copyright (c) 2026 Fabio Tosi
- ZipDepth EdgePad: Copyright (c) 2026 Fabio Tosi (ZipDepth, the weights these models derive from); Copyright (c) 2026 The Nightfall authors (the fine-tuned weights and the exported graphs)
- ONNX Runtime: Copyright (c) Microsoft Corporation
- JsonCpp: Copyright (c) 2007-2010 Baptiste Lepilleur and The JsonCpp Authors
- jnipp: Copyright (c) 2016 Mitchell Dowd

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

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
