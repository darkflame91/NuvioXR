// OpenXR capability collection for the diagnostics report (P0.3): loader, API layers, instance extensions, runtime,
// HMD system properties, view configurations, blend modes, passthrough and (optionally, with a short-lived session
// that is never begun) reference spaces, swapchain formats and display refresh rates.
//
// Creates its own XrInstance. Meta Quest allows only one XrInstance per process, so the caller (XrRuntime) must
// never run this while an immersive session exists. Never throws; on devices without an OpenXR runtime the JSON
// says so (stage "loader"/"extensions" with the failing XrResult).
#pragma once

#include <string>

#include "xr_common.h"

namespace nuvioxr {

// Returns a JSON object (see CollectCapabilitiesJson in xr_capabilities.cpp for the fields; parsed by
// com.nuvio.xr.runtime.diag.OpenXrCapsParser). withSession = also create (and immediately destroy) an XrSession.
std::string CollectCapabilitiesJson(JavaVM* vm, jobject activityOrContext, jobject appContext, bool withSession);

}  // namespace nuvioxr
