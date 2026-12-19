#!/usr/bin/env bash
# NuvioXR P4.1a2: verifies the MV-HEVC -> single-layer HEVC rewrite (xr-bitstream CLI) against FFmpeg's native
# two-view MV-HEVC decode. For each stream: rewrite, decode the output with FFmpeg, split its frames into even / odd
# (base / second view) and compare per-frame MD5s (-f framemd5) with FFmpeg's view 0 / view 1 decode of the input
# (views selected by stream specifier vidx, i.e. VPS layer order: vidx 0 = base layer).
#
# Usage: xr-scripts/mvhevc-verify.sh [--no-build] [--keep] [--cli-args "<extra args>"] [stream ...]
#   default streams: the three B5 test streams under ${XR_TEST_MEDIA:-~/NuvioXR-test-media/media}
#   --no-build   use the existing CLI build (xr-bitstream/build/install/xr-bitstream)
#   --keep       keep the work directory (printed)
# Needs FFmpeg >= 7.1 (MV-HEVC decoding). Exit status 0 when every stream matches bit-exactly in both views.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
MEDIA="${XR_TEST_MEDIA:-$HOME/NuvioXR-test-media/media}"
BIN="$REPO/xr-bitstream/build/install/xr-bitstream/bin/xr-bitstream"
BUILD=1
KEEP=0
CLI_ARGS=""
STREAMS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --no-build) BUILD=0 ;;
    --keep) KEEP=1 ;;
    --cli-args) shift; CLI_ARGS="$1" ;;
    *) STREAMS+=("$1") ;;
  esac
  shift
done
if [ ${#STREAMS[@]} -eq 0 ]; then
  STREAMS=("$MEDIA/3d/mvhevc_1080p_labelled.mov" "$MEDIA/ext/fate_hevc_multiview.mov" "$MEDIA/ext/fate_hevc_frame-packing-multiview.hevc")
fi

command -v ffmpeg >/dev/null || { echo "ffmpeg not found" >&2; exit 1; }
echo "$(ffmpeg -version | head -1)"
if [ "$BUILD" = 1 ]; then
  (cd "$REPO" && ./gradlew -q :xr-bitstream:installDist -PuseLocalFfmpegDecoder=false)
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/mvhevc-verify.XXXXXX")"
[ "$KEEP" = 1 ] && echo "work dir: $WORK" || trap 'rm -rf "$WORK"' EXIT

hashes() { grep -v '^#' "$1" | awk -F', *' '{print $NF}'; }

FAIL=0
for IN in "${STREAMS[@]}"; do
  NAME="$(basename "$IN")"
  D="$WORK/$NAME"
  mkdir -p "$D"
  if [ ! -f "$IN" ]; then echo "== $NAME: MISSING ($IN)"; FAIL=1; continue; fi
  echo "== $NAME"
  set +e
  # shellcheck disable=SC2086
  "$BIN" mvhevc $CLI_ARGS "$IN" "$D/out.hevc" > "$D/cli.txt" 2>&1
  RC=$?
  set -e
  sed 's/^/   cli: /' "$D/cli.txt"
  if [ "$RC" != 0 ]; then echo "   RESULT: rewrite exit $RC (unsupported/malformed: see cli output)"; FAIL=1; continue; fi
  ffmpeg -nostdin -hide_banner -v error -i "$IN" \
    -map 0:v:vidx:0 -fps_mode passthrough -f framemd5 "$D/v0.md5" \
    -map 0:v:vidx:1 -fps_mode passthrough -f framemd5 "$D/v1.md5" 2> "$D/native.err" || true
  ffmpeg -nostdin -hide_banner -v warning -i "$D/out.hevc" -fps_mode passthrough -f framemd5 "$D/out.md5" 2> "$D/out.err" || true
  hashes "$D/v0.md5" > "$D/v0.h"; hashes "$D/v1.md5" > "$D/v1.h"; hashes "$D/out.md5" > "$D/out.h"
  awk 'NR % 2 == 1' "$D/out.h" > "$D/even.h"; awk 'NR % 2 == 0' "$D/out.h" > "$D/odd.h"
  N0=$(wc -l < "$D/v0.h" | tr -d ' '); N1=$(wc -l < "$D/v1.h" | tr -d ' '); NO=$(wc -l < "$D/out.h" | tr -d ' ')
  M0=$(paste -d' ' "$D/v0.h" "$D/even.h" | awk '$1 == $2' | wc -l | tr -d ' ')
  M1=$(paste -d' ' "$D/v1.h" "$D/odd.h" | awk '$1 == $2' | wc -l | tr -d ' ')
  FIRST1=$(paste -d' ' "$D/v1.h" "$D/odd.h" | awk '$1 != $2 && !f { print NR - 1; f = 1 }')
  echo "   native frames: view0 $N0, view1 $N1; rewritten frames: $NO"
  echo "   base view (even): $M0/$N0 match; second view (odd): $M1/$N1 match${FIRST1:+; first second-view mismatch at frame $FIRST1}"
  echo "   ffmpeg messages: native $(wc -l < "$D/native.err" | tr -d ' '), rewritten $(wc -l < "$D/out.err" | tr -d ' ')"
  head -3 "$D/out.err" | sed 's/^/   rewritten decode: /'
  if [ "$N0" -gt 0 ] && [ "$N0" = "$M0" ] && [ "$N1" = "$M1" ] && [ "$NO" = $((N0 + N1)) ]; then
    echo "   RESULT: BIT-EXACT"
  else
    echo "   RESULT: MISMATCH"; FAIL=1
  fi
done
exit $FAIL
