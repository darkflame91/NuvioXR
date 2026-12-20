#!/usr/bin/env python3
"""Writes xr-scripts/catalog.json (the checked-in test-media catalog) and prints the Markdown table used in
notes:TESTING section 5.  Run: python3 xr-scripts/lib/make_catalog.py [--table]"""
import json, os, sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(os.path.dirname(HERE), "catalog.json")
items = []


def neutral(plain):
    """Title for a nometa item: the title is passed to the app as a name hint (device.sh play), so it must carry no
    stereo/VR token (HSBS, SBS, 360, VR180, fisheye, ...), only the neutral clip number. The human description is in notes."""
    return "Clip %s (no metadata)" % plain[4:6]


def add(id, title, path, group, layout="MONO", projection="FLAT", stereo="MONO", audio="STEREO", hdr="SDR",
        source="default", notes="", truth=None, origin="generated", **extra):
    it = {"id": id, "title": title, "path": path, "group": group,
          "expect": {"layout": layout, "projection": projection, "stereo": stereo, "audio": audio, "hdr": hdr, "source": source},
          "origin": origin, "notes": notes}
    if truth:
        it["truth"] = truth
    it.update(extra)
    items.append(it)


# ---- 2D ----
add("2d_1080p_h264_mp4", "2D 1080p H.264 SDR 30fps (MP4)", "2d/ref_1080p_h264_sdr_30fps.mp4", "2d", notes="30 s. Flash + beep each second, timecode, frame counter: A/V sync and dropped-frame reference.")
add("2d_1080p_h264_mkv", "2D 1080p H.264 SDR 30fps (MKV)", "2d/ref_1080p_h264_sdr_30fps.mkv", "2d", notes="Same content, Matroska container.")
add("2d_2160p_hevc_sdr", "2D 4K HEVC SDR", "2d/ref_2160p_hevc_sdr_30fps.mp4", "2d", notes="Rendered at 1080p, lanczos-upscaled to 3840x2160 (flat detail), HEVC Main, BT.709.")
add("2d_2160p_hevc_hdr10", "2D 4K HEVC HDR10 (PQ)", "2d/ref_2160p_hevc_hdr10_30fps.mp4", "2d", hdr="HDR10", notes="Main10, BT.2020/PQ, mastering display P3-D65 0.0001-1000 nits, MaxCLL 1000, MaxFALL 400. Bottom strip = luminance patches 0..1000 nits (labelled): check tone mapping/clipping.")
add("2d_2160p_hevc_hlg", "2D 4K HEVC HLG", "2d/ref_2160p_hevc_hlg_30fps.mp4", "2d", hdr="HLG", notes="Main10, BT.2020/ARIB STD-B67. Same patch strip.")
for fps, f in (("23.976", "fps_23.976_1080p"), ("25", "fps_25_1080p"), ("29.97", "fps_29.97_1080p"), ("59.94", "fps_59.94_1080p")):
    add("2d_fps_" + fps.replace(".", "_"), "2D 1080p %s fps" % fps, "2d/%s.mp4" % f, "2d", notes="20 s. Frame-rate switching / judder / refresh-rate selection test (exact rational rate).")
add("real_bbb_1080p", "Big Buck Bunny 1080p (60 s cut)", "real/bbb_1080p_60s.mp4", "real", origin="download", notes="Real content for perceptual checks. (c) Blender Foundation, CC-BY 3.0. Produced by make_test_media.sh from fetch_test_sources.sh download.")

# ---- 3D frame packed ----
PK = {"fsbs": ("FSBS", "SBS_FULL", "LR", "3840x1080"), "hsbs": ("HSBS", "SBS_HALF", "LR", "1920x1080"),
      "ftb": ("FTB", "TB_FULL", "TB", "1920x2160"), "htb": ("HTB", "TB_HALF", "TB", "1920x1080")}
