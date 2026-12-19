#!/usr/bin/env bash
# Generates the NuvioXR synthetic, labelled test-media matrix into $XR_TEST_MEDIA_DIR/media (default ~/NuvioXR-test-media/media).
# Idempotent: existing outputs are skipped (FORCE=1 rebuilds). Usage: make_test_media.sh [stage...]
# Stages: tools 2d 3d mvhevc vr ambi subs real   (default: all)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="${XR_TEST_ROOT:-$HOME/NuvioXR-test-media}"
MEDIA="${XR_TEST_MEDIA_DIR:-$ROOT/media}"
WORK="$ROOT/work"
TOOLS="$ROOT/tools"
PY="$TOOLS/venv/bin/python"
GEN="$HERE/lib/gen_pattern.py"
SM_SHA=2308497c39bb604a7c3ba56ac17e302f2b1b6a96   # google/spatial-media, pinned commit
SM_ZIP_SHA256=b0a77d50c20cd89a07b520791763ea8fc12fef0a6efb5ac997469e2dfa57e3a2
PILLOW_VER=13.0.0
NUMPY_VER=2.5.5
SM="$TOOLS/sm/spatial-media-$SM_SHA"
FF=(ffmpeg -hide_banner -loglevel error -y)
FORCE="${FORCE:-}"
mkdir -p "$MEDIA"/{2d,3d,vr,audio,subs,real,ext} "$WORK" "$TOOLS"
find "$MEDIA" "$WORK" -name '.partial.*' -delete 2>/dev/null || true   # leftovers of an interrupted run

log() { echo "[make_test_media] $*"; }
need() { [[ -n "$FORCE" || ! -s "$1" ]]; }                    # true when $1 has to be built
tmp() { echo "$(dirname "$1")/.partial.$$.${1##*/}"; }   # temp file next to the output; mv into place only on success
lnk() { ln -f "$1" "$2"; }                                       # hardlink alias (token-named variants)
gen() { "$PY" "$GEN" "$@"; }
beep() { local e="0.5*sin(2*PI*1000*t)*lt(mod(t,1),0.1)"; echo "aevalsrc='$e|$e':s=48000:d=$1"; }
spatial() { PYTHONPATH="$SM" "$PY" -m spatialmedia "$@" >/dev/null; }
spatial_to() { # in out injector-args... : inject into a temp file, mv on success
  local in="$1" out="$2" t; shift 2; t="$(tmp "$out")"
  if spatial -i -2 "$@" "$in" "$t"; then mv "$t" "$out"; else rm -f "$t"; return 1; fi
}
remux() { # in out : stream copy into mp4/mkv atomically
  local t; t="$(tmp "$2")"; "${FF[@]}" -i "$1" -c copy -movflags +faststart "$t" && mv "$t" "$2"
}

H264=(-c:v libx264 -preset medium -crf 20 -pix_fmt yuv420p -g 30 -keyint_min 30 -sc_threshold 0)
H265=(-c:v libx265 -preset veryfast -crf 26 -pix_fmt yuv420p -tag:v hvc1 -x265-params "keyint=30:min-keyint=30:log-level=error")
AAC=(-c:a aac -b:a 128k)
BT709=(-colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv)

