#include "egl_context.h"

namespace nuvioxr {

EglContext::~EglContext() { Destroy(); }

bool EglContext::Create() {
    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display_ == EGL_NO_DISPLAY) {
        XR_LOGE("eglGetDisplay failed");
        return false;
    }
    EGLint major = 0, minor = 0;
    if (!eglInitialize(display_, &major, &minor)) {
        XR_LOGE("eglInitialize failed: 0x%x", eglGetError());
        display_ = EGL_NO_DISPLAY;
        return false;
    }

    // Plain RGBA8 ES3 config. No depth: the skeleton only clears; swapchains carry their own formats anyway.
    const EGLint configAttribs[] = {
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_NONE};
    EGLint numConfigs = 0;
    if (!eglChooseConfig(display_, configAttribs, &config_, 1, &numConfigs) || numConfigs < 1) {
        XR_LOGE("eglChooseConfig found no ES3 RGBA8 config: 0x%x", eglGetError());
        Destroy();
        return false;
    }

    const EGLint contextAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, contextAttribs);
    if (context_ == EGL_NO_CONTEXT) {
        XR_LOGE("eglCreateContext failed: 0x%x", eglGetError());
        Destroy();
        return false;
    }

    const EGLint surfaceAttribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    surface_ = eglCreatePbufferSurface(display_, config_, surfaceAttribs);
    if (surface_ == EGL_NO_SURFACE) {
        XR_LOGE("eglCreatePbufferSurface failed: 0x%x", eglGetError());
        Destroy();
        return false;
    }
    if (!eglMakeCurrent(display_, surface_, surface_, context_)) {
        XR_LOGE("eglMakeCurrent failed: 0x%x", eglGetError());
        Destroy();
        return false;
    }
    XR_LOGI("EGL %d.%d, GL_VERSION=%s, GL_RENDERER=%s", major, minor,
            reinterpret_cast<const char*>(glGetString(GL_VERSION)),
            reinterpret_cast<const char*>(glGetString(GL_RENDERER)));
    return true;
}

void EglContext::Destroy() {
    if (display_ == EGL_NO_DISPLAY) return;
    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
    if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
    // No eglTerminate: the default display is shared with the rest of the process (HWUI, video renderers).
    surface_ = EGL_NO_SURFACE;
    context_ = EGL_NO_CONTEXT;
    config_ = nullptr;
    display_ = EGL_NO_DISPLAY;
}

}  // namespace nuvioxr
