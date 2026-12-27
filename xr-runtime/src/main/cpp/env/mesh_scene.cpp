// Baked mesh scene. Everything static is computed offline by xr-scripts/env_convert.py; at run time a pixel is
//   albedo * (filmMap * (1 - paused) + houseMap * paused + screenMask * screenLight) + emissive [+ reflection of the screen]
// Files in the scene folder:
//   scene.nmesh        geometry, materials, draw batches (layout below; keep in sync with write_nmesh() in the converter)
//   light_film.ntex    light map while the film plays (rgb) and, in alpha, how much light of the screen arrives there
//                      (with screenFloor f > 0: alpha = f + (1 - f) * sqrt(that light), see write_light_maps() in the converter)
//   light_house.ntex   light map with the house lights up
//   *.ntex             albedo textures named in scene.nmesh
// The viewer sits in one fixed place, so the converter already removed what can never be seen, split the rest by
// direction (for the frustum test here) and sorted it by material.
#include "mesh_scene.h"

#include <cmath>
#include <cstring>

#include "env_gl.h"

namespace nuvioxr {
namespace env {

namespace {

struct FileHeader {
    char magic[4];  // "NMSH"
    uint32_t version;
    uint32_t textures, materials, batches, vertices, indices;
    float lightScale[3];  // light map value 1.0 means this much light: film, house, screen mask
    float screenFloor;    // 0: the screen mask is plain alpha
    float lightBias;      // added to the mip level of the light maps; < 0 where they carry the picture itself (D122)
    uint32_t foveation;   // XrFoveationLevelFB this scene wants; 0 = the default
    uint32_t reserved[3];
};
static_assert(sizeof(FileHeader) == 64, "nmesh header");

struct FileTexture {
    char path[60];
    uint32_t repeat;
};
static_assert(sizeof(FileTexture) == 64, "nmesh texture");

enum MaterialFlags : uint32_t {
    kAlphaTest = 1,
    kBlend = 2,
    kDoubleSided = 4,
    kGloss = 8,
};

struct FileMaterial {
    int32_t albedo;  // texture index or -1
    uint32_t flags;
    float color[4];  // linear, multiplies the texture
    float emissiveFilm[3];
    float emissiveHouse[3];
    float reflectance;  // kGloss: at normal incidence, 0..1
    float roughness;    // kGloss: 0 = mirror
    float reserved[2];
};
static_assert(sizeof(FileMaterial) == 64, "nmesh material");

struct FileBatch {
    uint32_t material;
    uint32_t firstIndex;
    uint32_t indexCount;
    uint32_t reserved;
    float center[3];
    float radius;
};
static_assert(sizeof(FileBatch) == 32, "nmesh batch");

struct FileVertex {
    float position[3];
    float uv[2];
    uint16_t lightUv[2];
    int8_t normal[4];
};
static_assert(sizeof(FileVertex) == 28, "nmesh vertex");

const char* kVertex = R"(
layout(location = 0) in vec3 aPosition;
layout(location = 1) in vec2 aUv;
layout(location = 2) in vec2 aLightUv;
layout(location = 3) in vec3 aNormal;
out highp vec2 vUv;
out highp vec2 vLightUv;
#ifdef GLOSS
out highp vec3 vWorld;
out highp vec3 vEye;
out vec3 vNormal;
#endif
void main() {
    vUv = aUv;
    vLightUv = aLightUv;
#ifdef GLOSS
    vWorld = aPosition;
    vEye = ENV_EYE;
    vNormal = aNormal;
#endif
    gl_Position = ENV_VIEW_PROJ * vec4(aPosition, 1.0);
}
)";

const char* kFragment = R"(
in highp vec2 vUv;
in highp vec2 vLightUv;
#ifdef GLOSS
in highp vec3 vWorld;
in highp vec3 vEye;
in vec3 vNormal;
uniform highp vec3 uScreenCenter;
uniform highp vec2 uScreenHalf;
uniform vec3 uScreenColor;
uniform vec2 uGloss;
#endif
uniform sampler2D uAlbedo;
uniform sampler2D uLightFilm;
uniform sampler2D uLightHouse;
uniform vec4 uColor;
uniform vec3 uEmissive;
uniform vec2 uWeights;
uniform vec3 uScreenLight;
uniform vec2 uScreenMask;
uniform float uSharpen;
out vec4 fragColor;
void main() {
    vec4 albedo = texture(uAlbedo, vUv) * uColor;
#ifdef ALPHA_TEST
    if (albedo.a < 0.5) discard;
#endif
    vec4 film = texture(uLightFilm, vLightUv, uSharpen);
    float coded = max(film.a * uScreenMask.x - uScreenMask.y, 0.0);
    float screen = uScreenMask.y > 0.0 ? coded * coded : film.a;
    vec3 light = film.rgb * uWeights.x + screen * uScreenLight;
    if (uWeights.y > 0.0) light += texture(uLightHouse, vLightUv, uSharpen).rgb * uWeights.y;  // not read during a film
    vec3 color = albedo.rgb * light + uEmissive;
#ifdef GLOSS
    // The screen as a glowing rectangle of its mean colour, blurred by roughness and distance.
    highp vec3 toPoint = normalize(vWorld - vEye);
    vec3 normal = normalize(vNormal);
    highp vec3 ray = reflect(toPoint, normal);
    if (ray.z < -0.05) {
        highp float t = (uScreenCenter.z - vWorld.z) / ray.z;
        highp vec2 outside = max(abs(vWorld.xy + ray.xy * t - uScreenCenter.xy) - uScreenHalf, vec2(0.0));
        highp float blur = 0.02 + uGloss.y * t;
        float hit = t > 0.0 ? 1.0 - smoothstep(0.0, 1.0, length(outside) / blur) : 0.0;
        float spread = min(1.0, uScreenHalf.y / blur);
        float grazing = 1.0 - max(dot(-toPoint, normal), 0.0);
        float fresnel = uGloss.x + (1.0 - uGloss.x) * grazing * grazing * grazing * grazing * grazing * (1.0 - uGloss.y);
        color += uScreenColor * (hit * spread * fresnel);
    }
#endif
    fragColor = vec4(EnvDither(color), albedo.a);
}
)";

class MeshScene : public EnvScene {
public:
    bool Load(EnvAssets& assets, const volatile bool& cancelled) override;
    bool Prepare() override;
    void Update(const EnvFrame& frame) override { frame_ = frame; }
    void Draw(const EnvViews& views) override;
    void Destroy() override;
    size_t GpuBytes() const override { return bytes_; }
    int Foveation() const override { return foveation_; }
    uint32_t LastTriangles() const override { return triangles_; }

private:
    struct Variant {
        EnvProgram program;
        GLint color = -1, emissive = -1, weights = -1, screenLight = -1, screenMask = -1, sharpen = -1;
        GLint screenCenter = -1, screenHalf = -1, screenColor = -1, gloss = -1;
    };
    static constexpr int kVariants = 4;  // bit 0: alpha test, bit 1: gloss
    static int VariantOf(uint32_t flags) { return (flags & kAlphaTest ? 1 : 0) | (flags & kGloss ? 2 : 0); }
    bool BuildVariant(int index);