stage_tools() {
  local missing=()
  for c in ffmpeg ffprobe python3 mkvmerge curl unzip shasum; do command -v "$c" >/dev/null || missing+=("$c"); done
  if [[ ${#missing[@]} -gt 0 ]]; then
    echo "[make_test_media] missing required tools: ${missing[*]}" >&2
    echo "  install them first, e.g.: brew install ffmpeg mkvtoolnix   (ffmpeg needs libx264, libx265, libopus, v360)" >&2
    exit 1
  fi
  if [[ ! -x "$PY" ]]; then
    log "creating venv + pillow==$PILLOW_VER numpy==$NUMPY_VER"; python3 -m venv "$TOOLS/venv"
    "$PY" -m pip -q install "pillow==$PILLOW_VER" "numpy==$NUMPY_VER"
  fi
  if [[ ! -d "$SM" ]]; then
    log "fetching google/spatial-media @ ${SM_SHA:0:12} (Apache-2.0) metadata injector"
    curl -fsSL -o "$TOOLS/sm_pin.zip" "https://github.com/google/spatial-media/archive/$SM_SHA.zip"
    got="$(shasum -a 256 "$TOOLS/sm_pin.zip" | cut -d' ' -f1)"
    [[ "$got" == "$SM_ZIP_SHA256" ]] || { echo "[make_test_media] spatial-media zip sha256 mismatch ($got)" >&2; rm -f "$TOOLS/sm_pin.zip"; exit 1; }
    rm -rf "$TOOLS/sm"; unzip -q -o "$TOOLS/sm_pin.zip" -d "$TOOLS/sm"
  fi
  return 0
}

# ---------------------------------------------------------------------------------------------- 2D
flat2d() { # out fps dur label [w h]
  local out="$1" fps="$2" dur="$3" label="$4" t; need "$out" || return 0; t="$(tmp "$out")"
  log "2d: $out"
  gen flat --mode mono --fps "$fps" --dur "$dur" --label "$label" |
    "${FF[@]}" -f rawvideo -pix_fmt rgb24 -s 1920x1080 -r "$fps" -i - -f lavfi -i "$(beep "$dur")" \
      -vf "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p" "${H264[@]}" "${BT709[@]}" "${AAC[@]}" -shortest -movflags +faststart "$t"
  mv "$t" "$out"
}

hdr_clip() { # out kind(sdr|pq|hlg) label
  local out="$1" kind="$2" label="$3" t x265extra; need "$out" || return 0; t="$(tmp "$out")"
  log "2d: $out ($kind, 4K)"
  if [[ "$kind" == sdr ]]; then
    gen flat --mode mono --fps 30 --dur 20 --label "$label" |
      "${FF[@]}" -f rawvideo -pix_fmt rgb24 -s 1920x1080 -r 30 -i - -f lavfi -i "$(beep 20)" \
        -vf "scale=3840:2160:flags=lanczos:out_color_matrix=bt709:out_range=tv,format=yuv420p" \
        -c:v libx265 -preset veryfast -crf 24 -pix_fmt yuv420p -tag:v hvc1 "${BT709[@]}" \
        -x265-params "keyint=30:min-keyint=30:colorprim=bt709:transfer=bt709:colormatrix=bt709:log-level=error" "${AAC[@]}" -shortest -movflags +faststart "$t"
  else
    local trc=smpte2084 extra="master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):max-cll=1000,400:hdr10=1:hdr10-opt=1"
    [[ "$kind" == hlg ]] && { trc=arib-std-b67; extra="atc-sei=18:pic-struct=0"; }
    gen flat --mode mono --fps 30 --dur 20 --label "$label" --hdr "$kind" |
      "${FF[@]}" -f rawvideo -pix_fmt rgb48le -s 1920x1080 -r 30 -i - -f lavfi -i "$(beep 20)" \
        -vf "scale=3840:2160:flags=lanczos:in_range=full:out_range=tv:out_color_matrix=bt2020nc,format=yuv420p10le" \
        -c:v libx265 -preset veryfast -crf 22 -pix_fmt yuv420p10le -tag:v hvc1 -colorspace bt2020nc -color_primaries bt2020 -color_trc "$trc" -color_range tv \
        -x265-params "keyint=30:min-keyint=30:colorprim=bt2020:transfer=$trc:colormatrix=bt2020nc:range=limited:repeat-headers=1:$extra:log-level=error" \
        "${AAC[@]}" -shortest -movflags +faststart "$t"
  fi
  mv "$t" "$out"
}

stage_2d() {
  flat2d "$MEDIA/2d/ref_1080p_h264_sdr_30fps.mp4" 30 30 "2D REF 1080p H.264 SDR"
  if need "$MEDIA/2d/ref_1080p_h264_sdr_30fps.mkv"; then
    remux "$MEDIA/2d/ref_1080p_h264_sdr_30fps.mp4" "$MEDIA/2d/ref_1080p_h264_sdr_30fps.mkv"
  fi
  hdr_clip "$MEDIA/2d/ref_2160p_hevc_sdr_30fps.mp4" sdr "2D REF 2160p HEVC SDR"
  hdr_clip "$MEDIA/2d/ref_2160p_hevc_hdr10_30fps.mp4" pq "2D REF 2160p HEVC HDR10 (PQ)"
  hdr_clip "$MEDIA/2d/ref_2160p_hevc_hlg_30fps.mp4" hlg "2D REF 2160p HEVC HLG"
  flat2d "$MEDIA/2d/fps_23.976_1080p.mp4" 24000/1001 20 "FRAME RATE 23.976"
  flat2d "$MEDIA/2d/fps_25_1080p.mp4" 25 20 "FRAME RATE 25"
  flat2d "$MEDIA/2d/fps_29.97_1080p.mp4" 30000/1001 20 "FRAME RATE 29.97"
  flat2d "$MEDIA/2d/fps_59.94_1080p.mp4" 60000/1001 20 "FRAME RATE 59.94"
  return 0
}

# ---------------------------------------------------------------------------------------------- 3D frame packed
stage_3d() {
  local src="$WORK/stereo_fsbs_src.mkv" d="$MEDIA/3d" t
  if need "$src"; then
    log "3d: stereo source (3840x1080 FSBS, lossless-ish)"; t="$(tmp "$src")"
    gen flat --mode stereo --fps 30 --dur 30 --label "3D TEST" |
      "${FF[@]}" -f rawvideo -pix_fmt rgb24 -s 3840x1080 -r 30 -i - -f lavfi -i "$(beep 30)" \
        -vf "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p" -c:v libx264 -preset veryfast -crf 8 -g 30 "${BT709[@]}" -c:a aac -b:a 128k -shortest "$t"
    mv "$t" "$src"
  fi
  # name | filter graph producing the packed frame | mkv stereo-mode | mp4 st3d
  pack3d() { # name label graph stereomode st3d plain  (plain = neutral file name of the bare file: no format token in it)
    local name="$1" label="$2" graph="$3" sm="$4" st3d="$5" o="$d/${6}_nometa.mkv" m="$d/${1}_meta.mkv"
    if need "$o"; then
      log "3d: $o"; t="$(tmp "$o")"
      "${FF[@]}" -i "$src" -filter_complex "$graph" -map "[v]" -map 0:a "${H264[@]}" "${BT709[@]}" -c:a copy "$t"; mv "$t" "$o"
    fi
    if need "$m"; then
      log "3d: $m (StereoMode=$sm)"; t="$(tmp "$m")"
      mkvmerge -q -o "$t" --stereo-mode "0:$sm" "$o" >/dev/null; mv "$t" "$m"
    fi
    if [[ -n "$st3d" ]] && need "$d/${name}_meta.mp4"; then
      log "3d: $d/${name}_meta.mp4 (st3d $st3d)"
      remux "$o" "$WORK/x_$name.mp4"
      spatial_to "$WORK/x_$name.mp4" "$d/${name}_meta.mp4" -p none -s "$st3d"
    fi
  }
  local L='[0:v]split[a][b];[a]crop=1920:1080:0:0[l0];[b]crop=1920:1080:1920:0[r0]'
  pack3d fsbs_3840x1080 FSBS "$L;[l0][r0]hstack[v]" 1 left-right clip01_3840x1080
  pack3d hsbs_1920x1080 HSBS "$L;[l0]scale=960:1080[l];[r0]scale=960:1080[r];[l][r]hstack[v]" 1 left-right clip02_1920x1080
  pack3d ftb_1920x2160 FTB "$L;[l0][r0]vstack[v]" 3 top-bottom clip03_1920x2160
  pack3d htb_1920x1080 HTB "$L;[l0]scale=1920:540[l];[r0]scale=1920:540[r];[l][r]vstack[v]" 3 top-bottom clip04_1920x1080
  # filename-token variants (bare files, identical content to the nometa ones)
  lnk "$d/clip02_1920x1080_nometa.mkv" "$d/Movie.2024.3D.HSBS.1080p.mkv"
  lnk "$d/clip02_1920x1080_nometa.mkv" "$d/Movie.2024.3D.Half-SBS.1080p.mkv"
  lnk "$d/clip01_3840x1080_nometa.mkv" "$d/Movie.2024.3D.FSBS.1080p.mkv"
  lnk "$d/clip01_3840x1080_nometa.mkv" "$d/Movie.2024.3D.SBS.1080p.mkv"
  lnk "$d/clip04_1920x1080_nometa.mkv" "$d/Movie.2024.3D.HTB.1080p.mkv"
  lnk "$d/clip04_1920x1080_nometa.mkv" "$d/Movie.2024.3D.H-OU.1080p.mkv"
  lnk "$d/clip03_1920x2160_nometa.mkv" "$d/Movie.2024.3D.FTB.1080p.mkv"
  lnk "$d/clip03_1920x2160_nometa.mkv" "$d/Movie.2024.3D.TAB.1080p.mkv"
  return 0
}

# ---------------------------------------------------------------------------------------------- VR
vr_encode() { # in graph out [extra ffmpeg args]  (graph yields [v]; audio copied from input 0)
  local in="$1" graph="$2" out="$3" t; shift 3; need "$out" || return 0; t="$(tmp "$out")"
  log "vr: $out"
  "${FF[@]}" -i "$in" -filter_complex "$graph" -map "[v]" -map 0:a "${H265[@]}" -c:a copy "$@" "$t"; mv "$t" "$out"
}
vr_meta_mkv() { # nometa.mkv out.mkv mkvmerge-args...
  local in="$1" out="$2" t; shift 2; need "$out" || return 0; t="$(tmp "$out")"
  log "vr: $out"; mkvmerge -q -o "$t" "$@" "$in" >/dev/null; mv "$t" "$out"
}
vr_meta_mp4() { # nometa.mkv out.mp4 spatialmedia-args...
  local in="$1" out="$2" t; shift 2; need "$out" || return 0
  log "vr: $out"; remux "$in" "$WORK/x_vr.mp4"; spatial_to "$WORK/x_vr.mp4" "$out" "$@"
}

stage_vr() {
  local d="$MEDIA/vr" t
  cube_atlas
  local bg="$WORK/erp_bg.png"
  erp_bg
  local mono="$WORK/vr_mono_erp.mkv" st="$WORK/vr_stereo_tb.mkv"
  if need "$mono"; then
    log "vr: mono ERP source"; t="$(tmp "$mono")"
    gen vr --bg "$bg" --mode mono --fps 30 --dur 20 --label "VR TEST" |
      "${FF[@]}" -f rawvideo -pix_fmt rgb24 -s 3840x1920 -r 30 -i - -f lavfi -i "$(beep 20)" -c:v libx264 -preset veryfast -crf 8 -pix_fmt yuv420p -g 30 -c:a aac -b:a 128k -shortest "$t"; mv "$t" "$mono"
  fi
  if need "$st"; then
    log "vr: stereo ERP TB source"; t="$(tmp "$st")"
    gen vr --bg "$bg" --mode stereo --fps 30 --dur 20 --label "VR TEST" |
      "${FF[@]}" -f rawvideo -pix_fmt rgb24 -s 3840x3840 -r 30 -i - -f lavfi -i "$(beep 20)" -c:v libx264 -preset veryfast -crf 8 -pix_fmt yuv420p -g 30 -c:a aac -b:a 128k -shortest "$t"; mv "$t" "$st"
  fi
  # per-eye helper: split TB source into eyes, apply $1 to both, stack with $2 (hstack|vstack)
  eyes() { echo "[0:v]split[a][b];[a]crop=3840:1920:0:0,$1[l];[b]crop=3840:1920:0:1920,$1[r];[l][r]$2[v]"; }
  local E360="v360=input=e:output=e:w=2880:h=1440:interp=cubic"
  local E180="v360=input=e:output=hequirect:w=1920:h=1920:interp=cubic"

  vr_encode "$mono" "[0:v]null[v]" "$d/clip11_3840x1920_nometa.mkv"
  vr_encode "$st" "$(eyes "$E360" vstack)" "$d/clip12_2880x2880_nometa.mkv"
  vr_encode "$st" "$(eyes "$E180" hstack)" "$d/clip13_3840x1920_nometa.mkv"
  vr_encode "$mono" "[0:v]v360=input=e:output=hequirect:w=1920:h=1920:interp=cubic[v]" "$d/clip14_1920x1920_nometa.mkv"
  vr_encode "$mono" "[0:v]v360=input=e:output=c3x2:w=3072:h=2048:interp=cubic[v]" "$d/clip15_3072x2048_nometa.mkv"
  vr_encode "$mono" "[0:v]v360=input=e:output=eac:w=3072:h=2048:interp=cubic[v]" "$d/clip16_3072x2048_nometa.mkv"
  local fov
  for fov in 180 190 200; do
    vr_encode "$st" "$(eyes "v360=input=e:output=fisheye:h_fov=$fov:v_fov=$fov:w=1920:h=1920:interp=cubic,format=yuv420p,geq=lum='if(gt(hypot(X-W/2,Y-H/2),W/2),16,lum(X,Y))':cb='if(gt(hypot(X-W/2,Y-H/2),W/2),128,cb(X,Y))':cr='if(gt(hypot(X-W/2,Y-H/2),W/2),128,cr(X,Y))'" hstack)" "$d/fisheye${fov}_sbs_3840x1920_nometa.mkv"
  done

  # metadata variants. Matroska: StereoMode + Projection (type 1 = equirect, 2 = cubemap). VR180 bounds: left/right 0x40000000.
  local B180="00000000 00000000 00000000 40000000 40000000"
  local eqpriv0="00000000 00000000 00000000 00000000 00000000"
  vr_meta_mkv "$d/clip11_3840x1920_nometa.mkv" "$d/erp360_mono_3840x1920_meta.mkv" --projection-type 0:1 --projection-private "0:${eqpriv0// /}"
  vr_meta_mkv "$d/clip12_2880x2880_nometa.mkv" "$d/erp360_tb_2880x2880_meta.mkv" --stereo-mode 0:3 --projection-type 0:1 --projection-private "0:${eqpriv0// /}"
  vr_meta_mkv "$d/clip13_3840x1920_nometa.mkv" "$d/erp180_sbs_3840x1920_meta.mkv" --stereo-mode 0:1 --projection-type 0:1 --projection-private "0:${B180// /}"
  vr_meta_mkv "$d/clip14_1920x1920_nometa.mkv" "$d/heq180_mono_1920x1920_meta.mkv" --projection-type 0:1 --projection-private "0:${B180// /}"
  vr_meta_mkv "$d/clip15_3072x2048_nometa.mkv" "$d/cubemap3x2_mono_3072x2048_meta.mkv" --projection-type 0:2 --projection-private "0:000000000000000000000000"
  # MP4 (sv3d + st3d via google spatial-media; the injector only knows equirect)
  vr_meta_mp4 "$d/clip11_3840x1920_nometa.mkv" "$d/erp360_mono_3840x1920_meta.mp4" -p equirectangular
  vr_meta_mp4 "$d/clip12_2880x2880_nometa.mkv" "$d/erp360_tb_2880x2880_meta.mp4" -p equirectangular -s top-bottom
  vr_meta_mp4 "$d/clip13_3840x1920_nometa.mkv" "$d/erp180_sbs_3840x1920_meta.mp4" -p equirectangular -s left-right -b 0:0:1073741824:1073741824
  vr_meta_mp4 "$d/clip14_1920x1920_nometa.mkv" "$d/heq180_mono_1920x1920_meta.mp4" -p equirectangular -b 0:0:1073741824:1073741824
  for f in clip11_3840x1920 clip13_3840x1920; do
    if need "$d/${f}_nometa.mp4"; then remux "$d/${f}_nometa.mkv" "$d/${f}_nometa.mp4"; fi
  done
  # filename-token variants
  lnk "$d/clip13_3840x1920_nometa.mkv" "$d/Movie.2024.VR180.3D.SBS.mkv"
  lnk "$d/clip12_2880x2880_nometa.mkv" "$d/Movie.2024.360.3D.TB.mkv"
  lnk "$d/clip11_3840x1920_nometa.mkv" "$d/Movie.2024.360.mkv"
  lnk "$d/clip14_1920x1920_nometa.mkv" "$d/Movie.2024.VR180.HEQ.mkv"
  lnk "$d/clip15_3072x2048_nometa.mkv" "$d/Movie.2024.360.CUBEMAP.mkv"
  lnk "$d/clip16_3072x2048_nometa.mkv" "$d/Movie.2024.360.EAC.mkv"
  lnk "$d/clip17_3840x1920_nometa.mkv" "$d/Movie.2024.FISHEYE180.3D.SBS.mkv"
  lnk "$d/clip18_3840x1920_nometa.mkv" "$d/Movie.2024.FISHEYE190.3D.SBS.mkv"
  lnk "$d/clip19_3840x1920_nometa.mkv" "$d/Movie.2024.MKX200.3D.SBS.mkv"
  return 0
}

# ---------------------------------------------------------------------------------------------- spatial audio
stage_ambi() {
  local d="$MEDIA/audio" bg="$WORK/erp_bg.png" t
  stage_vr_bg
  local v="$WORK/ambi_video.mkv" a4="$WORK/ambi4.f32" a6="$WORK/ambi6.f32"
  if need "$a4"; then gen ambi --dur 30 >"$(tmp "$a4")" && mv "$(tmp "$a4")" "$a4"; fi
  if need "$a6"; then gen ambi --dur 30 --headlocked >"$(tmp "$a6")" && mv "$(tmp "$a6")" "$a6"; fi
  if need "$v"; then
    log "ambi: ERP video source"; t="$(tmp "$v")"
    gen vr --bg "$bg" --mode mono --fps 30 --dur 30 --label "AMBISONIC TEST" --ambi |
      "${FF[@]}" -f rawvideo -pix_fmt rgb24 -s 3840x1920 -r 30 -i - "${H265[@]}" -an "$t"; mv "$t" "$v"
  fi
  local o
  o="$d/ambi_foa_erp360_aac_nometa.mp4"
  if need "$o"; then
    log "ambi: $o"; t="$(tmp "$o")"
    "${FF[@]}" -i "$v" -f f32le -ar 48000 -ch_layout 4.0 -i "$a4" -map 0:v -map 1:a -c:v copy -c:a aac -b:a 320k -shortest -movflags +faststart "$t"; mv "$t" "$o"
  fi
  o="$d/ambi_foa_erp360_aac.mp4"
  need "$o" && { log "ambi: $o (sv3d + SA3D)"; spatial_to "$d/ambi_foa_erp360_aac_nometa.mp4" "$o" -p equirectangular -a; }
  o="$d/ambi_foa_erp360_opus_nometa.mp4"
  if need "$o"; then
    log "ambi: $o"; t="$(tmp "$o")"
    "${FF[@]}" -i "$v" -f f32le -ar 48000 -ac 4 -i "$a4" -map 0:v -map 1:a -c:v copy -c:a libopus -mapping_family 255 -b:a 256k -shortest -movflags +faststart "$t"; mv "$t" "$o"
  fi
  o="$d/ambi_foa_erp360_opus.mp4"
  need "$o" && { log "ambi: $o"; spatial_to "$d/ambi_foa_erp360_opus_nometa.mp4" "$o" -p equirectangular -a || log "WARN: spatial-media cannot tag the Opus variant"; }
  o="$d/ambi_foa_headlocked_erp360_opus_nometa.mp4"   # AAC cannot carry it: the 5.1 LFE slot (channel 4 = X) gets low-passed
  if need "$o"; then
    log "ambi: $o"; t="$(tmp "$o")"
    "${FF[@]}" -i "$v" -f f32le -ar 48000 -ac 6 -i "$a6" -map 0:v -map 1:a -c:v copy -c:a libopus -mapping_family 255 -b:a 384k -shortest -movflags +faststart "$t"; mv "$t" "$o"
  fi
  o="$d/ambi_foa_headlocked_erp360_opus.mp4"
  need "$o" && { log "ambi: $o"; spatial_to "$d/ambi_foa_headlocked_erp360_opus_nometa.mp4" "$o" -p equirectangular -a || log "WARN: head-locked tagging failed"; }
  return 0
}
stage_vr_bg() { cube_atlas; erp_bg; }
cube_atlas() {
  local o="$MEDIA/vr/labelled_faces_atlas.png" t; need "$o" || return 0; t="$(tmp "$o")"
  log "vr: labelled cube atlas"; gen cube --size 1024 --out "$t" && mv "$t" "$o"
}
erp_bg() {
  local o="$WORK/erp_bg.png" t; need "$o" || return 0; t="$(tmp "$o")"
  "${FF[@]}" -i "$MEDIA/vr/labelled_faces_atlas.png" -vf "v360=input=c3x2:output=e:w=3840:h=1920:interp=cubic" -frames:v 1 -update 1 "$t" && mv "$t" "$o"
}

# ---------------------------------------------------------------------------------------------- subtitles
stage_subs() {
  local d="$MEDIA/subs" base="$MEDIA/2d/ref_1080p_h264_sdr_30fps.mp4" t
  [[ -s "$base" ]] || stage_2d
  cat >"$d/sub_ext_srt.en.srt" <<'EOF'
1
00:00:02,000 --> 00:00:06,000
SRT cue 1 - plain, bottom centre

2
00:00:07,000 --> 00:00:11,000
SRT cue 2 - <i>italic</i>, <b>bold</b> and <font color="#ffff00">yellow</font>
second line of the same cue

3
00:00:12,000 --> 00:00:16,000
{\an8}SRT cue 3 - top centre ({\an8} tag)

4
00:00:17,000 --> 00:00:21,000
SRT cue 4 - unicode: aeiou accents, CJK 字幕, RTL שלום

5
00:00:22,000 --> 00:00:26,000
SRT cue 5 - a very long line that should wrap on narrow panels because it keeps going and going and going well past the width of the video

6
00:00:27,000 --> 00:00:29,500
SRT cue 6 - last cue, ends before the clip does
EOF
  sed -e 's/SRT cue/SRT-DE cue/' "$d/sub_ext_srt.en.srt" >"$d/sub_ext_srt.de.srt"
  need "$d/sub_ext_srt.mp4" && lnk "$base" "$d/sub_ext_srt.mp4"
  cat >"$d/styled.ass" <<'EOF'
[Script Info]
ScriptType: v4.00+
PlayResX: 1920
PlayResY: 1080
WrapStyle: 0
ScaledBorderAndShadow: yes

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Arial,60,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,3,1,2,40,40,230,1
Style: Top,Arial,60,&H0000FFFF,&H000000FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,3,1,8,40,40,40,1
Style: Box,Arial,56,&H00FFFFFF,&H000000FF,&H00A04000,&H80A04000,0,0,0,0,100,100,0,0,3,6,0,2,40,40,200,1
Style: Italic,Georgia,64,&H0000C8FF,&H000000FF,&H00000000,&H80000000,0,-1,0,0,100,100,0,0,1,3,2,2,40,40,230,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:02.00,0:00:06.00,Default,,0,0,0,,ASS cue 1 - Default style bottom centre
Dialogue: 0,0:00:07.00,0:00:11.00,Top,,0,0,0,,ASS cue 2 - Top style (an8, bold yellow)
Dialogue: 0,0:00:12.00,0:00:16.00,Default,,0,0,0,,{\an7\pos(100,200)\c&H00FF00&}ASS cue 3 - \pos(100,200) left aligned green
Dialogue: 0,0:00:17.00,0:00:21.00,Box,,0,0,0,,ASS cue 4 - opaque box style (BorderStyle 3)
Dialogue: 0,0:00:22.00,0:00:26.00,Italic,,0,0,0,,{\fad(500,500)}ASS cue 5 - italic Georgia with fade{\r} and a {\b1}bold{\b0} run
Dialogue: 0,0:00:26.50,0:00:29.50,Default,,0,0,0,,{\an5\move(300,300,1600,800)}ASS cue 6 - \move across the screen
Dialogue: 1,0:00:02.00,0:00:29.50,Top,,0,0,0,,{\an9\pos(1880,40)\fs34\c&HFFFFFF&}second layer: top-right, always on
EOF
  if need "$d/pgs_labelled.sup"; then gen pgs --dur 30 --out "$(tmp "$d/pgs_labelled.sup")" && mv "$(tmp "$d/pgs_labelled.sup")" "$d/pgs_labelled.sup"; fi
  local o="$d/sub_ass_embedded.mkv"
  need "$o" && { log "subs: $o"; mkvmerge -q -o "$(tmp "$o")" "$base" --language 0:eng --track-name 0:"ASS styled" "$d/styled.ass" >/dev/null; mv "$(tmp "$o")" "$o"; }
  o="$d/sub_pgs_embedded.mkv"
  need "$o" && { log "subs: $o"; mkvmerge -q -o "$(tmp "$o")" "$base" --language 0:eng --track-name 0:"PGS bitmap" "$d/pgs_labelled.sup" >/dev/null; mv "$(tmp "$o")" "$o"; }
  o="$d/sub_multi_embedded.mkv"
  need "$o" && { log "subs: $o"; mkvmerge -q -o "$(tmp "$o")" "$base" --language 0:eng --track-name 0:"ASS styled (default)" --default-track-flag 0:yes "$d/styled.ass" \
      --language 0:eng --track-name 0:"SRT English" --default-track-flag 0:no "$d/sub_ext_srt.en.srt" \
      --language 0:ger --track-name 0:"SRT Deutsch (forced)" --forced-display-flag 0:yes "$d/sub_ext_srt.de.srt" \
      --language 0:eng --track-name 0:"PGS bitmap" --default-track-flag 0:no "$d/pgs_labelled.sup" >/dev/null; mv "$(tmp "$o")" "$o"; }
  return 0
}

# ---------------------------------------------------------------------------------------------- real content
stage_real() {
  local src="$MEDIA/ext/bbb_sunflower_1080p_30fps_normal.mp4" o="$MEDIA/real/bbb_1080p_60s.mp4"
  if [[ -s "$src" ]]; then
    need "$o" && { log "real: $o"; "${FF[@]}" -ss 120 -t 60 -i "$src" -c copy -movflags +faststart "$(tmp "$o")"; mv "$(tmp "$o")" "$o"; }
  else
    log "real: $src missing; run fetch_test_sources.sh first (skipping real clip)"
  fi
  return 0
}

stage_mvhevc() {
  local o="$MEDIA/3d/mvhevc_1080p_labelled.mov" bin="$TOOLS/bin/make_mvhevc" src="$WORK/fsbs_for_mvhevc.mp4"
  [[ -s "$WORK/stereo_fsbs_src.mkv" ]] || stage_3d
  if [[ ! -x "$bin" || "$HERE/make_mvhevc.swift" -nt "$bin" ]]; then log "mvhevc: compiling make_mvhevc.swift"; mkdir -p "$TOOLS/bin"; swiftc -O -o "$bin" "$HERE/make_mvhevc.swift" 2>/dev/null; fi
  if need "$o"; then
    log "mvhevc: $o"
    "${FF[@]}" -i "$WORK/stereo_fsbs_src.mkv" -map 0:v -c copy "$src"
    "$bin" "$src" "$(tmp "$o")" 8 30 && mv "$(tmp "$o")" "$o"
  fi
  return 0
}

STAGES=("$@"); [[ ${#STAGES[@]} -eq 0 ]] && STAGES=(tools 2d 3d mvhevc vr ambi subs real)
for s in "${STAGES[@]}"; do log "== stage $s"; "stage_$s"; done
find "$MEDIA" "$WORK" -name '.partial.*' -delete 2>/dev/null || true
rm -f "$WORK"/x_*.mp4 2>/dev/null || true
log "done. $(du -sh "$MEDIA" | cut -f1) in $MEDIA"