# Neutral names for the bare (nometa) files: a format token in the name would make detection find the layout (P3.2b).
PLAIN3D = {"fsbs": "clip01_3840x1080", "hsbs": "clip02_1920x1080", "ftb": "clip03_1920x2160", "htb": "clip04_1920x1080"}
for k, (nm, lay, st, res) in PK.items():
    base = "3d/%s_%s" % (k, res)
    note = "Left eye = blue tint 'LEFT EYE', right eye = orange 'RIGHT EYE'; disparity NEAR +24px, SCREEN 0, FAR -20px, ball +16px. Left eye first (%s)." % ("left" if st == "LR" else "top")
    add("3d_%s_nometa" % k, neutral(PLAIN3D[k]), "3d/" + PLAIN3D[k] + "_nometa.mkv", "3d", layout="MONO", stereo="MONO", source="default",
        truth={"layout": lay, "stereo": st}, notes="Bare file with a neutral name (no token): detection gives 2D, as 32:9 / 1:2 aspects alone never decide. Manual override must work. " + note)
    add("3d_%s_meta_mkv" % k, "%s (MKV StereoMode)" % nm, base + "_meta.mkv", "3d", layout=lay, stereo=st, source="metadata",
        notes="Matroska StereoMode=%d written by mkvmerge. " % (1 if st == "LR" else 3) + note)
for k in ("fsbs", "hsbs", "ftb", "htb"):
    nm, lay, st, res = PK[k]
    add("3d_%s_meta_mp4" % k, "%s (MP4 st3d)" % nm, "3d/%s_%s_meta.mp4" % (k, res), "3d", layout=lay, stereo=st, source="metadata",
        notes="ISO st3d box (%s) injected with google/spatial-media. Note: st3d has no half/full flag." % ("left-right" if st == "LR" else "top-bottom"))
TOK = [("Movie.2024.3D.HSBS.1080p.mkv", "hsbs", "SBS_HALF", "LR", "token HSBS"), ("Movie.2024.3D.Half-SBS.1080p.mkv", "hsbs", "SBS_HALF", "LR", "token Half-SBS"),
       ("Movie.2024.3D.FSBS.1080p.mkv", "fsbs", "SBS_FULL", "LR", "token FSBS (content is 3840x1080)"),
       ("Movie.2024.3D.SBS.1080p.mkv", "fsbs", "SBS_FULL", "LR", "bare token SBS; content is 3840x1080 so SBS_FULL is correct (ambiguous token: half vs full decided by aspect ratio)"),
       ("Movie.2024.3D.HTB.1080p.mkv", "htb", "TB_HALF", "TB", "token HTB"), ("Movie.2024.3D.H-OU.1080p.mkv", "htb", "TB_HALF", "TB", "token H-OU"),
       ("Movie.2024.3D.FTB.1080p.mkv", "ftb", "TB_FULL", "TB", "token FTB (content is 1920x2160)"),
       ("Movie.2024.3D.TAB.1080p.mkv", "ftb", "TB_FULL", "TB", "token TAB (ambiguous half/full; content 1920x2160 => full by aspect)")]
for fn, k, lay, st, why in TOK:
    add("3d_token_" + fn.split(".3D.")[1].rsplit(".1080p", 1)[0].lower().replace("-", ""), "Filename token: " + fn, "3d/" + fn, "3d", layout=lay, stereo=st, source="filename",
        notes="Hardlink of the %s nometa file; only the name tells the layout (%s)." % (k, why))
add("3d_mvhevc_1080p", "MV-HEVC 1080p labelled (Apple encoder)", "3d/mvhevc_1080p_labelled.mov", "3d-mvhevc", layout="MV_HEVC", stereo="MULTIVIEW", source="metadata",
    notes="Made by make_mvhevc.swift from the FSBS source (VideoToolbox, 2 layers, hero eye left, baseline 63.5 mm, HFOV 90). 2D fallback = left view (blue 'LEFT EYE').")
