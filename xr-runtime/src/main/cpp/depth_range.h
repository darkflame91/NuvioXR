// P3.6 (D108, D123) "3D depth strength": flattens the depth of a film with its own two views, or spreads its layers. Above 1 the
// film's layers also come nearer as a whole (Kotlin DepthRange.frameShiftM); that is in their poses, not here.
//
// One eye's picture stays exactly as it is (the reference). The other one is warped sideways so that every point gets the
// parallax of com.nuvio.xr.runtime.math.DepthRange.map. For that the parallax of the CURRENT picture pair is measured on the
// GPU, right before the copy that shows it, so depth never lags behind the picture:
//   1. Capture: a 480 px wide picture per eye; local contrast and gradients of it (robust against small brightness
//      differences between the views).
//   2. Volume: at 240 px, the difference between the views for 32 shifts of one pixel (-6.7 % to +6.2 % of the width).
//   3. Aggregate: smoothed along the picture's own edges, then over coarser and coarser levels: flat areas follow their
//      surroundings.
//   4. Pick: the best shift for both views (sub-pixel) and how clearly it wins; doubtful or half-hidden points take the
//      value of the background next to them.
//   5. Refine to 480 px along the edges of the picture; steady over time.
//   6. Shift: the wanted parallax minus the present one, turned round (for each output point its source), nearest objects first.
// Where nothing matches the shift goes to 0: the original picture.
//
// Render thread only. No OpenXR and no Android here, so xr-scripts/depthpreview runs the same code on the Mac.
#pragma once

#include <GLES3/gl3.h>

#include <cstdint>

namespace nuvioxr {

// QuadDesc::range* / Kotlin DepthRange.
struct DepthRangeParams {
    float gain = 1.0f;       // 0 flat .. 1 as filmed .. 2 (infinity stays, the rest twice as far from it)
    float farShare = 0.0f;   // parallax of infinity, share of the width
    float nearLimit = 0.0f;  // share of the way from the frame to the viewer where the gain above 1 has faded to half
    bool operator==(const DepthRangeParams& o) const {
        return gain == o.gain && farShare == o.farShare && nearLimit == o.nearLimit;
    }
};

class DepthRangeRenderer {
public:
    // Builds one shader program per call, so that the first use costs no visible pause: call it once per frame until ready() or
    // failed() (no half-float render targets, a shader error: the film then stays as filmed).
    void InitStep();
    void Destroy();
    bool ready() const { return ready_; }
    bool failed() const { return failed_; }

    // The picture of the viewer's eye (0 left, 1 right). external: a GL_TEXTURE_EXTERNAL_OES with its texture transform, else a
    // linear-light GL_TEXTURE_2D. srcRect: the eye's region (u0, v0, uScale, vScale). srcWidth x srcHeight: its pixels.
    // aspect: of the picture as shown (sets the small picture's height).
    void Capture(int eye, bool external, GLuint texture, const float transform[16], const float srcRect[4], int32_t srcWidth,
                 int32_t srcHeight, float aspect);
    // Steps 2 to 5 for the two captured pictures, for warping `eye`.
    void Measure(int eye);
    // Step 6. The result is shift().
    void MakeShift(const DepthRangeParams& params);
    // GL_R16F, linear, clamped: add its value to the picture's x (0..1) to find the source of an output point.
    GLuint shift() const { return shift_; }
    bool measured() const { return measured_; }
    // Forgets the past pictures (another film). Not needed for a cut or a seek: those are found by themselves.
    void Reset() { measured_ = false; }

    // GPU time of all passes for one picture, taken from one picture in kTimedEvery (GL_EXT_disjoint_timer_query); < 0 = unknown.
    // Begin / End enclose the work of one eye (Capture .. MakeShift), at most one pair in flight.
    void BeginTimer();
    void EndTimer();
    float gpuMs() const { return gpuMs_; }

    GLuint parallaxForTest() const { return parallax_[current_]; }
    int32_t width() const { return width_; }
    int32_t height() const { return height_; }

    static constexpr int32_t kWidth = 480;
    static constexpr int kTimedEvery = 48;
    static constexpr int kPlanes = 32;
    static constexpr int kFirstPlane = -16;  // in pixels of the 240 px picture

private:
    struct Pass {
        GLuint program = 0;
        GLint a = -1, b = -1;  // uniforms uA, uB (vec4)
        GLint transform = -1;
    };
    bool Build(Pass& pass, const char* name, const char* fragment, const char* defines, const char* vertex);
    bool Allocate(int32_t height);
    void FreeTextures();
    GLuint Texture(GLenum format, int32_t w, int32_t h, int levels, bool linear);
    void Target(const GLuint* textures, int count, int32_t w, int32_t h);
    void Bind(int unit, GLuint texture, GLenum target = GL_TEXTURE_2D);
    void Draw(const Pass& pass, const float* a = nullptr, const float* b = nullptr);

    bool ready_ = false;
    bool failed_ = false;
    int built_ = 0;
    int32_t width_ = 0, height_ = 0;
    Pass captureOes_, capture2d_, feature_, volume_, aggregate_, pick_, clean_, refine_, map_, invert_;
    GLuint framebuffer_ = 0, vao_ = 0;
    GLuint small_[2] = {};  // the pictures
    GLuint features_[2] = {};
    GLuint volumes_[2][8] = {};
    GLuint picked_ = 0, cleaned_ = 0, forward_ = 0, shift_ = 0;
    GLuint parallax_[2] = {};  // now and the picture before
    int current_ = 0;
    int warpedEye_ = 1;
    bool measured_ = false;
    enum class Timer { kIdle, kRunning, kPending };
    Timer timer_ = Timer::kIdle;
    GLuint query_ = 0;
    int untimed_ = 0;
    float gpuMs_ = -1.0f;
};

}  // namespace nuvioxr
