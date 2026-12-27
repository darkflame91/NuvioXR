// P7.3: see camp_scene.h.
#include "camp_scene.h"

#include <array>
#include <cmath>
#include <cstring>
#include <string>

#include "camp_director.h"
#include "camp_layout.h"
#include "camp_model.h"
#include "env_gl.h"

namespace nuvioxr {
namespace env {

namespace {

using namespace camp;

// How much light the picture gives to the meadow and to the cloth around it (the mean colour is 0..1).
constexpr float kFilmOnGrass = 0.9f;
constexpr float kFilmInCloth = 0.09f;
constexpr float kFireStrength = 1.9f;
// The whole night is a little darker while the film plays.
constexpr float kExposurePlaying = 0.46f;
constexpr float kExposurePaused = 1.0f;

const void* Offset(size_t bytes) { return reinterpret_cast<const void*>(bytes); }

class CampScene : public EnvScene {
public:
    CampScene() : director_(0x4E7576696F5852ull) {}  // the same night every time; events depend on time and pauses

    bool Load(EnvAssets& assets, const volatile bool& cancelled) override {
        // Compiling takes the longest: stop between two programs when the user has moved on.
        if (cancelled || !Build(assets, solid_, "solid", false) || cancelled || !Build(assets, sky_, "sky", true) || cancelled ||
            !Build(assets, lake_, "lake", true) || cancelled || !Build(assets, sprite_, "sprite", false) || cancelled ||
            !Build(assets, flame_, "flame", "solid") || cancelled) {
            return false;
        }
        Locate();

        const Model model = BuildModel();
        if (cancelled) return false;
        chunks_ = model.chunks;
        cloth_ = model.cloth;
        lakeCount_ = static_cast<uint32_t>(model.lakeIndices.size());
        lakeWaterCount_ = model.lakeWaterIndices;
        spriteCount_ = static_cast<GLsizei>(model.spriteIndices.size());
        flameCount_ = static_cast<GLsizei>(model.flameIndices.size());
        Fill(kSolid, model.vertices, model.indices);
        Fill(kLake, model.lakeVertices, model.lakeIndices);
        Fill(kSprites, model.sprites, model.spriteIndices);
        Fill(kFlames, model.flames, model.flameIndices);
        const std::vector<float> corners = {-1, -1, -1, 1, -1, -1, -1, 1, -1, 1, 1, -1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 1};
        const std::vector<uint32_t> cube = {0, 1, 3, 0, 3, 2, 4, 6, 7, 4, 7, 5, 0, 2, 6, 0, 6, 4,
                                            1, 5, 7, 1, 7, 3, 2, 3, 7, 2, 7, 6, 0, 4, 5, 0, 5, 1};
        Fill(kSky, corners, cube);

        glGenTextures(1, &horizon_);
        glBindTexture(GL_TEXTURE_2D, horizon_);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RG16F, Model::kHorizonTexels, 1, 0, GL_RG, GL_FLOAT, model.horizon.data());
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glBindTexture(GL_TEXTURE_2D, 0);
        bytes_ += static_cast<size_t>(Model::kHorizonTexels) * 4;
        EnvLog("env camp: %zu triangles, %zu vertices, %zu chunks, %zu KB", model.indices.size() / 3, model.vertices.size(), chunks_.size(),
               bytes_ / 1024);
        return true;
    }