    Variant variants_[kVariants];
    std::vector<GLuint> textures_;
    std::vector<FileMaterial> materials_;
    std::vector<FileBatch> batches_;
    GLuint white_ = 0, lightFilm_ = 0, lightHouse_ = 0;
    GLuint vertexBuffer_ = 0, indexBuffer_ = 0, vertexArray_ = 0;
    float lightScale_[3] = {1, 1, 1};
    float screenFloor_ = 0;
    float lightBias_ = 0;
    int foveation_ = 0;
    size_t bytes_ = 0;
    uint32_t triangles_ = 0;
    EnvFrame frame_;
};

bool MeshScene::BuildVariant(int index) {
    Variant& v = variants_[index];
    if (v.program) return true;
    std::string defines;
    if (index & 1) defines += "#define ALPHA_TEST 1\n";
    if (index & 2) defines += "#define GLOSS 1\n";
    v.program = BuildEnvProgram("mesh", kVertex, kFragment, defines.c_str());
    if (!v.program) return false;
    const GLuint id = v.program.id;
    v.color = glGetUniformLocation(id, "uColor");
    v.emissive = glGetUniformLocation(id, "uEmissive");
    v.weights = glGetUniformLocation(id, "uWeights");
    v.screenLight = glGetUniformLocation(id, "uScreenLight");
    v.screenMask = glGetUniformLocation(id, "uScreenMask");
    v.sharpen = glGetUniformLocation(id, "uSharpen");
    v.screenCenter = glGetUniformLocation(id, "uScreenCenter");
    v.screenHalf = glGetUniformLocation(id, "uScreenHalf");
    v.screenColor = glGetUniformLocation(id, "uScreenColor");
    v.gloss = glGetUniformLocation(id, "uGloss");
    glUseProgram(id);
    glUniform1i(glGetUniformLocation(id, "uAlbedo"), 0);
    glUniform1i(glGetUniformLocation(id, "uLightFilm"), 1);
    glUniform1i(glGetUniformLocation(id, "uLightHouse"), 2);
    glUseProgram(0);
    return true;
}

bool MeshScene::Load(EnvAssets& assets, const volatile bool& cancelled) {
    std::vector<uint8_t> file;
    FileHeader header{};
    if (!assets.Read("scene.nmesh", file) || file.size() < sizeof(header)) {
        EnvLog("env: scene.nmesh missing");
        return false;
    }
    memcpy(&header, file.data(), sizeof(header));
    const uint64_t expected = sizeof(header) + uint64_t{header.textures} * sizeof(FileTexture) +
                              uint64_t{header.materials} * sizeof(FileMaterial) +
                              uint64_t{header.batches} * sizeof(FileBatch) +
                              uint64_t{header.vertices} * sizeof(FileVertex) + uint64_t{header.indices} * 4;
    if (memcmp(header.magic, "NMSH", 4) != 0 || header.version != 1 || expected != file.size()) {
        EnvLog("env: scene.nmesh is damaged or of another version (%u)", header.version);
        return false;
    }
    memcpy(lightScale_, header.lightScale, sizeof(lightScale_));
    screenFloor_ = header.screenFloor >= 0 && header.screenFloor < 0.9f ? header.screenFloor : 0.0f;
    lightBias_ = header.lightBias >= -2 && header.lightBias <= 0 ? header.lightBias : 0.0f;
    foveation_ = header.foveation <= 3 ? static_cast<int>(header.foveation) : 0;
    size_t offset = sizeof(header);
    std::vector<FileTexture> textureTable(header.textures);
    const auto take = [&](void* out, size_t size) {
        if (size > 0) memcpy(out, file.data() + offset, size);
        offset += size;
    };
    take(textureTable.data(), textureTable.size() * sizeof(FileTexture));
    materials_.resize(header.materials);
    take(materials_.data(), materials_.size() * sizeof(FileMaterial));
    batches_.resize(header.batches);
    take(batches_.data(), batches_.size() * sizeof(FileBatch));
    for (const FileMaterial& m : materials_) {
        if (m.albedo >= static_cast<int32_t>(header.textures)) {
            EnvLog("env: scene.nmesh names an unknown texture");
            return false;
        }
    }
    for (const FileBatch& b : batches_) {
        if (b.material >= header.materials || uint64_t{b.firstIndex} + b.indexCount > header.indices) {
            EnvLog("env: scene.nmesh has a bad batch");
            return false;
        }
        if (!BuildVariant(VariantOf(materials_[b.material].flags))) return false;
    }
    const size_t vertexBytes = size_t{header.vertices} * sizeof(FileVertex);
    vertexBuffer_ = CreateEnvBuffer(GL_ARRAY_BUFFER, file.data() + offset, vertexBytes, GL_STATIC_DRAW, &bytes_);
    offset += vertexBytes;
    for (size_t i = 0; i < header.indices; ++i) {
        uint32_t index;
        memcpy(&index, file.data() + offset + i * 4, 4);
        if (index >= header.vertices) {
            EnvLog("env: scene.nmesh has a bad index");
            return false;
        }
    }
    indexBuffer_ = CreateEnvBuffer(GL_ELEMENT_ARRAY_BUFFER, file.data() + offset, size_t{header.indices} * 4,
                                   GL_STATIC_DRAW, &bytes_);
    file.clear();
    file.shrink_to_fit();
    if (cancelled) return false;

    const uint8_t whitePixel[4] = {255, 255, 255, 255};
    white_ = CreateEnvTextureRgba8(1, 1, whitePixel, false, GL_REPEAT, false, &bytes_);
    lightFilm_ = LoadEnvTexture(assets, "light_film.ntex", GL_CLAMP_TO_EDGE, &bytes_);
    lightHouse_ = LoadEnvTexture(assets, "light_house.ntex", GL_CLAMP_TO_EDGE, &bytes_);
    if (lightFilm_ == 0 || lightHouse_ == 0) return false;
    for (FileTexture& t : textureTable) {
        if (cancelled) return false;
        t.path[sizeof(t.path) - 1] = 0;
        const GLuint texture = LoadEnvTexture(assets, t.path, t.repeat ? GL_REPEAT : GL_CLAMP_TO_EDGE, &bytes_);
        if (texture == 0) return false;
        textures_.push_back(texture);
    }
    return !cancelled;
}

bool MeshScene::Prepare() {
    glGenVertexArrays(1, &vertexArray_);
    glBindVertexArray(vertexArray_);
    glBindBuffer(GL_ARRAY_BUFFER, vertexBuffer_);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indexBuffer_);
    constexpr GLsizei stride = sizeof(FileVertex);
    const auto at = [](size_t offset) { return reinterpret_cast<const void*>(offset); };
    for (GLuint i = 0; i < 4; ++i) glEnableVertexAttribArray(i);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, stride, at(offsetof(FileVertex, position)));
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, stride, at(offsetof(FileVertex, uv)));
    glVertexAttribPointer(2, 2, GL_UNSIGNED_SHORT, GL_TRUE, stride, at(offsetof(FileVertex, lightUv)));
    glVertexAttribPointer(3, 3, GL_BYTE, GL_TRUE, stride, at(offsetof(FileVertex, normal)));
    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    return true;
}

