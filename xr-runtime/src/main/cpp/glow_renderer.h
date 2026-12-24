// P7.2 back-glow (D99): its GL work. Capture: the film's smallest mip level -> kGlowGridW x kGlowGridH in linear light ->
// read back without waiting. Draw: the light on the wall (glow_math.h GlowField) -> one layer image. No OpenXR here, so it
// also runs on a computer's GLES (ANGLE) for offline previews.
#pragma once

#include <GLES3/gl3.h>

#include <cstdint>

#include "glow_math.h"

namespace nuvioxr {

class GlowRenderer {
public:
    // Needs the GL context current. linearOutput: the images are sRGB (shaders write linear values).
    bool Init(bool linearOutput);
    void Destroy();
    bool ready() const { return drawProgram_ != 0; }

    // The film image just drawn, with its mips: level is read, (u0, v0, uScale, vScale) is the picture without the layer's
    // transparent border. Skipped while the last read-back is on its way.
    void Capture(GLuint filmImage, float level, const float uv[4]);
    // True when a captured picture has arrived: kGlowGridH rows of RGBA8, sRGB-encoded. Never waits for the GPU.
    bool Poll(uint8_t* rgba);
    // GlowField::Compute's result.
    void SetField(const float* rgba);
    // Fills the image with the glow; level = brightness including the fade.
    void Draw(GLuint image, int32_t width, int32_t height, const GlowPlacement& placement, float level);

private:
    bool linearOutput_ = true;
    GLuint framebuffer_ = 0;
    GLuint captureProgram_ = 0;
    GLuint drawProgram_ = 0;
    GLint captureUv_ = -1;
    GLint captureLevel_ = -1;
    GLint drawPicture_ = -1;
    GLint drawLevel_ = -1;
    GLint drawLinear_ = -1;
    GLuint small_ = 0;
    GLuint field_ = 0;
    GLuint readback_ = 0;
    GLsync fence_ = nullptr;
};

}  // namespace nuvioxr
