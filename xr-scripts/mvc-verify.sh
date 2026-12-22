#!/usr/bin/env bash
# NuvioXR P4.1b: verifies the H.264 MVC -> double-rate AVC rewrite (xr-bitstream CLI `mvc`) against the JM reference
# decoder's two-view MVC decode. For each stream: decode the input with JM (DecodeAllLayers=1: base view and the
# non-base view as separate YUV files), rewrite it, decode the output with FFmpeg (rawvideo, output order), split its
# frames into even / odd (base / second view) and compare per-frame MD5s with JM's two views.
#
# Usage: xr-scripts/mvc-verify.sh [--no-build] [--keep] [--jm-output] [--starts <n>] [stream ...]
#   stream       an MVC Annex B file (both views), base.h264+dependent.h264 (two Annex B streams), or an .m2ts / .mts /
#                .ssif / .ts file (the CLI pairs the base PID, stream_type 0x1B, and the MVC PID, 0x20, by DTS)
#   default      every *.264 under ${MVC_CONFORMANCE:-~/NuvioXR-test-media/media/ext/mvc}
#   --no-build   use the existing CLI build (xr-bitstream/build/install/xr-bitstream)
#   --keep       keep the work directory (printed)
#   --jm-output  also decode the rewritten stream with JM (to tell FFmpeg output-order issues from decode mismatches)
#   --starts <n> also start the rewrite at every later access unit it can start at (IDR or open-GOP anchor, as after a
#                seek; at most n starts per stream, spread evenly) and compare with the end of the full rewrite's output
# Needs: FFmpeg, and the JM decoder (ldecod with MVC_EXTENSION_ENABLE, JM 18.6+) in $LDECOD. JM is not in the repo; build
# it in a scratch folder: git clone --depth 1 https://vcgit.hhi.fraunhofer.de/jvet/JM.git && cmake -S JM -B build
#   -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS="-w -fcommon -std=gnu89" && cmake --build build --target ldecod
# JM decodes only two-view streams (it falls back to the base view for more views; the rewrite reports those as
# unsupported anyway). Exit status 0 when every stream the rewrite supports matches bit-exactly in both views; streams
# the rewrite reports as UNSUPPORTED are listed and do not fail the run.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
CONF="${MVC_CONFORMANCE:-$HOME/NuvioXR-test-media/media/ext/mvc}"
BIN="$REPO/xr-bitstream/build/install/xr-bitstream/bin/xr-bitstream"
LDECOD="${LDECOD:-}"
BUILD=1
KEEP=0
JMOUT=0
STARTS=0
STREAMS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --no-build) BUILD=0 ;;
    --keep) KEEP=1 ;;
    --jm-output) JMOUT=1 ;;
    --starts) STARTS="$2"; shift ;;
    *) STREAMS+=("$1") ;;
  esac
  shift