    bool Prepare() override {
        glGenVertexArrays(kMeshes, arrays_);
        Bind(kSolid);
        Attribute(0, 3, GL_FLOAT, false, sizeof(Vertex), offsetof(Vertex, pos));
        Attribute(1, 4, GL_BYTE, true, sizeof(Vertex), offsetof(Vertex, normal));
        Attribute(2, 4, GL_UNSIGNED_BYTE, true, sizeof(Vertex), offsetof(Vertex, color));
        Attribute(3, 4, GL_UNSIGNED_BYTE, true, sizeof(Vertex), offsetof(Vertex, albedo));
        Bind(kLake);
        Attribute(0, 3, GL_FLOAT, false, 12, 0);
        Bind(kSky);
        Attribute(0, 3, GL_FLOAT, false, 12, 0);
        Bind(kSprites);
        Attribute(0, 3, GL_FLOAT, false, sizeof(Sprite), offsetof(Sprite, pos));
        Attribute(1, 1, GL_FLOAT, false, sizeof(Sprite), offsetof(Sprite, size));
        Attribute(2, 2, GL_BYTE, true, sizeof(Sprite), offsetof(Sprite, corner));
        glEnableVertexAttribArray(3);
        glVertexAttribIPointer(3, 2, GL_UNSIGNED_BYTE, sizeof(Sprite), Offset(offsetof(Sprite, kind)));
        Attribute(4, 4, GL_UNSIGNED_BYTE, true, sizeof(Sprite), offsetof(Sprite, color));
        Attribute(5, 1, GL_FLOAT, false, sizeof(Sprite), offsetof(Sprite, phase));
        Bind(kFlames);
        Attribute(0, 3, GL_FLOAT, false, sizeof(FlameVertex), offsetof(FlameVertex, base));
        Attribute(1, 2, GL_FLOAT, false, sizeof(FlameVertex), offsetof(FlameVertex, height));
        Attribute(2, 4, GL_UNSIGNED_BYTE, true, sizeof(FlameVertex), offsetof(FlameVertex, side));
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        return true;
    }

    void Update(const EnvFrame& frame) override {
        frame_ = frame;
        director_.Step(frame.timeS, frame.dtS, frame.paused);
        exposure_ = Mix(kExposurePlaying, kExposurePaused, Clamp01(frame.paused));
        // Swing of trees and grass: only advances during a gust, so the rest of the time everything stands still.
        windTurn_ = std::fmod(windTurn_ + frame.dtS * (0.4f + 1.1f * director_.state().gust), 2.0f * kPi);
    }

