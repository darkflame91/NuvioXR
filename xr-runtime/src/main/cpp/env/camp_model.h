// P7.3: the geometry of the camp scene, drawn by code: every shape is a flat-coloured or softly graded polygon, like a
// vector illustration. Moonlight, shade and mist are baked into the vertex colours; firelight and the screen's light are
// added in the shader. Pure code (no GL). Built once on the loading thread.
#pragma once

#include <cstdint>
#include <vector>

namespace nuvioxr {
namespace env {
namespace camp {

struct Vertex {           // 24 bytes
    float pos[3];
    int8_t normal[3];
    int8_t phase;         // sway phase, 0..127 = one turn
    uint8_t color[4];     // sRGB, moonlight baked in; a = own glow (coals)
    uint8_t albedo[4];    // sRGB surface colour for firelight and screen light; a = sway in units of kSwayMetres / 255
};
constexpr float kSwayMetres = 0.4f;

struct Sprite {           // 28 bytes; four per sprite (clouds: free polygons); additive
    float pos[3];
    float size;           // metres at pos: radius of a light (its Gaussian is 1.0 times as wide, sprite.vert), half size of the glow
    int8_t corner[2];     // -127 or 127
    uint8_t kind;         // SpriteKind
    uint8_t id;           // star or slot number (255 = none)
    uint8_t color[4];     // sRGB; a = brightness
    float phase;
};
enum SpriteKind : uint8_t { kStar = 0, kSpark = 1, kFirefly = 2, kFireGlow = 3, kCloud = 4 };

struct FlameVertex {      // 24 bytes
    float base[3];        // foot of the tongue
    float height, halfWidth;
    uint8_t side;         // 0 left, 255 right
    uint8_t up;           // 0..255 along the height
    uint8_t layer;        // 0 outer .. 2 inner
    uint8_t phase;
};

struct Chunk {            // a part of the index buffer that is drawn or culled as a whole
    uint32_t first = 0, count = 0;
    float center[3] = {0, 0, 0};
    float radius = 0;
};

struct Model {
    std::vector<Vertex> vertices;
    std::vector<uint32_t> indices;
    std::vector<Chunk> chunks;       // near to far
    Chunk cloth;                     // the projection cloth, drawn with its own uniforms
    std::vector<float> lakeVertices; // x, y, z
    std::vector<uint32_t> lakeIndices;
    // The first this many are the water inside the shore line as seen from the seat, where the moon's path may show; the rest lie under the bank.
    uint32_t lakeWaterIndices = 0;
    std::vector<Sprite> sprites;
    std::vector<uint32_t> spriteIndices;
    std::vector<FlameVertex> flames;
    std::vector<uint32_t> flameIndices;
    // What the lake mirrors: per azimuth (texel 0 = -180 degrees) the tangent of the mirrored height of trees / hills.
    static constexpr int kHorizonTexels = 1024;
    std::vector<float> horizon;      // kHorizonTexels * 2
};

Model BuildModel();

}  // namespace camp
}  // namespace env
}  // namespace nuvioxr
