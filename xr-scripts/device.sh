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

# --- unattended runs: device lock, proximity override, background logcat, Guardian dialog --------------------------
# Long runs (probe, diag) take a device lock so two runners (a person and an agent, or two agents) never drive the
# headset at once. XR_DEVICE_LOCK overrides the path ("none" disables the lock); a lock older than 30 min is stale.
LOCK_PATH="${XR_DEVICE_LOCK:-${TMPDIR:-/tmp}}"
[[ -n "${XR_DEVICE_LOCK:-}" ]] || LOCK_PATH="${LOCK_PATH%/}/nuvioxr-device.lock"
LOCK_STALE_MIN=30
LOCK_HELD=false
PROX_CLOSED=false
LOGCAT_PID=""
GUARDIAN_SEEN=0
GUARDIAN_NOTED=0  # highest Guardian count already reported as "has focus; not sending BACK" (log once per new dialog)
XR_PLAYER_ACTIVITY="com.nuvio.tv.xr.XrPlayerActivity"
GUARDIAN_PATTERN="GuardianDialogActivity (has extras)"

on_exit() {
  if [[ -n "$LOGCAT_PID" ]]; then kill "$LOGCAT_PID" 2>/dev/null || true; fi
  # only undo an override this invocation set itself (and not with XR_KEEP_PROX=1)
  if [[ "$PROX_CLOSED" == true && "${XR_KEEP_PROX:-0}" != 1 ]]; then
    a shell am broadcast -a com.oculus.vrpowermanager.automation_disable >/dev/null 2>&1 || true
  fi
  release_lock
}
trap on_exit EXIT

lock_owner() { cat "$LOCK_PATH/owner" 2>/dev/null || echo unknown; }

# Takes the device lock (waits up to $XR_LOCK_WAIT s, default 900; breaks a lock older than 30 min).
acquire_lock() {
  [[ "$LOCK_PATH" == none || "$LOCK_HELD" == true ]] && return 0
  local waited=0 max="${XR_LOCK_WAIT:-900}"
  mkdir -p "$(dirname "$LOCK_PATH")"
  while ! mkdir "$LOCK_PATH" 2>/dev/null; do
    if [[ -n "$(find "$LOCK_PATH" -maxdepth 0 -mmin +"$LOCK_STALE_MIN" 2>/dev/null)" ]]; then
      info "breaking stale device lock $LOCK_PATH (older than $LOCK_STALE_MIN min; owner: $(lock_owner))"
      # atomic break: only the waiter whose mv succeeds removes the stale dir (a concurrent waiter that lost the race, or the
      # new owner's fresh lock, is never touched); then everybody retries the mkdir
      if mv "$LOCK_PATH" "$LOCK_PATH.stale.$$" 2>/dev/null; then
        rm -rf "$LOCK_PATH.stale.$$"
      fi
      continue
    fi
    ((waited < max)) || die "device lock $LOCK_PATH still held after ${max}s (owner: $(lock_owner)); XR_DEVICE_LOCK=none skips the lock"
    if ((waited % 60 == 0)); then info "device busy (lock $LOCK_PATH, owner: $(lock_owner)); waiting"; fi
    sleep 10
    waited=$((waited + 10))
  done
  LOCK_HELD=true
  echo "pid $$ since $(date '+%Y-%m-%d %H:%M:%S'): device.sh ${DEVICE_SH_ARGS:-}" >"$LOCK_PATH/owner"
}

# Refreshes the lock mtime so a probe running longer than LOCK_STALE_MIN (e.g. the 30 min soak) is not seen as stale.
lock_touch() { [[ "$LOCK_HELD" == true ]] && touch "$LOCK_PATH" 2>/dev/null; return 0; }

release_lock() {
  [[ "$LOCK_HELD" == true ]] || return 0
  rm -f "$LOCK_PATH/owner"
  rmdir "$LOCK_PATH" 2>/dev/null || true
  LOCK_HELD=false
}

