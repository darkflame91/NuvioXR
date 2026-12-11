// One-shot OpenXR availability probe: loader init, instance creation and HMD system lookup, then teardown.
// Never creates a session, so it is safe to run from a 2D activity and on devices without an OpenXR runtime.
#pragma once

#include <string>

#include "xr_common.h"

namespace nuvioxr {

struct ProbeResult {
    XrResult result = XR_SUCCESS;
    std::string stage;  // last stage reached: loader, extensions, instance, system, done
    std::string runtimeName;
    std::string runtimeVersion;
    std::string systemName;
    uint32_t extensionCount = 0;
};

ProbeResult Probe(JavaVM* vm, jobject activityOrContext, jobject appContext);

}  // namespace nuvioxr