add("3d_mvhevc_fate", "MV-HEVC FFmpeg FATE multiview.mov", "ext/fate_hevc_multiview.mov", "3d-mvhevc", layout="MV_HEVC", stereo="MULTIVIEW", source="metadata", origin="download",
    notes="Tiny real MV-HEVC sample (146 KB). Reference for rewriter bit-exactness (P4.1).")
add("3d_mvhevc_fate_annexb", "FATE frame-packing-multiview.hevc (raw)", "ext/fate_hevc_frame-packing-multiview.hevc", "3d-mvhevc", layout="MV_HEVC", stereo="MULTIVIEW", source="metadata", origin="download",
    notes="Raw Annex B HEVC elementary stream with multiview/frame-packing SEI; rewriter unit-test input.")

# ---- 3D MVC (downloads) ----
for n, note in (("MVCNV-2", "two-view, small"), ("MVCNV-3", "two-view, small"), ("MVCDS-4", "two-view, small"), ("MVCSPS-1", "SPS handling"), ("MVCICT-1", "inter-view prediction"), ("MVCRP_3", "reference picture handling"), ("MVCNV1", "3.2 MB")):
    add("mvc_itu_" + n.lower().replace("-", "_"), "ITU-T H.264.1 conformance " + n, "ext/mvc/%s.264" % n, "3d-mvc", layout="MVC", stereo="MULTIVIEW", source="metadata", audio="NONE", origin="download",
        notes="Annex B elementary stream, NAL 20 present. " + note + ". Not playable by name: tests the rewriter / probes (P4).")
add("mvc_ssif_small", "FFmpeg small-00000.ssif (MVC)", "ext/ffmpeg_3D_small-00000.ssif", "3d-mvc", layout="MVC", stereo="MULTIVIEW", source="metadata", origin="download", notes="10 MB cut of a Blu-ray 3D SSIF.")
add("mvc_mts_999", "FFmpeg 999.MTS (3D)", "ext/ffmpeg_3D_999.MTS", "3d-mvc", layout="MVC", stereo="MULTIVIEW", source="metadata", origin="download", notes="5 MB; see SOURCES.md verification column for the NAL scan result.")
add("mvc_trailer_mts", "FFmpeg Trailer 3D_MVC.mts", "ext/ffmpeg_Trailer_3D_MVC.mts", "3d-mvc", layout="MVC", stereo="MULTIVIEW", source="metadata", origin="download", notes="445 MB MVC M2TS (PIDs 0x1011/0x1012 style) - key MVC test, downloaded once, not generated.")
add("mvc_trailer_mkv", "MVC 1080p24 in MKV (mkvmerge, 40 s)", "3d/mvc_trailer_40s.mkv", "3d-mvc", layout="MVC", stereo="MULTIVIEW", source="metadata", notes="P4.3: mkvmerge -o 3d/mvc_trailer_40s.mkv --split parts:00:00:00-00:00:40 ext/ffmpeg_Trailer_3D_MVC.mts (mkvmerge 104). One V_MPEG4/ISO/AVC track (CodecPrivate SPS + 2 PPS) with NAL 15 / 20 in the blocks like MakeMKV, but mkvmerge framing: each block = second view of the previous picture + base view of this one (ARCHITECTURE-render-mvstereo.md MV2). AC-3 5.1. ~190 MB, 37 Mbps.")
add("3d_sisvel_tile", "Sisvel 3D tile-format TS", "ext/ffmpeg_3D_Sisvel3DTile.ts", "3d", layout="MONO", stereo="MONO", source="default", origin="download", notes="Sisvel tile frame-compatible 3D (unsupported layout; must play as 2D).")
add("3d_lg_cinema", "LG Cinema 3D World demo (M2TS)", "ext/ffmpeg_3D_lg_cinema_3d_world_2-DWEU.m2ts", "3d", layout="MONO", stereo="MONO", source="default", origin="download", truth={"layout": "SBS_HALF", "stereo": "LR"}, notes="Real HSBS content (1920x1080 H.264 + AC3, no NAL 20, no metadata): perceptual 3D check; needs manual override or a filename token copy. Demo content of unclear licence: local testing only.")

