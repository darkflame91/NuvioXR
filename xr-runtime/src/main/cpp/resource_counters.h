// Process-wide counts of the GL and OpenXR objects the runtime creates (P2.1 leak diagnostics). Incremented where an
// object is created, decremented where it is destroyed; a steady scene must show constant values over time
// (XrImmersiveSession.resourceCounts(), soak probe s). Counts cover every session in the process, so an old session
// that is still tearing down on its render thread shows up until its teardown completes.
#pragma once

#include <atomic>
#include <cstdint>

namespace nuvioxr {

struct ResourceCounters {
    std::atomic<int32_t> glTextures{0};      // external (OES) textures we generated
    std::atomic<int32_t> glFramebuffers{0};
    std::atomic<int32_t> glPrograms{0};
    std::atomic<int32_t> glBuffers{0};       // VBOs
    std::atomic<int32_t> glVertexArrays{0};
    std::atomic<int32_t> xrSwapchains{0};    // eye + compositor-layer swapchains
    std::atomic<int32_t> xrSpaces{0};        // reference + action spaces
    std::atomic<int32_t> xrSessions{0};
    std::atomic<int32_t> xrInstances{0};     // session instances (capability probes are not counted)
};

// Order of the values returned to Kotlin (XrImmersiveSession.resourceCounts). Keep in sync with kResourceNames there.
inline ResourceCounters& Resources() {
    static ResourceCounters counters;
    return counters;
}

}  // namespace nuvioxr