void MeshScene::Draw(const EnvViews& views) {
    const float house = frame_.paused;
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, lightFilm_);
    glActiveTexture(GL_TEXTURE2);
    glBindTexture(GL_TEXTURE_2D, lightHouse_);
    glActiveTexture(GL_TEXTURE0);
    glBindVertexArray(vertexArray_);
    int variant = -1;
    uint32_t material = UINT32_MAX;
    bool blending = false, culling = true;
    triangles_ = 0;
    for (const FileBatch& b : batches_) {
        if (!SphereInFrustum(views.cullViewProj, b.center, b.radius)) continue;
        const FileMaterial& m = materials_[b.material];
        const int wanted = VariantOf(m.flags);
        const Variant& v = variants_[wanted];
        if (wanted != variant) {
            variant = wanted;
            material = UINT32_MAX;
            UseEnvProgram(v.program, views);
            glUniform2f(v.weights, lightScale_[0] * (1 - house), lightScale_[1] * house);
            glUniform3f(v.screenLight, frame_.screenLight[0] * lightScale_[2], frame_.screenLight[1] * lightScale_[2],
                        frame_.screenLight[2] * lightScale_[2]);
            glUniform2f(v.screenMask, 1 / (1 - screenFloor_), screenFloor_ / (1 - screenFloor_));
            glUniform1f(v.sharpen, lightBias_);
            if (v.gloss >= 0) {
                glUniform3fv(v.screenCenter, 1, frame_.screen.center);
                glUniform2f(v.screenHalf, frame_.screen.width / 2, frame_.screen.height / 2);
                glUniform3fv(v.screenColor, 1, frame_.screenLight);
            }
        }
        if (b.material != material) {
            material = b.material;
            glBindTexture(GL_TEXTURE_2D, m.albedo >= 0 ? textures_[static_cast<size_t>(m.albedo)] : white_);
            glUniform4fv(v.color, 1, m.color);
            float emissive[3];
            for (int c = 0; c < 3; ++c) emissive[c] = m.emissiveFilm[c] + (m.emissiveHouse[c] - m.emissiveFilm[c]) * house;
            glUniform3fv(v.emissive, 1, emissive);
            if (v.gloss >= 0) glUniform2f(v.gloss, m.reflectance, m.roughness);
            const bool blend = (m.flags & kBlend) != 0;
            if (blend != blending) {
                blending = blend;
                if (blend) {
                    glEnable(GL_BLEND);
                    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                } else {
                    glDisable(GL_BLEND);
                }
                glDepthMask(blend ? GL_FALSE : GL_TRUE);
            }
            const bool cull = (m.flags & kDoubleSided) == 0;
            if (cull != culling) {
                culling = cull;
                if (cull) glEnable(GL_CULL_FACE);
                else glDisable(GL_CULL_FACE);
            }
        }
        glDrawElements(GL_TRIANGLES, static_cast<GLsizei>(b.indexCount), GL_UNSIGNED_INT,
                       reinterpret_cast<const void*>(size_t{b.firstIndex} * 4));
        triangles_ += b.indexCount / 3;
    }
    if (blending) {
        glDisable(GL_BLEND);
        glDepthMask(GL_TRUE);
    }
    if (!culling) glEnable(GL_CULL_FACE);
    glBindVertexArray(0);
    glUseProgram(0);
    for (GLenum unit : {GL_TEXTURE2, GL_TEXTURE1, GL_TEXTURE0}) {
        glActiveTexture(unit);
        glBindTexture(GL_TEXTURE_2D, 0);
    }
}

void MeshScene::Destroy() {
    for (Variant& v : variants_) DeleteEnvProgram(v.program);
    if (!textures_.empty()) glDeleteTextures(static_cast<GLsizei>(textures_.size()), textures_.data());
    textures_.clear();
    for (GLuint* t : {&white_, &lightFilm_, &lightHouse_}) {
        if (*t != 0) glDeleteTextures(1, t);
        *t = 0;
    }
    for (GLuint* b : {&vertexBuffer_, &indexBuffer_}) {
        if (*b != 0) glDeleteBuffers(1, b);
        *b = 0;
    }
    if (vertexArray_ != 0) glDeleteVertexArrays(1, &vertexArray_);
    vertexArray_ = 0;
    bytes_ = 0;
}

}  // namespace

std::unique_ptr<EnvScene> CreateMeshScene() { return std::make_unique<MeshScene>(); }

}  // namespace env
}  // namespace nuvioxr