# ---- VR ----
V = [  # id, title, base, proj, packing layout, stereo, meta kinds, note
    ("erp360_mono", "ERP 360 mono", "vr/erp360_mono_3840x1920", "ERP_360", "MONO", "MONO", ["mkv", "mp4"]),
    ("erp360_tb", "ERP 360 stereo TB", "vr/erp360_tb_2880x2880", "ERP_360", "TB_FULL", "TB", ["mkv", "mp4"]),
    ("erp180_sbs", "ERP 180 (VR180) stereo SBS", "vr/erp180_sbs_3840x1920", "ERP_180", "SBS_FULL", "LR", ["mkv", "mp4"]),
    ("heq180_mono", "HEQ 180 mono (half-equirect)", "vr/heq180_mono_1920x1920", "HEQ_180", "MONO", "MONO", ["mkv", "mp4"]),
    ("cubemap3x2", "Cubemap 3x2 mono", "vr/cubemap3x2_mono_3072x2048", "CUBEMAP_3X2", "MONO", "MONO", ["mkv"]),
    ("eac", "EAC mono (YouTube 3x2)", "vr/eac_mono_3072x2048", "EAC", "MONO", "MONO", []),
    ("fisheye180", "Fisheye 180 SBS", "vr/fisheye180_sbs_3840x1920", "FISHEYE_180", "SBS_FULL", "LR", []),
    ("fisheye190", "Fisheye 190 SBS", "vr/fisheye190_sbs_3840x1920", "FISHEYE_190", "SBS_FULL", "LR", []),
    ("fisheye200", "Fisheye 200 SBS", "vr/fisheye200_sbs_3840x1920", "FISHEYE_200", "SBS_FULL", "LR", []),
]
PLAINVR = {"erp360_mono": "clip11_3840x1920", "erp360_tb": "clip12_2880x2880", "erp180_sbs": "clip13_3840x1920", "heq180_mono": "clip14_1920x1920",
           "cubemap3x2": "clip15_3072x2048", "eac": "clip16_3072x2048", "fisheye180": "clip17_3840x1920", "fisheye190": "clip18_3840x1920", "fisheye200": "clip19_3840x1920"}
note_vr = "Labelled cubemap (FRONT/BACK/LEFT/RIGHT/UP/DOWN, 15-degree yaw/pitch grid, yaw + is LEFT) via v360; HUD clocks every 90 degrees; orbiting ball. Stereo: blue left/orange right tint, ball +/-8 px."
for id, title, base, proj, lay, st, metas in V:
    add("vr_%s_nometa" % id, neutral(PLAINVR[id]), "vr/" + PLAINVR[id] + "_nometa.mkv", "vr", layout="MONO", projection="FLAT", stereo="MONO", source="default",
        truth={"layout": lay, "projection": proj, "stereo": st}, notes="Bare MKV: detection falls back to 2D (or an aspect heuristic); manual override must work. " + note_vr)
    if "mkv" in metas:
        add("vr_%s_meta_mkv" % id, "%s (MKV Projection/StereoMode)" % title, base + "_meta.mkv", "vr", layout=lay, projection=proj, stereo=st, source="metadata",
            notes="Matroska Projection element (type %s%s)%s. %s" % ("2 cubemap" if "cube" in id else "1 equirect", ", 180 bounds in ProjectionPrivate" if proj in ("ERP_180", "HEQ_180") else "", ", StereoMode set" if st != "MONO" else "", note_vr))
    if "mp4" in metas:
        add("vr_%s_meta_mp4" % id, "%s (MP4 sv3d/st3d)" % title, base + "_meta.mp4", "vr", layout=lay, projection=proj, stereo=st, source="metadata",
            notes="ISO sv3d (equi%s) %s injected with google/spatial-media. %s" % (" + VR180 bounds" if proj in ("ERP_180", "HEQ_180") else "", "+ st3d" if st != "MONO" else "", note_vr))
