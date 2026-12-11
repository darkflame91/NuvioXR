#!/usr/bin/env bash
# NuvioXR device helper: connect, serve test media, install the xr debug APK, start playback from the Mac.
# Usage: xr-scripts/device.sh <command> [args]     (see `help`, and notes:TESTING section 3)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

PKG="${XR_PACKAGE:-com.nuvio.xr.debug}"
PORT="${XR_TEST_PORT:-8765}"
TEST_ROOT="${XR_TEST_ROOT:-$HOME/NuvioXR-test-media}"
REPORTS_ROOT="${XR_REPORTS_DIR:-$HOME/NuvioXR-reports}"
LAUNCH_ACTIVITY="com.nuvio.tv.xr.debug.XrTestLaunchActivity"
LIBRARY_ACTIVITY="com.nuvio.tv.xr.debug.XrTestLibraryActivity"
DIAG_ACTIVITY="com.nuvio.tv.xr.XrDiagnosticsActivity" # P0.3; exported only in debug builds (src/xrDebug manifest)
INPUT_PROBE_ACTIVITY="com.nuvio.tv.xr.probe.input.XrInputProbeActivity"    # P0.6f; exported only in debug builds
DECODE_PROBE_ACTIVITY="com.nuvio.tv.xr.probe.decode.XrDecodeProbeActivity" # P0.6g; exported only in debug builds

ADB="${ADB:-}"
if [[ -z "$ADB" ]]; then
  if command -v adb >/dev/null 2>&1; then
    ADB="$(command -v adb)"
  elif [[ -x "$HOME/Library/Android/sdk/platform-tools/adb" ]]; then
    ADB="$HOME/Library/Android/sdk/platform-tools/adb"
  elif [[ -n "${ANDROID_HOME:-}" && -x "$ANDROID_HOME/platform-tools/adb" ]]; then
    ADB="$ANDROID_HOME/platform-tools/adb"
  fi
fi

die() { echo "device.sh: $*" >&2; exit 1; }
info() { echo "device.sh: $*" >&2; }

need_adb() { [[ -n "$ADB" ]] || die "adb not found (put it on PATH or set ADB=/path/to/adb)"; }

# --- device selection --------------------------------------------------------------------------------------------
SERIAL=""

# Lists "serial" of every device in state `device`, one per line.
adb_devices() { "$ADB" devices | awk 'NR>1 && $2=="device" {print $1}'; }

