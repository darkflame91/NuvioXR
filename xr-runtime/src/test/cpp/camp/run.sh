#!/bin/bash
# Host test of the camp scene's pure C++ (no GL, no headset): any C++17 compiler. CXX overrides the compiler.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
env="$here/../../../main/cpp/env"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
"${CXX:-c++}" -std=c++17 -O2 -Wall -Wextra -I"$env" "$here/camp_test.cpp" "$env/camp_director.cpp" "$env/camp_model.cpp" -o "$out/camp_test"
"$out/camp_test"