for id, title, base, proj, lay, st in (("erp360_mono", "ERP 360 mono", "vr/erp360_mono_3840x1920", "ERP_360", "MONO", "MONO"), ("erp180_sbs", "ERP 180 (VR180) stereo SBS", "vr/erp180_sbs_3840x1920", "ERP_180", "SBS_FULL", "LR")):
    add("vr_%s_nometa_mp4" % id, neutral(PLAINVR[id]).replace(" (no", " MP4 (no"), "vr/" + PLAINVR[id] + "_nometa.mp4", "vr", layout="MONO", projection="FLAT", stereo="MONO", source="default",
        truth={"layout": lay, "projection": proj, "stereo": st}, notes="Same video as the meta MP4 but without sv3d/st3d: detection falls back to 2D; manual override must work. " + note_vr)
for fn, base, proj, lay, st in (("Movie.2024.360.mkv", "erp360_mono", "ERP_360", "MONO", "MONO"), ("Movie.2024.360.3D.TB.mkv", "erp360_tb", "ERP_360", "TB_FULL", "TB"),
                                ("Movie.2024.VR180.3D.SBS.mkv", "erp180_sbs", "ERP_180", "SBS_FULL", "LR"), ("Movie.2024.VR180.HEQ.mkv", "heq180_mono", "HEQ_180", "MONO", "MONO"),
                                ("Movie.2024.360.CUBEMAP.mkv", "cubemap3x2", "CUBEMAP_3X2", "MONO", "MONO"), ("Movie.2024.360.EAC.mkv", "eac", "EAC", "MONO", "MONO"),
                                ("Movie.2024.FISHEYE180.3D.SBS.mkv", "fisheye180", "FISHEYE_180", "SBS_FULL", "LR"), ("Movie.2024.FISHEYE190.3D.SBS.mkv", "fisheye190", "FISHEYE_190", "SBS_FULL", "LR"),
                                ("Movie.2024.MKX200.3D.SBS.mkv", "fisheye200", "FISHEYE_200", "SBS_FULL", "LR")):
    add("vr_token_" + fn[len("Movie.2024."):-4].lower().replace(".", "_"), "Filename token: " + fn, "vr/" + fn, "vr", layout=lay, projection=proj, stereo=st, source="filename",
        notes="Hardlink of vr_%s_nometa; only the file name carries the format." % base)
add("vr_cubemap_atlas", "Labelled faces atlas (PNG, reference)", "vr/labelled_faces_atlas.png", "vr-ref", notes="Source atlas: face order r,l,u,d,f,b (v360 c3x2). Not playable video.", audio="NONE")

