#!/bin/bash
# Builds depthpreview and measure (Mac): the headset's own depth strength code with ANGLE (OpenGL ES 3 from the Android
# emulator) and the judge that measures real 3D pictures. Usage: xr-scripts/depthpreview/build.sh [output folder]; default:
# build/depthpreview in the checkout (ignored by git). Needs the Android SDK (emulator, NDK) and one Gradle build before
# (OpenXR headers). Then run them with --help.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
out="${1:-$root/build/depthpreview}"
cpp="$root/xr-runtime/src/main/cpp"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
angle="$sdk/emulator/lib64/gles_angle"
ndk="$(ls -d "$sdk"/ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include | tail -1)"
openxr="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -maxdepth 11 -path '*openxr_loader_for_android*/include/openxr' -type d 2>/dev/null | tail -1)"
mkdir -p "$out/include"
for d in GLES2 GLES3 EGL KHR; do rm -rf "$out/include/$d"; cp -R "$ndk/$d" "$out/include/"; done
clang++ -std=c++17 -O3 -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-function -DEGL_NO_PLATFORM_SPECIFIC_TYPES \
    -DXR_USE_GRAPHICS_API_OPENGL_ES -DXR_USE_TIMESPEC -include "$here/shim/oes_as_2d.h" \
    -I"$here/shim" -I"$out/include" -I"$(dirname "$openxr")" -I"$cpp" -I"$here" \
    "$here/depthpreview.cpp" "$cpp/depth_range.cpp" "$cpp/quad_renderer.cpp" \
    "$angle/libEGL.dylib" "$angle/libGLESv2.dylib" -Wl,-rpath,"$angle" -o "$out/depthpreview"
# ANGLE's libraries name themselves "./lib...": look them up in the emulator's folder instead.
for l in libEGL libGLESv2; do install_name_tool -change "./$l.dylib" "@rpath/$l.dylib" "$out/depthpreview" 2>/dev/null; done
codesign -f -s - "$out/depthpreview" 2>/dev/null
clang++ -std=c++17 -O3 -Wall "$here/measure.cpp" -o "$out/measure"
echo "$out"
