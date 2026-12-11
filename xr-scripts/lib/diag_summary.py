#!/usr/bin/env python3
"""Print a compact summary of a NuvioXR capability report (xr-diag/capabilities-*.json, schema nuvioxr.capabilities).
Usage: diag_summary.py <report.json>. Stdlib only. Used by `xr-scripts/device.sh diag`."""
import json
import sys


def fps(v):
    if v is None:
        return "-"
    return "%g" % round(float(v), 1)


def main():
    r = json.load(open(sys.argv[1], encoding="utf-8"))
    d = r.get("device") or {}
    print("device: %s %s, Android %s (SDK %s), SoC %s %s" % (
        d.get("manufacturer"), d.get("model"), d.get("androidRelease"), d.get("sdkInt"),
        d.get("socManufacturer"), d.get("socModel")))
    x = r.get("openxr") or {}
    print("openxr: %s - %s" % (x.get("status"), x.get("statusDetail")))
    if x.get("runtimeName"):
        sysinfo = x.get("system") or {}
        print("  runtime %s %s (api %s), system %s, %s instance extensions" % (
            x.get("runtimeName"), x.get("runtimeVersion"), x.get("instanceApiVersion"), sysinfo.get("name"),
            x.get("instanceExtensionCount")))
        print("  notable: %s" % ", ".join(x.get("notableExtensions") or []))
        for vc in x.get("viewConfigurations") or []:
            v = (vc.get("views") or [{}])[0]
            print("  %s: %d views, recommended %sx%s, blend %s" % (
                vc.get("type"), len(vc.get("views") or []), v.get("recommendedWidth"), v.get("recommendedHeight"),
                "/".join(vc.get("blendModes") or [])))
        pt = x.get("passthrough") or {}
        if pt.get("fbExtensionVersion"):
            print("  passthrough: XR_FB_passthrough v%s, supported=%s %s; other blend modes: %s" % (
                pt.get("fbExtensionVersion"), pt.get("supportsPassthrough"), pt.get("capabilities") or "",
                pt.get("blendModes") or "none"))
        else:
            print("  passthrough: XR_FB_passthrough not offered; other blend modes: %s" % (pt.get("blendModes") or "none"))
        s = x.get("session")
        if s:
            print("  session created=%s %s; %d swapchain formats; refresh rates %s (current %s)" % (
                s.get("created"), s.get("xrResultName"), len(s.get("swapchainFormats") or []),
                ", ".join(fps(v) for v in s.get("displayRefreshRates") or []) or "-",
                fps(s.get("currentDisplayRefreshRate"))))
        elif x.get("sessionSkipped"):
            print("  session skipped: %s" % x["sessionSkipped"])
    codecs = r.get("codecs") or {}
    print("decoders: %s total; multiview types: %s" % (
        codecs.get("decoderCount"), ", ".join(codecs.get("multiviewTypes") or []) or "none"))
    for mime, lst in (codecs.get("summary") or {}).items():
        if not lst:
            print("  %s: none" % mime)
            continue
        for c in lst:
            if not c.get("hardware") and any(o.get("hardware") for o in lst):
                continue
            print("  %s %s%s: max %s, fps 1080p/4K/8K %s/%s/%s, %s up to %s%s%s" % (
                mime, c.get("name"), "" if c.get("hardware") else " (sw)", c.get("maxSize"), fps(c.get("maxFps1080p")),
                fps(c.get("maxFps4k")), fps(c.get("maxFps8k")), "/".join(c.get("profiles") or []), c.get("maxLevel"),
                (", HDR " + "/".join(c["hdrProfiles"])) if c.get("hdrProfiles") else "",
                ", secure" if c.get("secure") else ""))
    for disp in r.get("displays") or []:
        print("display %s: %sx%s @ %s Hz, rates %s, HDR %s" % (
            disp.get("id"), disp.get("width"), disp.get("height"), fps(disp.get("refreshRate")),
            ", ".join(fps(v) for v in disp.get("supportedRefreshRates") or []),
            "/".join((disp.get("hdr") or {}).get("types") or []) or "none"))
    a = r.get("audio") or {}
    sp = a.get("spatializer") or {}
    print("spatializer: api=%s level=%s available=%s enabled=%s headTracker=%s canSpatialize=%s" % (
        sp.get("apiPresent"), sp.get("immersiveAudioLevel"), sp.get("available"), sp.get("enabled"),
        sp.get("headTrackerAvailable"), sp.get("canSpatialize")))
    for e in r.get("errors") or []:
        print("error in %s: %s" % (e.get("section"), e.get("message")))


main()