# ---- Spatial audio ----
AM = "First-order ambisonic AmbiX (ACN W,Y,Z,X; SN3D) 1 kHz beeps every 0.5 s; source jumps FRONT 0-6 s, LEFT 6-12, BACK 12-18, RIGHT 18-24, UP 24-30; on-screen text + red marker show the true direction. With head tracking the sound must stay world-fixed."
add("ambi_aac_meta", "360 ERP + FOA AmbiX AAC (sv3d + SA3D)", "audio/ambi_foa_erp360_aac.mp4", "spatial-audio", projection="ERP_360", audio="FOA_AMBIX", source="metadata", notes=AM + " AAC 4.0 4ch.")
add("ambi_aac_nometa", "Audio clip A1 (no metadata)", "audio/ambi_foa_erp360_aac_nometa.mp4", "spatial-audio", projection="FLAT", audio="MULTICH_4", source="default", truth={"projection": "ERP_360", "audio": "FOA_AMBIX"}, notes="Same without sv3d/SA3D: must play as 2D with 4-channel downmix; manual override must work. " + AM)
add("ambi_opus_meta", "360 ERP + FOA Opus 4ch (sv3d + SA3D if tagging worked)", "audio/ambi_foa_erp360_opus.mp4", "spatial-audio", projection="ERP_360", audio="FOA_AMBIX", source="metadata", notes=AM + " Opus mapping family 255 in MP4; SA3D tagging may be absent, see README.")
add("ambi_opus_nometa", "Audio clip A2 (no metadata)", "audio/ambi_foa_erp360_opus_nometa.mp4", "spatial-audio", projection="FLAT", audio="MULTICH_4", source="default", truth={"projection": "ERP_360", "audio": "FOA_AMBIX"}, notes=AM)
add("ambi_hl_meta", "360 ERP + FOA + head-locked stereo (SA3D, 6ch Opus)", "audio/ambi_foa_headlocked_erp360_opus.mp4", "spatial-audio", projection="ERP_360", audio="FOA_AMBIX_HEADLOCKED", source="metadata", notes=AM + " Channels 5-6 = head-locked stereo (440 Hz left / 660 Hz right, quiet): must NOT rotate with the head.")
add("ambi_hl_nometa", "Audio clip A3 (no metadata)", "audio/ambi_foa_headlocked_erp360_opus_nometa.mp4", "spatial-audio", projection="FLAT", audio="MULTICH_6", source="default", truth={"projection": "ERP_360", "audio": "FOA_AMBIX_HEADLOCKED"}, notes=AM)

# ---- Subtitles ----
add("sub_ext_srt", "External SRT (sidecar) on 2D 1080p", "subs/sub_ext_srt.mp4", "subtitles", notes="Sidecars sub_ext_srt.en.srt / .de.srt (cue 3 uses {\\an8} top; italics/bold/colour; unicode; long line). Hardlink of the 2D reference.", sidecars=["subs/sub_ext_srt.en.srt", "subs/sub_ext_srt.de.srt"])
add("sub_srt_file", "SRT file only", "subs/sub_ext_srt.en.srt", "subtitles", audio="NONE", notes="Sidecar file served for external-subtitle loading tests.")
add("sub_ass_embedded", "Embedded ASS (styled + positioned)", "subs/sub_ass_embedded.mkv", "subtitles", notes="Styles Default/Top/Box/Italic, \\an7\\pos(100,200) green, \\move, \\fad, second layer top-right.")
add("sub_pgs_embedded", "Embedded PGS bitmap", "subs/sub_pgs_embedded.mkv", "subtitles", notes="Hand-built PGS (.sup, 1920x1080): cues bottom, TOP (y=120), two-line, bottom. Bitmap placement must be preserved.")
add("sub_multi_embedded", "Embedded ASS + SRT en + SRT de(forced) + PGS", "subs/sub_multi_embedded.mkv", "subtitles", notes="Track-selection test: ASS default, SRT en, SRT de forced flag, PGS. Names/languages set.")
add("sub_ass_file", "ASS file only", "subs/styled.ass", "subtitles", audio="NONE", notes="Sidecar ASS.")

doc = {"version": 1, "description": "NuvioXR test media catalog. expect = what detection should report; truth (optional) = what the file really is when expect is a fallback.", "items": items}
json.dump(doc, open(OUT, "w"), indent=1, ensure_ascii=False)
print("wrote %s: %d items" % (OUT, len(items)), file=sys.stderr)
if "--table" in sys.argv:
    print("| Group | Id | File | Expected detection | Source |\n|---|---|---|---|---|")
    for it in items:
        e = it["expect"]
        det = "%s / %s / %s%s%s" % (e["layout"], e["projection"], e["audio"] if e["audio"] not in ("STEREO", "NONE") else "-", " / " + e["hdr"] if e["hdr"] != "SDR" else "", " (%s)" % e["source"])
        if it.get("truth"):
            det += "; truth " + ",".join(it["truth"].values())
        print("| %s | `%s` | `%s` | %s | %s |" % (it["group"], it["id"], it["path"], det.replace("/ - ", "").replace(" - ", " "), it["origin"]))