done
if [ ${#STREAMS[@]} -eq 0 ]; then
  for f in "$CONF"/*.264; do STREAMS+=("$f"); done
fi
[ -x "$LDECOD" ] || { echo "set LDECOD to the JM ldecod binary (see the header of this script)" >&2; exit 1; }
if [ $BUILD = 1 ]; then
  (cd "$REPO" && ./gradlew -q :xr-bitstream:installDist -PuseLocalFfmpegDecoder=false)
fi
WORK="$(mktemp -d "${TMPDIR:-/tmp}/mvc-verify.XXXXXX")"
[ $KEEP = 1 ] && echo "work dir: $WORK" || trap 'rm -rf "$WORK"' EXIT
SPLIT="$WORK/framemd5.py"
cat >"$SPLIT" <<'EOF'
import hashlib, sys
# framemd5.py <yuv> <frame bytes> <step> <start>: MD5 of every step-th frame from start, one per line.
path, size, step, start = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
with open(path, "rb") as f:
    data = f.read()
n = len(data) // size
for i in range(start, n, step):
    print(hashlib.md5(data[i * size:(i + 1) * size]).hexdigest())
EOF

jm() { # in out-prefix : JM two-view decode, YUV 4:2:0 files out-prefix_ViewId<id>.yuv
  (cd "$WORK" && "$LDECOD" -p InputFile="$1" -p OutputFile="$2.yuv" -p DecodeAllLayers=1 -p WriteUV=1 -p FileFormat=0 \
    -p RefOffset=0 -p POCScale=2 >"$2.jm.log" 2>&1) || true
}

# Compares starts at later access units with the tail of the full rewrite ($d/out0.md5, $d/out1.md5).
starts() { # d base fs dep...
  local d="$1" base="$2" fs="$3"; shift 3
  local n=0 runs=0 ok=0 open=0 lead=0 total step rc st sk
  total=$(grep -o ' accessUnits=[0-9]*' "$d/rewrite.log" | cut -d= -f2)
  step=$(( total / STARTS )); [ $step -ge 1 ] || step=1
  n=1
  while [ $n -lt "$total" ]; do
    set +e; "$BIN" mvc "$@" --start-au $n "$base" "$d/st.264" >"$d/st.log" 2>&1; set -e
    st="$(grep '^stats' "$d/st.log" || true)"
    sk=$(echo "$st" | grep -o 'skippedBeforeStart=[0-9]*' | cut -d= -f2)
    [ -s "$d/st.264" ] || break
    ffmpeg -v error -y -strict 1 -i "$d/st.264" -fps_mode passthrough -f rawvideo -pix_fmt yuv420p "$d/st.yuv" 2>"$d/st.ff.log"
    python3 -I "$SPLIT" "$d/st.yuv" $fs 2 0 >"$d/st0.md5"; python3 -I "$SPLIT" "$d/st.yuv" $fs 2 1 >"$d/st1.md5"
    local c l want
    c=$(wc -l <"$d/st0.md5" | tr -d ' ')
    l=$(echo "$st" | grep -o 'droppedLeading=[0-9]*' | cut -d= -f2)
    want=$(( $(wc -l <"$d/out0.md5") - n - sk - l ))
    runs=$((runs + 1)); lead=$((lead + l))
    if echo "$st" | grep -q 'nonIdrStarts=1'; then open=$((open + 1)); fi
    if [ "$c" = "$want" ] && [ "$c" -gt 0 ] && tail -n "$c" "$d/out0.md5" | cmp -s - "$d/st0.md5" && tail -n "$c" "$d/out1.md5" | cmp -s - "$d/st1.md5" &&
      echo "$st" | grep -q 'missingReferenceSlices=0'; then ok=$((ok + 1))
    else echo "  start at access unit $((n + sk)): MISMATCH ($c frames, expected $want; $st)"; FAIL=1; fi
    if [ $step -gt $((sk + 1)) ]; then n=$((n + step)); else n=$((n + sk + 1)); fi
  done
  echo "  starts: $ok/$runs bit-exact ($open at a non-IDR anchor, $lead leading pictures dropped)"
}

FAIL=0
for s in "${STREAMS[@]}"; do
  name="$(basename "${s%%+*}")"; name="${name%.*}"
  d="$WORK/$name"; mkdir -p "$d"
  dep=()
  case "$s" in
    *+*) base="${s%%+*}"; dep=(--dep "${s#*+}") ;;
    *) base="$s" ;;
  esac
  set +e
  # --input-out: the input as one MVC Annex B stream (both views), which is what JM decodes as the reference.
  "$BIN" mvc ${dep[@]+"${dep[@]}"} --input-out "$d/in.264" "$base" "$d/out.264" >"$d/rewrite.log" 2>&1
  rc=$?
  set -e
  if [ $rc = 2 ]; then echo "$name: UNSUPPORTED ($(grep '^UNSUPPORTED' "$d/rewrite.log" | cut -c14-))"; continue; fi
  if [ $rc != 0 ]; then echo "$name: REWRITE FAILED (exit $rc): $(tail -1 "$d/rewrite.log")"; FAIL=1; continue; fi
  risk="$(grep '^stats' "$d/rewrite.log" | grep -o 'colZeroRiskSlices=[0-9]* temporalDirectRiskSlices=[0-9]* implicitWeightRiskSlices=[0-9]*')"
  jm "$d/in.264" "$d/ref"
  v0="$d/ref_ViewId0000.yuv"
  v1="$(ls "$d"/ref_ViewId*.yuv 2>/dev/null | grep -v ViewId0000 | while read -r f; do [ -s "$f" ] && echo "$f"; done | head -1)"
  if [ ! -s "$v0" ] || [ -z "$v1" ]; then echo "$name: JM did not produce two views (see $d/ref.jm.log)"; FAIL=1; continue; fi
  wh="$(ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=p=0 "$d/out.264")"
  w="${wh%,*}"; h="${wh#*,}"; fs=$(( w * h * 3 / 2 ))
  ffmpeg -v error -y -strict 1 -i "$d/out.264" -fps_mode passthrough -f rawvideo -pix_fmt yuv420p "$d/out.yuv"
  python3 -I "$SPLIT" "$v0" $fs 1 0 >"$d/ref0.md5"; python3 -I "$SPLIT" "$v1" $fs 1 0 >"$d/ref1.md5"
  python3 -I "$SPLIT" "$d/out.yuv" $fs 2 0 >"$d/out0.md5"; python3 -I "$SPLIT" "$d/out.yuv" $fs 2 1 >"$d/out1.md5"
  n0=$(wc -l <"$d/ref0.md5" | tr -d ' '); n1=$(wc -l <"$d/ref1.md5" | tr -d ' ')
  m0=$(paste "$d/ref0.md5" "$d/out0.md5" | awk '$1==$2' | wc -l | tr -d ' ')
  m1=$(paste "$d/ref1.md5" "$d/out1.md5" | awk '$1==$2' | wc -l | tr -d ' ')
  o0=$(wc -l <"$d/out0.md5" | tr -d ' '); o1=$(wc -l <"$d/out1.md5" | tr -d ' ')
  status=OK
  if [ "$m0" != "$n0" ] || [ "$m1" != "$n1" ] || [ "$o0" != "$n0" ] || [ "$o1" != "$n1" ]; then status=MISMATCH; FAIL=1; fi
  extra=""
  if [ $JMOUT = 1 ]; then
    jm "$d/out.264" "$d/jmout"
    jy="$d/jmout.yuv"; [ -s "$jy" ] || jy="$d/jmout_ViewId0000.yuv"
    python3 -I "$SPLIT" "$jy" $fs 2 0 >"$d/jm0.md5"; python3 -I "$SPLIT" "$jy" $fs 2 1 >"$d/jm1.md5"
    j0=$(paste "$d/ref0.md5" "$d/jm0.md5" | awk '$1==$2' | wc -l | tr -d ' '); j1=$(paste "$d/ref1.md5" "$d/jm1.md5" | awk '$1==$2' | wc -l | tr -d ' ')
    extra="; JM on output: view0 $j0/$n0, view1 $j1/$n1"
  fi
  echo "$name: $status view0 $m0/$n0 (out $o0), view1 $m1/$n1 (out $o1)$extra; $risk"
  if [ "$STARTS" -gt 0 ]; then starts "$d" "$base" "$fs" ${dep[@]+"${dep[@]}"}; fi
done
exit $FAIL