# Sets SERIAL. Order: $ANDROID_SERIAL, $XR_DEVICE (serial, or host:port if already connected), the single USB device,
# and only when none of those exists and XR_DEVICE=host:port: `adb connect` it.
select_device() {
  need_adb
  [[ -n "$SERIAL" ]] && return 0
  if [[ -n "${ANDROID_SERIAL:-}" ]]; then SERIAL="$ANDROID_SERIAL"; return 0; fi
  local devices usb=() d
  devices="$(adb_devices)"
  if [[ -n "${XR_DEVICE:-}" ]]; then
    if [[ "$XR_DEVICE" != *:* ]]; then SERIAL="$XR_DEVICE"; return 0; fi
    if grep -qxF "$XR_DEVICE" <<<"$devices"; then SERIAL="$XR_DEVICE"; return 0; fi
  fi
  while IFS= read -r d; do
    [[ -n "$d" && "$d" != *:* ]] && usb+=("$d")
  done <<<"$devices"
  if ((${#usb[@]} == 1)); then SERIAL="${usb[0]}"; return 0; fi
  if ((${#usb[@]} > 1)); then die "several USB devices (${usb[*]}); set ANDROID_SERIAL or XR_DEVICE"; fi
  if [[ "${XR_DEVICE:-}" == *:* ]]; then
    info "no USB device; adb connect $XR_DEVICE"
    "$ADB" connect "$XR_DEVICE" >&2 || true
    if grep -qxF "$XR_DEVICE" <<<"$(adb_devices)"; then SERIAL="$XR_DEVICE"; return 0; fi
    die "cannot reach $XR_DEVICE (wireless adb dropped? re-enable via USB: adb tcpip 5555)"
  fi
  die "no device found. Connect the headset over USB (developer mode on, authorise this Mac) or set XR_DEVICE=<ip>:5555"
}

a() { "$ADB" -s "$SERIAL" "$@"; }

# Single-quotes a value for the device shell (adb shell joins its arguments into one command line).
shq() { local s=${1//\'/\'\\\'\'}; printf "'%s'" "$s"; }

ensure_reverse() {
  if ! a reverse --list 2>/dev/null | grep -q "tcp:$PORT"; then
    a reverse "tcp:$PORT" "tcp:$PORT" >/dev/null
  fi
}

new_report_dir() {
  local dir="${XR_REPORT_DIR:-$REPORTS_ROOT/$(date +%Y%m%d-%H%M%S)}"
  mkdir -p "$dir"
  echo "$dir"
}

server_up() { curl -sf --max-time 2 "http://127.0.0.1:$PORT/manifest.json" -o /dev/null 2>/dev/null; }

# --- commands ------------------------------------------------------------------------------------------------------

cmd_connect() {
  select_device
  local state
  state="$(a get-state 2>/dev/null || true)"
  [[ "$state" == "device" ]] || die "device $SERIAL is not ready (state: ${state:-unknown})"
  a reverse "tcp:$PORT" "tcp:$PORT" >/dev/null
  echo "device: $SERIAL ($(a shell getprop ro.product.model | tr -d '\r'), Android $(a shell getprop ro.build.version.release | tr -d '\r'))"
  echo "adb reverse: tcp:$PORT -> Mac tcp:$PORT (headset reaches the test server at http://127.0.0.1:$PORT/)"
  server_up || info "note: the test media server is not running; start it with: xr-scripts/device.sh serve"
}

cmd_serve() {
  local pidfile="$TEST_ROOT/server.pid" logfile="$TEST_ROOT/server.log"
  if [[ "${1:-}" == "--stop" ]]; then
    local stopped=0
    if [[ -f "$pidfile" ]]; then
      local pid; pid="$(cat "$pidfile")"
      if [[ -n "$pid" ]] && ps -p "$pid" -o command= 2>/dev/null | grep -q serve_test_media; then
        kill "$pid" 2>/dev/null || true
        stopped=1
      fi
      rm -f "$pidfile"
    fi
    if ((stopped)); then echo "stopped test media server"; else echo "no test media server of ours was running"; fi
    return 0
  fi
  if server_up; then
    echo "test media server already running on http://127.0.0.1:$PORT/"
    return 0
  fi
  mkdir -p "$TEST_ROOT"
  nohup python3 "$SCRIPT_DIR/serve_test_media.py" --port "$PORT" >"$logfile" 2>&1 &
  echo $! >"$pidfile"
  disown 2>/dev/null || true
  local i
  for i in 1 2 3 4 5 6 7 8 9 10; do
    server_up && break
    sleep 0.5
  done
  server_up || die "test media server did not come up; see $logfile"
  echo "test media server started (pid $(cat "$pidfile")) on http://127.0.0.1:$PORT/  log: $logfile"
}

find_apk() {
  local dir="$REPO_DIR/app/build/outputs/apk/xr/debug" apk
  [[ -d "$dir" ]] || die "no APK directory $dir; build it first: ./gradlew -PuseLocalFfmpegDecoder=false :app:assembleXrDebug"
  for apk in "$dir"/*arm64-v8a*.apk "$dir"/*universal*.apk "$dir"/*.apk; do
    [[ -f "$apk" ]] && { echo "$apk"; return 0; }
  done
  die "no .apk in $dir; build it first: ./gradlew -PuseLocalFfmpegDecoder=false :app:assembleXrDebug"
}

cmd_install() {
  select_device
  local apk; apk="$(find_apk)"
  info "installing $apk on $SERIAL"
  a install -r "$apk"
}

# Prints "<absolute url>\t<title>" for an item id (exact, else unique substring) from the running server's manifest.
resolve_item() {
  local id="$1" json
  server_up || die "test media server is not running on port $PORT; run: xr-scripts/device.sh serve"
  json="$(curl -sf --max-time 5 "http://127.0.0.1:$PORT/manifest.json")" || die "cannot read manifest.json"
  python3 -I -c '
import json, sys
want, port = sys.argv[1], sys.argv[2]
items = json.load(sys.stdin)["items"]
hit = [i for i in items if i["id"] == want] or [i for i in items if want in i["id"]]
if len(hit) != 1:
    sys.stderr.write(("unknown id %r" if not hit else "ambiguous id %r") % want + "\n")
    for i in (hit or [i for i in items if want.split("_")[0] in i["id"]][:15] or items[:15]):
        sys.stderr.write("  %s\n" % i["id"])
    sys.exit(2)
i = hit[0]
if i.get("missing"):
    sys.stderr.write("item %s is missing on the server (file %s not generated yet)\n" % (i["id"], i["path"]))
    sys.exit(3)
print("http://127.0.0.1:%s%s\t%s" % (port, i["url"], i["title"]))
' "$id" "$PORT" <<<"$json"
}

cmd_play() {
  local id="" mode="" engine="" start_ms="" title_override=""
  while (($#)); do
    case "$1" in
      --mode) mode="${2:?--mode needs 2d|immersive}"; shift 2 ;;
      --engine) engine="${2:?--engine needs exo|mpv|auto}"; shift 2 ;;
      --start-ms) start_ms="${2:?--start-ms needs a number}"; shift 2 ;;
      --title) title_override="${2:?--title needs a value}"; shift 2 ;;
      -*) die "play: unknown option $1" ;;
      *) [[ -z "$id" ]] || die "play: one item id only"; id="$1"; shift ;;
    esac
  done
  [[ -n "$id" ]] || die "usage: device.sh play <id> [--mode 2d|immersive] [--engine exo|mpv|auto] [--start-ms N] [--title T]"
  [[ -z "$mode" || "$mode" == "2d" || "$mode" == "immersive" ]] || die "play: --mode must be 2d or immersive"
  [[ -z "$engine" || "$engine" == "exo" || "$engine" == "mpv" || "$engine" == "auto" ]] || die "play: --engine must be exo, mpv or auto"
  [[ -z "$start_ms" || "$start_ms" =~ ^[0-9]+$ ]] || die "play: --start-ms must be a non-negative integer"

  local resolved url title
  resolved="$(resolve_item "$id")" || exit $?
  url="${resolved%%$'\t'*}"
  title="${resolved#*$'\t'}"
  [[ -n "$title_override" ]] && title="$title_override"

  select_device
  ensure_reverse
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true

  local cmd="am start -n $PKG/$LAUNCH_ACTIVITY --es url $(shq "$url") --es title $(shq "$title")"
  [[ -n "$mode" ]] && cmd+=" --es mode $mode"
  [[ -n "$engine" ]] && cmd+=" --es engine $engine"
  [[ -n "$start_ms" ]] && cmd+=" --el startMs $start_ms"
  info "play $id -> $url"
  a shell "$cmd"
}

cmd_library() {
  select_device
  ensure_reverse
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  a shell am start -n "$PKG/$LIBRARY_ACTIVITY"
}

# Pulls the app's xr-diag/ (logs + reports) and a logcat dump into $1.
pull_diag_into() {
  local dir="$1"
  local remote="/sdcard/Android/data/$PKG/files/xr-diag"
  if a shell "[ -d $remote ]" >/dev/null 2>&1; then
    a pull "$remote" "$dir/" >/dev/null
    echo "pulled xr-diag/ to $dir/xr-diag"
  else
    info "no xr-diag/ on the device yet ($remote)"
  fi
  a logcat -d -v threadtime >"$dir/logcat.txt" 2>/dev/null || true
  echo "logcat dump: $dir/logcat.txt"
}

cmd_diag() {
  select_device
  local session=true timeout=120
  while (($#)); do
    case "$1" in
      --no-session) session=false ;;
      --timeout) timeout="${2:?--timeout needs seconds}"; shift ;;
      *) die "diag: unknown option $1 (use --no-session, --timeout SECONDS)" ;;
    esac
    shift
  done
  if ! a shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -q "$DIAG_ACTIVITY"; then
    die "diag: $DIAG_ACTIVITY not in $PKG (install a current xr debug build: device.sh install)"
  fi
  local run_id="diag-$(date +%Y%m%d-%H%M%S)-$$"
  local latest="/sdcard/Android/data/$PKG/files/xr-diag/capabilities-latest.json"
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  a shell am start -n "$PKG/$DIAG_ACTIVITY" --es runId "$run_id" --ez openxrSession "$session" >/dev/null
  echo "diag: started $DIAG_ACTIVITY (runId $run_id, openxrSession $session); waiting up to ${timeout}s for the report"
  local waited=0
  until a shell "grep -q $(shq "$run_id") $latest" >/dev/null 2>&1; do
    if ((waited >= timeout)); then
      local dir; dir="$(new_report_dir)"
      pull_diag_into "$dir"
      die "diag: no report for $run_id after ${timeout}s (headset asleep/off-head, or a system dialog blocking launches? see TESTING.md section 3). Logs: $dir"
    fi
    sleep 2
    waited=$((waited + 2))
  done
  local dir; dir="$(new_report_dir)"
  pull_diag_into "$dir"
  local report="$dir/xr-diag/capabilities-latest.json"
  if [[ -s "$report" ]]; then
    python3 -I "$SCRIPT_DIR/lib/diag_summary.py" "$report" | tee "$dir/summary.txt" || true
  fi
  echo "diag: report $report"
  echo "$dir"
}

cmd_pull_logs() {
  select_device
  local dir; dir="$(new_report_dir)"
  pull_diag_into "$dir"
  echo "$dir"
}

# Prints a short summary of a probe result file ($1, schema nuvioxr.probe) for probe id $2. f and g: also the tables
# from their detail file ($3, probe-<id>-<runId>.detail.json) when it exists.
probe_summary() {
  python3 -I -c '
import json, os, sys
path, pid, detail = sys.argv[1], sys.argv[2], sys.argv[3]
r = json.load(open(path))
if pid in ("f", "g"):
    print("probe %s: %s - %s" % (pid, r.get("status"), r.get("summary")))
    for n in r.get("needsUser", []):
        print("  needs user: " + n)
    if not (detail and os.path.isfile(detail)):
        print("  (no detail file %s)" % detail)
        sys.exit(0)
    r = json.load(open(detail))
if pid == "g":
    print("probe g: state=%s device=%s %s" % (r.get("state"), r.get("device", {}).get("model"), r.get("device", {}).get("socModel", "")))
    fmt = "%-24s %-28s %8s %8s %6s %-9s %8s %6s %-9s"
    print(fmt % ("item", "codec", "unpaced", "paced", "drop", "verdict", "2x", "drop", "2x verd."))
    for s in r.get("summary", []):
        v = lambda k: "-" if s.get(k) is None else str(s.get(k))
        print(fmt % (s["id"][:24], v("codec")[:28], v("unpacedFps"), v("pacedFps"), v("pacedDropped"), v("verdict"),
                     v("paced2xFps") if "paced2xFps" in s else "", v("paced2xDropped") if "paced2xFps" in s else "",
                     v("doubleRateVerdict") if "doubleRateVerdict" in s else ""))
        for e in s.get("errors", []):
            print("    error: " + e[:160])
elif pid == "f":
    print("probe f: %s events (reason %s)" % (r.get("eventCount"), r.get("saveReason")))
    for step, sigs in r.get("summary", {}).get("byStep", {}).items():
        print("  [%s]" % step)
        for sig, n in list(sigs.items())[:12]:
            print("    %4d  %s" % (n, sig))
else:
    print(json.dumps(r, indent=1)[:3000])
' "$1" "$2" "${3:-}"
}

# Feasibility probes (P0.6). a-e run inside XrDiagnosticsActivity (extra probe=<id>); f (2D input) and g (decoder
# throughput) are their own activities. Each writes the nuvioxr.probe summary xr-diag/probe-<id>-<runId>.json (f on every
# Save, g only at the end; their full results go to probe-<id>-<runId>.detail.json first); this waits for the summary,
# then pulls xr-diag/ + logcat into the reports dir and prints a summary (f/g: from the detail file).
cmd_probe() {
  local id="${1:-}"
  [[ "$id" =~ ^[a-g]$ ]] || die "usage: device.sh probe <a|b|c|d|e|f|g> [--url URL] [--only IDS] [--timeout S] [--keep-cache]"
  shift
  local url="" only="" timeout="" keep_cache=false
  while (($#)); do
    case "$1" in
      --url) url="${2:?--url needs a value}"; shift 2 ;;
      --only) only="${2:?--only needs item ids}"; shift 2 ;;
      --timeout) timeout="${2:?--timeout needs seconds}"; shift 2 ;;
      --keep-cache) keep_cache=true; shift ;;
      *) die "probe: unknown option $1 (use --url URL, --only IDS (g), --timeout SECONDS, --keep-cache (g))" ;;
    esac
  done
  [[ -z "$timeout" || "$timeout" =~ ^[0-9]+$ ]] || die "probe: --timeout must be a number of seconds"
  local activity
  case "$id" in
    f) activity="$INPUT_PROBE_ACTIVITY"; timeout="${timeout:-600}" ;;
    g) activity="$DECODE_PROBE_ACTIVITY"; timeout="${timeout:-900}" ;;
    *) activity="$DIAG_ACTIVITY"; timeout="${timeout:-300}" ;;
  esac
  select_device
  if ! a shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -q "$activity"; then
    die "probe $id: $activity not in $PKG (install a current xr debug build: device.sh install)"
  fi
  local run_id; run_id="$(date +%Y%m%d-%H%M%S)-$$"
  local remote="/sdcard/Android/data/$PKG/files/xr-diag/probe-$id-$run_id.json"
  local cmd="am start -n $PKG/$activity --es probe $id --es runId $run_id"
  [[ -n "$url" ]] && cmd+=" --es url $(shq "$url")"
  [[ -n "$only" ]] && cmd+=" --es only $(shq "$only")"
  [[ "$keep_cache" == true ]] && cmd+=" --ez keepCache true"
  if [[ "$id" == g || -n "$url" ]]; then
    ensure_reverse
    server_up || info "warning: the test media server is not running (xr-scripts/device.sh serve); its items will be skipped"
  fi
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  a shell "$cmd" >/dev/null
  echo "probe $id: started $activity (runId $run_id); waiting up to ${timeout}s for $remote"
  [[ "$id" == f ]] && echo "probe f: in the headset, follow the on-screen steps (Next step), then press Save or Save & exit"
  local waited=0 ready=""
  while :; do
    ready="$(a shell "[ -s $remote ] && echo yes" 2>/dev/null | tr -d '\r' || true)"
    [[ "$ready" == yes ]] && break
    if ((waited >= timeout)); then
      local dir; dir="$(new_report_dir)"
      pull_diag_into "$dir"
      die "probe $id: no finished result after ${timeout}s (headset asleep/off-head or a system dialog blocking launches? see TESTING.md section 3). Logs: $dir"
    fi
    sleep 5
    waited=$((waited + 5))
    ((waited % 60 == 0)) && info "probe $id: still waiting (${waited}s)"
  done
  local dir; dir="$(new_report_dir)"
  pull_diag_into "$dir"
  local report="$dir/xr-diag/probe-$id-$run_id.json"
  if [[ -s "$report" ]]; then
    probe_summary "$report" "$id" "$dir/xr-diag/probe-$id-$run_id.detail.json" | tee "$dir/summary-probe-$id.txt" || true
  fi
  echo "probe $id: report $report"
  echo "$dir"
}

cmd_screenshot() {
  select_device
  local dir; dir="$(new_report_dir)"
  local out="$dir/screenshot-$(date +%H%M%S).png"
  a exec-out screencap -p >"$out"
  [[ -s "$out" ]] || die "empty screenshot (is the headset asleep or off-head?)"
  echo "$out"
}

cmd_logcat() {
  select_device
  local dump=0 clear=0
  while (($#)); do
    case "$1" in
      -d|--dump) dump=1 ;;
      -c|--clear) clear=1 ;;
      *) die "logcat: unknown option $1 (use -d to dump and exit, -c to clear the buffer and exit)" ;;
    esac
    shift
  done
  if ((clear)); then a logcat -c; return 0; fi
  local flags=(-v threadtime)
  ((dump)) && flags+=(-d)
  a logcat "${flags[@]}" | grep --line-buffered -E "NuvioXR|ExoPlayer|MediaCodec|$PKG|AndroidRuntime|FATAL EXCEPTION|PlayerRuntime|PlayerViewModel" || true
}

cmd_help() {
  cat <<EOF
NuvioXR device helper (package $PKG)

  connect                       pick the device (\$ANDROID_SERIAL, \$XR_DEVICE, else the single USB device), adb reverse tcp:$PORT
  serve [--stop]                start (or stop) xr-scripts/serve_test_media.py in the background on port $PORT
  install                       install the xr debug APK (arm64-v8a if built, else universal)
  play <id> [--mode 2d|immersive] [--engine exo|mpv|auto] [--start-ms N] [--title T]
                                start playback of a test-media item (id from manifest.json; unique substring ok)
  library                       open the in-headset XR Test Library screen
  diag [--no-session] [--timeout S]
                                run XrDiagnosticsActivity (debug builds), wait for its capability report, pull xr-diag/ +
                                logcat to $REPORTS_ROOT/<timestamp>/ and print a summary; --no-session skips the OpenXR session probe
  probe <a-g> [--url URL] [--only IDS] [--timeout S] [--keep-cache]
                                run a feasibility probe (P0.6): a-e via XrDiagnosticsActivity (--es probe <id>), f = 2D input probe
                                (needs a person in the headset; waits until Save), g = decoder throughput (unattended, ~6 min;
                                needs serve + connect; --only filters item ids, --url probes one file); waits for
                                xr-diag/probe-<id>-<runId>.json (f/g: details in .detail.json), pulls xr-diag/ + logcat to
                                $REPORTS_ROOT/<timestamp>/, prints a summary
  pull-logs                     pull xr-diag/ (rolling log nuvioxr.log*, capability reports) + a logcat dump to $REPORTS_ROOT/<timestamp>/
  screenshot                    save a screenshot into the reports dir
  logcat [-d] [-c]              filtered logcat tail (NuvioXR, ExoPlayer, the app); -d dumps the buffer and exits; -c clears the buffer and exits

Env: ANDROID_SERIAL, XR_DEVICE (serial or host:port), XR_TEST_PORT ($PORT), XR_TEST_ROOT, XR_REPORTS_DIR, XR_REPORT_DIR, ADB.
EOF
}

main() {
  local cmd="${1:-help}"
  shift || true
  case "$cmd" in
    connect) cmd_connect "$@" ;;
    serve) cmd_serve "$@" ;;
    install) cmd_install "$@" ;;
    play) cmd_play "$@" ;;
    library) cmd_library "$@" ;;
    diag) cmd_diag "$@" ;;
    probe) cmd_probe "$@" ;;
    pull-logs) cmd_pull_logs "$@" ;;
    screenshot) cmd_screenshot "$@" ;;
    logcat) cmd_logcat "$@" ;;
    help|-h|--help) cmd_help ;;
    *) cmd_help >&2; die "unknown command '$cmd'" ;;
  esac
}

main "$@"