    void Draw(const EnvViews& views) override {
        const CampState& s = director_.state();
        triangles_ = 0;
        glDisable(GL_CULL_FACE);  // blades and paper-cut trees have two sides

        UseEnvProgram(solid_, views);
        glUniform1f(uSolid_.exposure, exposure_);
        glUniform1f(uSolid_.ember, s.ember * 1.15f);
        glUniform4f(uSolid_.wind, kSwayMetres * s.gust, 0.0f, 0.35f * kSwayMetres * s.gust, windTurn_);
        glUniform3f(uSolid_.firePos, kFireX, GroundY(kFireX, kFireZ) + 0.18f + 0.25f * s.fire, kFireZ);
        const float fire = kFireStrength * s.fireLight;
        glUniform3f(uSolid_.fireLight, fire, fire * 0.40f, fire * 0.11f);
        const EnvScreen& film = frame_.screen;
        const float on = film.visible ? 1.0f : 0.0f;
        const float width = film.visible ? film.width : kScreenWidth, height = film.visible ? film.height : kScreenHeight;
        const float cx = film.visible ? film.center[0] : 0.0f, cy = film.visible ? film.center[1] : kScreenCenterY;
        glUniform4f(uSolid_.screenRect, cx, cy, width * 0.5f, height * 0.5f);
        glUniform1f(uSolid_.screenZ, kScreenZ);
        const float grass = kFilmOnGrass * on * (width * height) / (kScreenWidth * kScreenHeight);
        glUniform3f(uSolid_.screenLight, frame_.screenLight[0] * grass, frame_.screenLight[1] * grass, frame_.screenLight[2] * grass);
        glUniform3f(uSolid_.clothBleed, 0, 0, 0);
        glBindVertexArray(arrays_[kSolid]);
        // Joins neighbours in the index buffer, so that a turn of the head does not multiply the draw calls.
        uint32_t first = 0, count = 0;
        for (const Chunk& chunk : chunks_) {
            if (!SphereInFrustum(views.cullViewProj, chunk.center, chunk.radius)) continue;
            if (count > 0 && first + count == chunk.first) {
                count += chunk.count;
                continue;
            }
            DrawRange(first, count);
            first = chunk.first;
            count = chunk.count;
        }
        DrawRange(first, count);
        if (SphereInFrustum(views.cullViewProj, cloth_.center, cloth_.radius)) {
            const float cloth = kFilmInCloth * on;
            glUniform3f(uSolid_.clothBleed, frame_.screenLight[0] * cloth, frame_.screenLight[1] * cloth, frame_.screenLight[2] * cloth);
            DrawRange(cloth_.first, cloth_.count);
        }

        const float firePos[3] = {kFireX, kMeadowY + 0.8f, kFireZ};
        const bool fireVisible = SphereInFrustum(views.cullViewProj, firePos, 1.6f);
        if (fireVisible) {
            UseEnvProgram(flame_, views);
            glUniform1f(uFlame_.time, FlickerTime());
            glUniform1f(uFlame_.fire, s.fire);
            DrawMesh(kFlames, flameCount_);
        }

        UseEnvProgram(lake_, views);
        glUniform1f(uLake_.exposure, exposure_);
        glUniform3fv(uLake_.moonDir, 1, moonDir_);
        glUniform1f(uLake_.drift, static_cast<float>(std::fmod(frame_.timeS * 0.045, 20.0 * 3.14159265358979)));
        glUniform2f(uLake_.moonAngles, kMoonAzimuth * kDeg, std::tan(kMoonElevation * kDeg));
        std::array<float, 4 * kRipples> ripples{};
        for (size_t i = 0; i < kRipples; ++i) {
            ripples[i * 4] = s.ripples[i].x;
            ripples[i * 4 + 1] = s.ripples[i].z;
            ripples[i * 4 + 2] = s.ripples[i].age;
            ripples[i * 4 + 3] = s.ripples[i].strength;
        }
        glUniform4fv(uLake_.ripple, kRipples, ripples.data());
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, horizon_);
        glUniform1i(uLake_.horizon, 0);
        glBindVertexArray(arrays_[kLake]);
        glUniform1f(uLake_.path, 1.0f);
        glUniform2f(uLake_.pathEnd, kMoonPathFadeStart, kMoonPathEnd);
        DrawRange(0, lakeWaterCount_);
        glUniform1f(uLake_.path, 0.0f);  // under the bank: no moon on what looks like ground
        DrawRange(lakeWaterCount_, lakeCount_ - lakeWaterCount_);
        glBindTexture(GL_TEXTURE_2D, 0);

        UseEnvProgram(sky_, views);
        glUniform1f(uSky_.exposure, exposure_);
        glUniform3fv(uSky_.moonDir, 1, moonDir_);
        glUniform3fv(uSky_.moonRight, 1, moonRight_);
        glUniform3fv(uSky_.moonUp, 1, moonUp_);
        DrawMesh(kSky, 36);

        UseEnvProgram(sprite_, views);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE);
        glDepthMask(GL_FALSE);
        glUniform1f(uSprite_.time, FlickerTime());
        glUniform1f(uSprite_.exposure, exposure_);
        glUniform1f(uSprite_.fire, fireVisible ? s.fireLight : 0.0f);
        std::array<float, 2 * kTwinkles> twinkles{};
        for (size_t i = 0; i < kTwinkles; ++i) {
            twinkles[i * 2] = static_cast<float>(s.twinkles[i].star);
            twinkles[i * 2 + 1] = s.twinkles[i].amount;
        }
        glUniform2fv(uSprite_.twinkle, kTwinkles, twinkles.data());
        std::array<float, 4 * kFireflies> flies{};
        for (size_t i = 0; i < kFireflies; ++i) {
            flies[i * 4] = s.fireflies[i].x;
            flies[i * 4 + 1] = s.fireflies[i].y;
            flies[i * 4 + 2] = s.fireflies[i].z;
            flies[i * 4 + 3] = s.fireflies[i].glow;
        }
        glUniform4fv(uSprite_.firefly, kFireflies, flies.data());
        DrawMesh(kSprites, spriteCount_);