# Keeps the display/tracking running off-head (Quest): undone by automation_disable in the EXIT trap, but only when
# this invocation set the override (the virtual proximity state was DISABLED beforehand). An override that was already
# active (set by a caller or an earlier step) is left alone; XR_KEEP_PROX=1 also leaves our own override in place.
prox_close() {
  local before
  before="$(a shell dumpsys vrpowermanager 2>/dev/null | grep -m1 'Virtual proximity state' || true)"
  if [[ -n "$before" && "$before" != *DISABLED* ]]; then
    info "proximity override already active ($before); leaving it for the caller"
    return 0
  fi
  a shell am broadcast -a com.oculus.vrpowermanager.prox_close >/dev/null 2>&1 || info "prox_close broadcast failed"
  PROX_CLOSED=true
}

# Clears logcat and captures it into $1 in the background until exit (or stop_logcat).
start_logcat() {
  a logcat -c >/dev/null 2>&1 || true
  "$ADB" -s "$SERIAL" logcat -v threadtime >"$1" 2>/dev/null &
  LOGCAT_PID=$!
  GUARDIAN_SEEN=0
  GUARDIAN_NOTED=0
}

stop_logcat() {
  if [[ -n "$LOGCAT_PID" ]]; then kill "$LOGCAT_PID" 2>/dev/null || true; wait "$LOGCAT_PID" 2>/dev/null || true; fi
  LOGCAT_PID=""
}

# Focus state of the headset: prints "app" (our package is top-resumed or has window focus), "guardian" (vrshell
# FocusPlaceholderActivity is in front, or logcat shows our panel "backgrounded due to: guardian") or "other".
app_focus_state() {
  local act win
  act="$(a shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -E 'ResumedActivity' | head -12 || true)"
  win="$(a shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E 'mCurrentFocus' | head -2 || true)"
  # several vrshell panels report a topResumedActivity line each: ours anywhere in the list counts as in front
  if grep -qF "$PKG/" <<<"$act"$'\n'"$win"; then
    echo app
  elif grep -q "FocusPlaceholderActivity" <<<"$act"$'\n'"$win" ||
    a logcat -d -t 1500 2>/dev/null | tr -d '\r' | grep -F "Panel (panelId:" | grep -F "($PKG/" | tail -1 | grep -qF "backgrounded due to: guardian"; then
    echo guardian
  else
    echo other
  fi
}

# $XR_FOCUS_WAIT validated: a positive integer, else 120 (warns on stderr).
focus_wait_s() {
  local max="${XR_FOCUS_WAIT:-120}"
  if ! [[ "$max" =~ ^[1-9][0-9]*$ ]]; then
    info "warning: XR_FOCUS_WAIT='$max' is not a positive integer; using 120" >&2
    max=120
  fi
  echo "$max"
}

