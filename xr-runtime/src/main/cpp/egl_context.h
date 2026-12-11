// Minimal EGL display + OpenGL ES 3 context for OpenXR (XR_KHR_opengl_es_enable).
// OpenXR renders into swapchain images; the context only needs a tiny pbuffer surface to be current.
#pragma once

#include "xr_common.h"

namespace nuvioxr {

class EglContext {
public:
    EglContext() = default;
    ~EglContext();
    EglContext(const EglContext&) = delete;
    EglContext& operator=(const EglContext&) = delete;

    // Creates display, config, context and a 16x16 pbuffer, and makes them current on the calling thread.
    bool Create();
    void Destroy();

    EGLDisplay display() const { return display_; }
    EGLConfig config() const { return config_; }
    EGLContext context() const { return context_; }

private:
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
};

}  // namespace nuvioxr