        glDepthMask(GL_TRUE);
        glDisable(GL_BLEND);
        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
    }

    void Destroy() override {
        for (EnvProgram* program : {&solid_, &sky_, &lake_, &sprite_, &flame_}) DeleteEnvProgram(*program);
        glDeleteBuffers(kMeshes, vertexBuffers_);
        glDeleteBuffers(kMeshes, indexBuffers_);
        glDeleteVertexArrays(kMeshes, arrays_);
        glDeleteTextures(1, &horizon_);
        std::memset(vertexBuffers_, 0, sizeof(vertexBuffers_));
        std::memset(indexBuffers_, 0, sizeof(indexBuffers_));
        std::memset(arrays_, 0, sizeof(arrays_));
        horizon_ = 0;
    }

    size_t GpuBytes() const override { return bytes_; }
    uint32_t LastTriangles() const override { return triangles_; }

private:
    enum Mesh { kSolid, kLake, kSky, kSprites, kFlames, kMeshes };

    static bool ReadText(EnvAssets& assets, const char* path, std::string& out) {
        std::vector<uint8_t> data;
        if (!assets.Read(path, data)) {
            EnvLog("env camp: %s missing", path);
            return false;
        }
        out.append(data.begin(), data.end());
        out += "\n";
        return true;
    }
    // <name>.vert and <name>.frag (or another fragment file), with the shared pieces in front of the fragment shader.
    bool Build(EnvAssets& assets, EnvProgram& program, const char* name, bool withSky) {
        return BuildFiles(assets, program, name, name, withSky);
    }
    bool Build(EnvAssets& assets, EnvProgram& program, const char* name, const char* fragment) {
        return BuildFiles(assets, program, name, fragment, false);
    }
    bool BuildFiles(EnvAssets& assets, EnvProgram& program, const char* vertex, const char* fragment, bool withSky) {
        std::string vs, fs;
        if (!ReadText(assets, (std::string(vertex) + ".vert").c_str(), vs) || !ReadText(assets, "common.glsl", fs) ||
            (withSky && !ReadText(assets, "sky.glsl", fs)) || !ReadText(assets, (std::string(fragment) + ".frag").c_str(), fs)) {
            return false;
        }
        program = BuildEnvProgram((std::string("camp ") + vertex).c_str(), vs.c_str(), fs.c_str());
        return static_cast<bool>(program);
    }

    void Locate() {
        auto at = [](const EnvProgram& p, const char* name) { return glGetUniformLocation(p.id, name); };
        uSolid_ = {at(solid_, "uExposure"), at(solid_, "uEmber"), at(solid_, "uWind"), at(solid_, "uFirePos"), at(solid_, "uFireLight"),
                   at(solid_, "uScreenRect"), at(solid_, "uScreenZ"), at(solid_, "uScreenLight"), at(solid_, "uClothBleed")};
        uSky_ = {at(sky_, "uExposure"), at(sky_, "uMoonDir"), at(sky_, "uMoonRight"), at(sky_, "uMoonUp")};
        uLake_ = {at(lake_, "uExposure"), at(lake_, "uMoonDir"), at(lake_, "uDrift"), at(lake_, "uHorizon"), at(lake_, "uRipple"),
                  at(lake_, "uMoonAngles"), at(lake_, "uPath"), at(lake_, "uPathEnd")};
        uSprite_ = {at(sprite_, "uTime"), at(sprite_, "uExposure"), at(sprite_, "uFire"), at(sprite_, "uTwinkle"), at(sprite_, "uFirefly")};
        uFlame_ = {at(flame_, "uTime"), at(flame_, "uFire")};
        // The crescent's axes, turned so that the lit side points down to the right, where the sun went.
        Direction(kMoonAzimuth, kMoonElevation, moonDir_);
        float right[3], up[3];
        Direction(kMoonAzimuth + 90.0f, 0.0f, right);
        Direction(kMoonAzimuth, kMoonElevation + 90.0f, up);
        const float turn = -28.0f * kDeg, scale = 1.0f / std::sin(kMoonRadiusDeg * kDeg);
        for (int i = 0; i < 3; ++i) {
            moonRight_[i] = (right[i] * std::cos(turn) + up[i] * std::sin(turn)) * scale;
            moonUp_[i] = (up[i] * std::cos(turn) - right[i] * std::sin(turn)) * scale;
        }
    }