# After a launch: waits up to ~5 s for our activity to be top-resumed. If vrshell's Guardian overlay ("Finding position")
# holds focus instead, says so and polls until our activity is resumed (max $XR_FOCUS_WAIT s, default 120).
# $1 (optional): a device path whose existence (non-empty) means the app already produced its result: stop waiting.
# Returns 0 when our activity is in front; 1 (after a warning) when it is not in front for another reason, e.g. the
# headset is asleep/off-head (callers that have their own timeout carry on); 2 when the Guardian overlay was still
# up after $XR_FOCUS_WAIT s (callers clean up and die).
wait_app_focus() {
  local st="" i waited=0 result="${1:-}" max
  max="$(focus_wait_s)"
  for ((i = 0; i < 5; i++)); do
    st="$(app_focus_state)"
    [[ "$st" == app ]] && { info "focus check: $PKG is top-resumed"; return 0; }
    [[ "$st" == guardian ]] && break
    sleep 1
  done
  if [[ "$st" == guardian ]]; then
    info "Guardian overlay has focus - clear it in the headset; waiting (up to ${max}s)..."
    while [[ "$st" != app ]]; do
      if ((waited >= max)); then
        info "focus check: $PKG still not in front after ${max}s (Guardian overlay not cleared? XR_FOCUS_WAIT=S changes the wait)"
        return 2
      fi
      sleep 3
      waited=$((waited + 3))
      st="$(app_focus_state)"
      if [[ "$st" == other ]]; then
        # our activity gone / result already written: stop waiting; otherwise a transient state while the overlay closes
        if [[ -n "$result" && "$(a shell "[ -s $result ] && echo yes" 2>/dev/null | tr -d '\r' || true)" == yes ]] ||
          [[ -z "$(a shell pidof "$PKG" 2>/dev/null | tr -d '\r' || true)" ]]; then
          info "focus check: $PKG finished or exited while waiting; not waiting further"
          return 1
        fi
        st=guardian
      fi
      if ((waited % 30 == 0)) && [[ "$st" != app ]]; then info "focus check: still waiting for the Guardian overlay (${waited}s)"; fi
    done
    info "focus check: Guardian overlay cleared after ${waited}s; $PKG is top-resumed"
    return 0
  fi
  info "focus check: warning: $PKG is not top-resumed after 5 s and no Guardian overlay was seen (headset asleep/off-head, or another panel in front?)"
  return 1
}

# The Guardian "tracking lost" dialog (headset on a desk) holds immersive apps; BACK dismisses it. $1: logcat file.
# Not sent while our activity has window focus (mCurrentFocus); then the next poll re-checks.
dismiss_guardian() {
  local n focus
  n="$(grep -c "$GUARDIAN_PATTERN" "$1" 2>/dev/null || true)"
  n="${n:-0}"
  if ((n > GUARDIAN_SEEN)); then
    # capture first: `head | grep -q` can SIGPIPE the upstream commands under pipefail
    focus="$(a shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E 'mCurrentFocus' | head -2 || true)"
    if grep -qF "$PKG/" <<<"$focus"; then
      if ((n > GUARDIAN_NOTED)); then
        GUARDIAN_NOTED=$n
        info "Guardian dialog logged but $PKG has window focus; not sending BACK"
      fi
      return 0
    fi
    GUARDIAN_SEEN=$n
    info "Guardian dialog appeared -> KEYCODE_BACK"
    a shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
  fi
}

# Force-stops the app and waits $XR_SETTLE_S s (default 8). After an install ($1 = installed) vrshell relaunches the last panel
# task ~5 s later, so: settle, force-stop (kills the relaunch), then a short 2 s settle. Without an install: force-stop, settle.
force_stop_settle() {
  if [[ "${1:-}" == installed ]]; then
    sleep "${XR_SETTLE_S:-8}"
    a shell am force-stop "$PKG" >/dev/null 2>&1 || true
    sleep 2
  else
    a shell am force-stop "$PKG" >/dev/null 2>&1 || true
    sleep "${XR_SETTLE_S:-8}"
  fi
}

# Screenshot into $1 (screencap; on Quest also asks the system camera service, pulled later by pull_quest_screenshot).
take_screenshot() {
  local out="$1/screencap-$2.png"
  a exec-out screencap -p >"$out" 2>/dev/null || true
  [[ -s "$out" ]] || rm -f "$out"
  a shell am startservice -n com.oculus.metacam/.capture.CaptureService -a TAKE_SCREENSHOT >/dev/null 2>&1 || true
  info "screenshot requested at $2"
}

pull_quest_screenshot() {
  local f
  f="$(a shell 'ls -t /sdcard/Oculus/Screenshots/ 2>/dev/null | head -1' 2>/dev/null | tr -d '\r' || true)"
  if [[ -n "$f" ]] && a pull "/sdcard/Oculus/Screenshots/$f" "$1/" >/dev/null 2>&1; then info "pulled Quest screenshot $f"; fi
}

