#!/bin/bash
# Builds pointerpreview (Mac): the headset's own pointer shader (xr-runtime quad_renderer.cpp) with ANGLE (OpenGL ES 3 from the
# Android emulator). Usage: xr-scripts/pointerpreview/build.sh [output folder]; default: build/pointerpreview in the checkout
# (ignored by git). Needs the Android SDK (emulator, NDK) and one Gradle build before (OpenXR headers). Then run it with --help.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
out="${1:-$root/build/pointerpreview}"
cpp="$root/xr-runtime/src/main/cpp"
shim="$here/../depthpreview/shim"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
angle="$sdk/emulator/lib64/gles_angle"
ndk="$(ls -d "$sdk"/ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include | tail -1)"
openxr="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -maxdepth 11 -path '*openxr_loader_for_android*/include/openxr' -type d 2>/dev/null | tail -1)"
mkdir -p "$out/include"
for d in GLES2 GLES3 EGL KHR; do rm -rf "$out/include/$d"; cp -R "$ndk/$d" "$out/include/"; done
clang++ -std=c++17 -O2 -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-function -DEGL_NO_PLATFORM_SPECIFIC_TYPES \
    -DXR_USE_GRAPHICS_API_OPENGL_ES -DXR_USE_TIMESPEC -include "$shim/oes_as_2d.h" \
    -I"$shim" -I"$out/include" -I"$(dirname "$openxr")" -I"$cpp" \
    "$here/pointerpreview.cpp" "$cpp/quad_renderer.cpp" \
    "$angle/libEGL.dylib" "$angle/libGLESv2.dylib" -Wl,-rpath,"$angle" -o "$out/pointerpreview"
# ANGLE's libraries name themselves "./lib...": look them up in the emulator's folder instead.
for l in libEGL libGLESv2; do install_name_tool -change "./$l.dylib" "@rpath/$l.dylib" "$out/pointerpreview" 2>/dev/null; done
codesign -f -s - "$out/pointerpreview" 2>/dev/null
echo "$out/pointerpreview"
