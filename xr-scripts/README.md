# xr-scripts: NuvioXR test-media pipeline

Builds a small, labelled test-media matrix outside the repo and serves it to the headset. Lives in `xr-scripts/` (not `scripts/`, which upstream `.gitignore` ignores). Everything is Mac-side; nothing here touches Gradle.

| File | Purpose |
|---|---|
| `make_test_media.sh` | Generates all synthetic clips (idempotent; `FORCE=1` rebuilds; stage names as args) |
| `fetch_test_sources.sh` | Downloads public MV-HEVC / MVC / 3D / Big Buck Bunny samples, sha256 + `SOURCES.md`, ffprobe/NAL checks |
| `make_mvhevc.swift` | AVFoundation/VideoToolbox MV-HEVC encoder (FSBS in, stereo MV-HEVC .mov out) |
| `make_dv_ipt.swift`, `make_dv_ipt.py` | Dolby Vision IPT-PQ-c2 test clips (HF10): the first encodes the picture (HEVC or stereo MV-HEVC), the second adds RPUs and the DV config (profile 5 or 20) |
| `serve_test_media.py` | Range/HEAD HTTP server + `/manifest.json` built from `catalog.json` |
| `device.sh` | Mac-to-headset helper: connect/adb reverse, serve, install, play, library, diag, pull-logs, screenshot, logcat (see `notes:TESTING` section 3) |
| `catalog.json` | Checked-in catalog (id, title, path, group, expect, truth, notes). Regenerate: `python3 xr-scripts/lib/make_catalog.py [--table]` |
| `lib/gen_pattern.py` | Pillow/numpy frame generator (flat 2D/3D, HDR PQ/HLG, labelled cubemap, VR overlay, ambisonic synth, PGS writer) |
| `lib/nal_scan.py` | Counts H.264 NAL types (NAL 20 = MVC non-base view) |

## Quick start

```bash
xr-scripts/make_test_media.sh          # ~15 min on an M3, ~0.42 GB (+ ~0.3 GB tools/work); needs ffmpeg + mkvtoolnix installed (it exits with a message if not; it never runs brew). Creates a venv with pinned Pillow/numpy and fetches google/spatial-media at a pinned commit (sha256-verified)
xr-scripts/fetch_test_sources.sh       # ~1 GB of downloads in media/ext (SKIP_BIG=1 skips the >100 MB ones); re-runs verify SHA256SUMS and re-download on mismatch
xr-scripts/make_test_media.sh real      # cut the BBB clip after the fetch (MV-HEVC sample is built by the default run, stage mvhevc)
python3 xr-scripts/serve_test_media.py          # 127.0.0.1:8765
adb reverse tcp:8765 tcp:8765                    # headset/emulator then uses http://127.0.0.1:8765/<path>
curl -s http://127.0.0.1:8765/manifest.json | head
```

Environment: `XR_TEST_ROOT` (default `~/NuvioXR-test-media`: tools, work, SOURCES.md, SHA256SUMS), `XR_TEST_MEDIA_DIR` (served folder, default `$XR_TEST_ROOT/media`), `XR_TEST_PORT` (8765), `FORCE=1`, `SKIP_BIG=1`.
Server flags: `--dir DIR --port N --bind ADDR` (`0.0.0.0` for LAN use instead of adb reverse), `--quiet`.

Layout of `media/`: `2d/ 3d/ vr/ audio/ subs/ real/ ext/` (`ext/` = downloads). `ext/` and generated media are never committed.

## What the synthetic clips look like

* Flat scenes: gradient + 120 px grid, big label, timecode `HH:MM:SS.mmm`, frame counter, moving ball, progress bar, and a white `BEEP` square in the first 100 ms of every second together with a 1 kHz beep (A/V sync, dropped frames). Stereo: left eye blue `LEFT EYE` (corner `L`), right eye orange `RIGHT EYE` (corner `R`); disparity NEAR +24 px (pop-out), SCREEN 0, FAR -20 px, ball +16 px. Left eye is first (left / top).
* VR: labelled cubemap (FRONT/BACK/LEFT/RIGHT/UP/DOWN, 15-degree yaw/pitch grid, yaw labels; yaw is positive towards LEFT, 0 = FRONT) converted with `v360`; four HUD clocks at 0/90/180/-90 degrees; orbiting ball. Stereo variants tint eyes and shift the ball by +-8 px.
* Ambisonics: AmbiX (ACN W,Y,Z,X; SN3D) 1 kHz beeps every 0.5 s, source FRONT 0-6 s, LEFT 6-12, BACK 12-18, RIGHT 18-24, UP 24-30; the picture shows the same.
* HDR: rendered in numpy (BT.709 -> BT.2020, PQ with SDR white at 203 nits, or HLG) at 1080p and lanczos-upscaled to 4K; the bottom strip has labelled patches 0/10/50/100/203/400/600/1000 nits.

## Metadata matrix (what carries what)

* MKV: `mkvmerge --stereo-mode` (1 = SBS left first, 3 = TB left first) and `--projection-type` (1 equirect, 2 cubemap) with ProjectionPrivate (VR180 bounds 25 % left/right). ffprobe shows Stereo3D / Spherical side data.
* MP4: `st3d` (frame-packed and VR stereo) and `sv3d` (equirect, VR180 bounds) via google/spatial-media (`-2`); `SA3D` for ambisonics (`-a`).
* No standard container signalling exists for EAC, fisheye or half/full SBS: those rely on filename tokens or manual override (nometa + token files).
* The `Movie.2024....` token files are hardlinks to the nometa files (zero extra disk). The nometa files themselves have neutral names (`clip01_3840x1080_nometa.mkv`, ...), so they test "no metadata, no token: 2D"; the `*_meta.*` files keep format names (metadata decides first).

## Notes

* MV-HEVC sample: `make_test_media.sh mvhevc` remuxes the FSBS source to MP4 and runs the compiled Swift tool (binary in `$XR_TEST_ROOT/tools/bin`). Verify: `ffprobe -show_streams` shows Stereo 3D side data (baseline, hero eye, HFOV); `ffmpeg -view_ids -1 -i x.mov -f null -` decodes 2x frames (both views).
* Kodi wiki sample pages are behind a Cloudflare challenge and are not fetched; MVC coverage comes from FFmpeg samples and ITU-T conformance streams. ITU streams are for conformance testing only: never commit them.
* Verify generated metadata: `ffprobe -v error -show_streams -select_streams v -show_entries stream_side_data FILE`.