# Installs the local xr debug APK if the installed one differs (sha256 of the installed base APK). Sets APK_INSTALLED=true
# when it actually installed.
APK_INSTALLED=false
install_if_changed() {
  local apk local_sha remote_path remote_sha=""
  apk="$(find_apk)"
  local_sha="$(shasum -a 256 "$apk" | awk '{print $1}')"
  remote_path="$(a shell pm path "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1 || true)"
  if [[ -n "$remote_path" ]]; then
    remote_sha="$(a shell sha256sum "$remote_path" 2>/dev/null | tr -d '\r' | awk '{print $1}' || true)"
  fi
  if [[ "$local_sha" == "$remote_sha" ]]; then
    info "installed APK is current ($apk)"
    return 0
  fi
  info "installed APK differs from $apk; installing"
  a install -r "$apk" >&2
  APK_INSTALLED=true
}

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
  if [[ "${1:-}" == "--if-changed" ]]; then install_if_changed; return 0; fi
  [[ -z "${1:-}" ]] || die "install: unknown option $1 (use --if-changed)"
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
      --mode) (($# >= 2)) || die "--mode needs 2d|immersive"; mode="$2"; shift 2 ;;
      --engine) (($# >= 2)) || die "--engine needs exo|mpv|auto"; engine="$2"; shift 2 ;;
      --start-ms) (($# >= 2)) || die "--start-ms needs a number"; start_ms="$2"; shift 2 ;;
      --title) (($# >= 2)) || die "--title needs a value"; title_override="$2"; shift 2 ;;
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
  local rc=0; wait_app_focus || rc=$?
  ((rc != 2)) || die "focus check: $PKG still not in front after $(focus_wait_s)s (Guardian overlay not cleared, XR_FOCUS_WAIT=S changes the wait)"
}

cmd_library() {
  select_device
  ensure_reverse
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  a shell am start -n "$PKG/$LIBRARY_ACTIVITY"
  local rc=0; wait_app_focus || rc=$?
  ((rc != 2)) || die "focus check: $PKG still not in front after $(focus_wait_s)s (Guardian overlay not cleared, XR_FOCUS_WAIT=S changes the wait)"
}

# Pulls the app's xr-diag/ (logs + reports) and a logcat dump into $1 (no dump when $2 is "no-logcat": the caller
# captured logcat in the background).
pull_diag_into() {
  local dir="$1"
  local remote="/sdcard/Android/data/$PKG/files/xr-diag"
  if a shell "[ -d $remote ]" >/dev/null 2>&1; then
    a pull "$remote" "$dir/" >/dev/null
    echo "pulled xr-diag/ to $dir/xr-diag"
  else
    info "no xr-diag/ on the device yet ($remote)"
  fi
  if [[ "${2:-}" != no-logcat ]]; then
    a logcat -d -v threadtime >"$dir/logcat.txt" 2>/dev/null || true
  fi
  echo "logcat: $dir/logcat.txt"
}

cmd_diag() {
  select_device
  local session=true timeout=120 prox=true
  while (($#)); do
    case "$1" in
      --no-session) session=false ;;
      --no-prox) prox=false ;;
      --timeout) (($# >= 2)) || die "--timeout needs seconds"; timeout="$2"; shift ;;
      *) die "diag: unknown option $1 (use --no-session, --no-prox, --timeout SECONDS)" ;;
    esac
    shift
  done
  if ! a shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -q "$DIAG_ACTIVITY"; then
    die "diag: $DIAG_ACTIVITY not in $PKG (install a current xr debug build: device.sh install)"
  fi
  local run_id="diag-$(date +%Y%m%d-%H%M%S)-$$"
  local latest="/sdcard/Android/data/$PKG/files/xr-diag/capabilities-latest.json"
  acquire_lock
  local dir; dir="$(new_report_dir)"
  [[ "$prox" == true ]] && prox_close
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  start_logcat "$dir/logcat.txt"
  a shell am start -n "$PKG/$DIAG_ACTIVITY" --es runId "$run_id" --ez openxrSession "$session" >/dev/null
  echo "diag: started $DIAG_ACTIVITY (runId $run_id, openxrSession $session); waiting up to ${timeout}s for the report"
  local waited=0
  until a shell "grep -q $(shq "$run_id") $latest" >/dev/null 2>&1; do
    if ((waited >= timeout)); then
      stop_logcat
      pull_diag_into "$dir" no-logcat
      die "diag: no report for $run_id after ${timeout}s (headset asleep/off-head, or a system dialog blocking launches? see TESTING.md section 3). Logs: $dir"
    fi
    sleep 2
    waited=$((waited + 2))
    dismiss_guardian "$dir/logcat.txt"
  done
  sleep 1
  stop_logcat
  pull_diag_into "$dir" no-logcat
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

# Feasibility probes (P0.6), unattended runner. a-e start XrPlayerActivity directly (extra probe=<id>); f (2D input) and
# g (decoder throughput) are their own activities. Each writes the nuvioxr.probe summary xr-diag/probe-<id>-<runId>.json
# (f on every Save, g only at the end; their full results go to probe-<id>-<runId>.detail.json first).
# Steps: device lock; optional reinstall; force-stop + settle; prox_close (not for f or with --no-prox); clear logcat
# and capture it in the background; launch; wait for the summary (pressing BACK on the Guardian dialog, optional
# screenshot); pull xr-diag/ into the reports dir; force-stop; print a summary (f/g: from the detail file).
cmd_probe() {
  local id="${1:-}"
  local usage="usage: device.sh probe <a-g|s> [--url URL] [--duration S] [--only IDS] [--timeout S] [--keep-cache] [--no-prox] [--screenshot-at S] [--reinstall] [-- AM_ARGS...]"
  [[ "$id" =~ ^[a-gs]$ ]] || die "$usage"
  shift
  local url="" only="" timeout="" keep_cache=false duration="" prox=true shot_at="" reinstall=false
  local extra=()
  while (($#)); do
    case "$1" in
      --url) (($# >= 2)) || die "--url needs a value"; url="$2"; shift 2 ;;
      --only) (($# >= 2)) || die "--only needs item ids"; only="$2"; shift 2 ;;
      --timeout) (($# >= 2)) || die "--timeout needs seconds"; timeout="$2"; shift 2 ;;
      --duration) (($# >= 2)) || die "--duration needs seconds"; duration="$2"; shift 2 ;;
      --screenshot-at) (($# >= 2)) || die "--screenshot-at needs seconds"; shot_at="$2"; shift 2 ;;
      --keep-cache) keep_cache=true; shift ;;
      --no-prox) prox=false; shift ;;
      --reinstall) reinstall=true; shift ;;
      --) shift; extra=("$@"); break ;;
      *) die "probe: unknown option $1 ($usage)" ;;
    esac
  done
  local n
  for n in "$timeout" "$duration" "$shot_at"; do
    [[ -z "$n" || "$n" =~ ^[0-9]+$ ]] || die "probe: --timeout, --duration and --screenshot-at take whole seconds"
  done
  local activity default_timeout
  case "$id" in
    f) activity="$INPUT_PROBE_ACTIVITY"; default_timeout=600; prox=false ;;  # a person wears the headset
    g) activity="$DECODE_PROBE_ACTIVITY"; default_timeout=900 ;;
    s) activity="$XR_PLAYER_ACTIVITY"; default_timeout=2000 ;;  # soak: probe default 30 min + slack
    *) activity="$XR_PLAYER_ACTIVITY"; default_timeout=300 ;;
  esac
  # without --timeout: max(per-probe default, duration + 120 s of slack for startup and result writing)
  if [[ -z "$timeout" ]]; then
    timeout="$default_timeout"
    if [[ -n "$duration" ]] && ((duration + 120 > timeout)); then timeout=$((duration + 120)); fi
  fi
  select_device
  acquire_lock
  [[ "$reinstall" == true ]] && install_if_changed
  if ! a shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -q "$activity"; then
    die "probe $id: $activity not in $PKG (install a current xr debug build: device.sh install)"
  fi
  local run_id; run_id="$(date +%Y%m%d-%H%M%S)-$$"
  local remote="/sdcard/Android/data/$PKG/files/xr-diag/probe-$id-$run_id.json"
  local cmd="am start -n $PKG/$activity --es probe $id --es runId $run_id"
  [[ -n "$url" ]] && cmd+=" --es url $(shq "$url")"
  [[ -n "$duration" ]] && cmd+=" --ei durationS $duration"
  [[ -n "$only" ]] && cmd+=" --es only $(shq "$only")"
  [[ "$keep_cache" == true ]] && cmd+=" --ez keepCache true"
  local arg
  for arg in "${extra[@]+"${extra[@]}"}"; do cmd+=" $(shq "$arg")"; done
  if [[ "$id" == g || -n "$url" || "$id" =~ ^[bce]$ ]]; then
    ensure_reverse
    server_up || info "warning: the test media server is not running (xr-scripts/device.sh serve); media will not load"
  fi
  local dir; dir="$(new_report_dir)"
  if [[ "$APK_INSTALLED" == true ]]; then
    info "probe $id: APK was just installed; settle ${XR_SETTLE_S:-8}s, force-stop $PKG, settle 2s"
    force_stop_settle installed
  else
    info "probe $id: force-stop $PKG and wait ${XR_SETTLE_S:-8}s"
    force_stop_settle
  fi
  [[ "$prox" == true ]] && prox_close
  a shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  start_logcat "$dir/logcat.txt"
  local am_out
  am_out="$(a shell "$cmd" 2>&1 | tr -d '\r' || true)"
  if grep -qE 'Error|Exception' <<<"$am_out"; then
    stop_logcat
    pull_diag_into "$dir" no-logcat
    printf '%s\n' "$am_out" >&2
    die "probe $id: am start failed (see above). Logs: $dir"
  fi
  echo "probe $id: started $activity (runId $run_id); waiting up to ${timeout}s for $remote"
  local frc=0; wait_app_focus "$remote" || frc=$?
  if ((frc == 2)); then
    stop_logcat
    pull_diag_into "$dir" no-logcat
    a shell am force-stop "$PKG" >/dev/null 2>&1 || true
    die "probe $id: Guardian overlay still up after $(focus_wait_s)s (clear \"Finding position\" in the headset; XR_FOCUS_WAIT=S changes the wait). Logs: $dir"
  fi
  [[ "$id" == f ]] && echo "probe f: in the headset, follow the on-screen steps (Next step), then press Save or Save & exit"
  local waited=0 shot_done=false
  until [[ "$(a shell "[ -s $remote ] && echo yes" 2>/dev/null | tr -d '\r' || true)" == yes ]]; do
    if ((waited >= timeout)); then
      if [[ "$id" == f ]]; then
        # person-driven probe: force-stop skips onStop's auto-save, so send the app to the background first
        info "probe f: timeout; sending the app to the background (HOME) so onStop auto-saves"
        a shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
        local sv=0
        until [[ "$(a shell "[ -s $remote ] && echo yes" 2>/dev/null | tr -d '\r' || true)" == yes ]] || ((sv >= 10)); do sleep 2; sv=$((sv + 2)); done
        sleep 1
      fi
      stop_logcat
      pull_diag_into "$dir" no-logcat
      a shell am force-stop "$PKG" >/dev/null 2>&1 || true
      if [[ "$id" == f && -s "$dir/xr-diag/probe-$id-$run_id.json" ]]; then
        echo "probe f: saved on timeout: $dir/xr-diag/probe-$id-$run_id.json"
        probe_summary "$dir/xr-diag/probe-$id-$run_id.json" "$id" "$dir/xr-diag/probe-$id-$run_id.detail.json" | tee "$dir/summary-probe-$id.txt" || true
        echo "$dir"
        exit 0
      fi
      die "probe $id: no result after ${timeout}s (headset asleep/off-head, \"Device is static\", or a system dialog blocking launches? see TESTING.md section 3). Logs: $dir"
    fi
    sleep 3
    waited=$((waited + 3))
    lock_touch
    dismiss_guardian "$dir/logcat.txt"
    if [[ -n "$shot_at" && "$shot_done" == false ]] && ((waited >= shot_at)); then
      shot_done=true
      take_screenshot "$dir" "${waited}s"
    fi
    if ((waited % 60 == 0)); then info "probe $id: still waiting (${waited}s)"; fi
  done
  sleep 2
  stop_logcat
  pull_diag_into "$dir" no-logcat
  a shell am force-stop "$PKG" >/dev/null 2>&1 || true
  [[ -n "$shot_at" ]] && pull_quest_screenshot "$dir"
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
  install [--if-changed]        install the xr debug APK (arm64-v8a if built, else universal); --if-changed skips it when the
                                installed APK has the same sha256
  play <id> [--mode 2d|immersive] [--engine exo|mpv|auto] [--start-ms N] [--title T]
                                start playback of a test-media item (id from manifest.json; unique substring ok)
  library                       open the in-headset XR Test Library screen
  diag [--no-session] [--no-prox] [--timeout S]
                                run XrDiagnosticsActivity (debug builds), wait for its capability report, pull xr-diag/ +
                                logcat to $REPORTS_ROOT/<timestamp>/ and print a summary; --no-session skips the OpenXR session probe.
                                Takes the device lock, sends prox_close (unless --no-prox), captures logcat, dismisses Guardian
  probe <a-g|s> [--url URL] [--duration S] [--only IDS] [--timeout S] [--keep-cache] [--no-prox] [--screenshot-at S]
        [--reinstall] [-- AM_ARGS...]
                                run a feasibility probe (P0.6) unattended: a-e and s = XrPlayerActivity --es probe <id> (s = render-core soak, default 30 min:
                                use --duration 1800 --timeout 2400; extras after --: --ei soakSampleS/soakWarmupS, --ez soakChurn true), f = 2D input
                                probe (needs a person in the headset; waits until Save; never sends prox_close), g = decoder
                                throughput (~6 min; needs serve + connect; --only filters item ids). --url: media for b/c/e or one
                                file for g; --duration -> --ei durationS; AM_ARGS are appended to am start. Takes the device lock,
                                force-stops + waits 8 s, prox_close (unless --no-prox: use it when wearing the headset), captures
                                logcat, presses BACK on the Guardian dialog, optional screenshot at S s, --reinstall installs the
                                local APK if it differs. Waits for xr-diag/probe-<id>-<runId>.json (timeout a-e 300, s 2000, f 600, g 900 s; always at least --duration + 120),
                                pulls xr-diag/ + logcat to $REPORTS_ROOT/<timestamp>/, force-stops, prints a summary
  pull-logs                     pull xr-diag/ (rolling log nuvioxr.log*, capability reports) + a logcat dump to $REPORTS_ROOT/<timestamp>/
  screenshot                    save a screenshot into the reports dir
  logcat [-d] [-c]              filtered logcat tail (NuvioXR, ExoPlayer, the app); -d dumps the buffer and exits; -c clears the buffer and exits

Env: ANDROID_SERIAL, XR_DEVICE (serial or host:port), XR_TEST_PORT ($PORT), XR_TEST_ROOT, XR_REPORTS_DIR, XR_REPORT_DIR, ADB,
     XR_DEVICE_LOCK (device lock dir, default \${TMPDIR:-/tmp}/nuvioxr-device.lock, now $LOCK_PATH; "none" disables it),
     XR_LOCK_WAIT (max wait for the lock, s, default 900), XR_SETTLE_S (settle wait after force-stop, s, default 8).
EOF
}

main() {
  DEVICE_SH_ARGS="$*"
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
