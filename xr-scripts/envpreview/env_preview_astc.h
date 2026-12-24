// Preview only: decodes one ASTC mip level with macOS ImageIO (desktop OpenGL on the Mac has no ASTC).
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace nuvioxr {
namespace env {

bool PreviewDecodeAstc(const uint8_t* blocks, size_t size, uint32_t block, uint32_t width, uint32_t height,
                       std::vector<uint8_t>& rgba);

}  // namespace env
}  // namespace nuvioxr