    template <typename V>
    void Fill(Mesh mesh, const std::vector<V>& vertices, const std::vector<uint32_t>& indices) {
        vertexBuffers_[mesh] = CreateEnvBuffer(GL_ARRAY_BUFFER, vertices.data(), vertices.size() * sizeof(V), GL_STATIC_DRAW, &bytes_);
        indexBuffers_[mesh] =
            CreateEnvBuffer(GL_ELEMENT_ARRAY_BUFFER, indices.data(), indices.size() * sizeof(uint32_t), GL_STATIC_DRAW, &bytes_);
    }
    void Bind(Mesh mesh) {
        glBindVertexArray(arrays_[mesh]);
        glBindBuffer(GL_ARRAY_BUFFER, vertexBuffers_[mesh]);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, indexBuffers_[mesh]);
    }
    static void Attribute(GLuint index, GLint size, GLenum type, bool normalized, size_t stride, size_t offset) {
        glEnableVertexAttribArray(index);
        glVertexAttribPointer(index, size, type, normalized ? GL_TRUE : GL_FALSE, static_cast<GLsizei>(stride), Offset(offset));
    }
    void DrawRange(uint32_t first, uint32_t count) {
        if (count == 0) return;
        glDrawElements(GL_TRIANGLES, static_cast<GLsizei>(count), GL_UNSIGNED_INT, Offset(first * sizeof(uint32_t)));
        triangles_ += count / 3;
    }
    void DrawMesh(Mesh mesh, GLsizei count) {
        glBindVertexArray(arrays_[mesh]);
        DrawRange(0, static_cast<uint32_t>(count));
    }
    // Wraps every 20 minutes, so that 32-bit time in the shader stays exact during a long film. All flame waves have
    // whole tenths of a radian per second, so they fit into 20 pi seconds and the wrap does not show.
    float FlickerTime() const { return static_cast<float>(std::fmod(frame_.timeS, 19.0 * 20.0 * 3.14159265358979)); }

    CampDirector director_;
    EnvFrame frame_;
    float exposure_ = kExposurePlaying;
    float windTurn_ = 0;

    EnvProgram solid_, sky_, lake_, sprite_, flame_;
    struct { GLint exposure, ember, wind, firePos, fireLight, screenRect, screenZ, screenLight, clothBleed; } uSolid_{};
    struct { GLint exposure, moonDir, moonRight, moonUp; } uSky_{};
    struct { GLint exposure, moonDir, drift, horizon, ripple, moonAngles, path, pathEnd; } uLake_{};
    struct { GLint time, exposure, fire, twinkle, firefly; } uSprite_{};
    struct { GLint time, fire; } uFlame_{};
    float moonDir_[3] = {}, moonRight_[3] = {}, moonUp_[3] = {};

    GLuint vertexBuffers_[kMeshes] = {}, indexBuffers_[kMeshes] = {}, arrays_[kMeshes] = {};
    GLuint horizon_ = 0;
    std::vector<Chunk> chunks_;
    Chunk cloth_;
    uint32_t lakeCount_ = 0, lakeWaterCount_ = 0;
    GLsizei spriteCount_ = 0, flameCount_ = 0;
    size_t bytes_ = 0;
    uint32_t triangles_ = 0;
};

}  // namespace

std::unique_ptr<EnvScene> CreateCampScene() { return std::make_unique<CampScene>(); }

}  // namespace env
}  // namespace nuvioxr
