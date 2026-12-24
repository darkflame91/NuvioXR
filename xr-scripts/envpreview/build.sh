#!/bin/bash
# Builds envpreview (Mac): the app's scene code (xr-runtime/src/main/cpp/env/*.cpp) with desktop OpenGL 4.1.
# Usage: xr-scripts/envpreview/build.sh [output folder]; default output: build/envpreview/envpreview in the checkout
# (ignored by git). Then run it with --help.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
out="${1:-$root/build/envpreview}"
mkdir -p "$out"
clang++ -std=c++17 -O1 -g -Wall -Wextra -Wno-missing-field-initializers -DNUVIO_ENV_PREVIEW -DGL_SILENCE_DEPRECATION \
    -DNUVIO_ENV_ASSETS="\"$root/app/src/xr/assets/env\"" \
    -DNUVIO_ENV_DEBUG_ASSETS="\"$root/app/src/xrDebug/assets/env\"" \
    -I"$root/xr-runtime/src/main/cpp/env" -I"$here" \
    "$here/envpreview.cpp" "$root"/xr-runtime/src/main/cpp/env/*.cpp \
    -framework OpenGL -framework CoreGraphics -framework ImageIO -framework CoreFoundation \
    -o "$out/envpreview"
echo "$out/envpreview"
