// Minimal 3D math for the render core: column-major 4x4 matrices (OpenGL convention), OpenXR poses and
// asymmetric projection from XrFovf. Header-only. The Kotlin twin for ray/quad hit tests is
// com.nuvio.xr.runtime.math (JVM unit-tested); keep conventions identical: right-handed, -Z forward, +Y up,
// quads lie in their local XY plane facing +Z, size 1x1 before scaling.
#pragma once

#include <cmath>

#include <openxr/openxr.h>

namespace nuvioxr {

struct Mat4 {
    float m[16];  // column-major: m[col * 4 + row]

    static Mat4 Identity() {
        Mat4 r{};
        r.m[0] = r.m[5] = r.m[10] = r.m[15] = 1.0f;
        return r;
    }

    Mat4 operator*(const Mat4& b) const {
        Mat4 r{};
        for (int col = 0; col < 4; ++col) {
            for (int row = 0; row < 4; ++row) {
                float sum = 0.0f;
                for (int k = 0; k < 4; ++k) sum += m[k * 4 + row] * b.m[col * 4 + k];
                r.m[col * 4 + row] = sum;
            }
        }
        return r;
    }
};

// Rotation matrix of a unit quaternion.
inline Mat4 RotationFromQuat(const XrQuaternionf& q) {
    const float x = q.x, y = q.y, z = q.z, w = q.w;
    Mat4 r = Mat4::Identity();
    r.m[0] = 1 - 2 * (y * y + z * z);
    r.m[1] = 2 * (x * y + z * w);
    r.m[2] = 2 * (x * z - y * w);
    r.m[4] = 2 * (x * y - z * w);
    r.m[5] = 1 - 2 * (x * x + z * z);
    r.m[6] = 2 * (y * z + x * w);
    r.m[8] = 2 * (x * z + y * w);
    r.m[9] = 2 * (y * z - x * w);
    r.m[10] = 1 - 2 * (x * x + y * y);
    return r;
}

// Model matrix: translate(pose.position) * rotate(pose.orientation) * scale(sx, sy, sz).
inline Mat4 ModelMatrix(const XrPosef& pose, float sx, float sy, float sz) {
    Mat4 r = RotationFromQuat(pose.orientation);
    for (int i = 0; i < 3; ++i) {
        r.m[0 + i] *= sx;
        r.m[4 + i] *= sy;
        r.m[8 + i] *= sz;
    }
    r.m[12] = pose.position.x;
    r.m[13] = pose.position.y;
    r.m[14] = pose.position.z;
    return r;
}

// View matrix = inverse of the eye pose (rigid transform: transpose the rotation, rotate the negated translation).
inline Mat4 ViewMatrix(const XrPosef& eye) {
    Mat4 rot = RotationFromQuat(eye.orientation);
    Mat4 r = Mat4::Identity();
    for (int row = 0; row < 3; ++row) {
        for (int col = 0; col < 3; ++col) r.m[col * 4 + row] = rot.m[row * 4 + col];
    }
    const float px = eye.position.x, py = eye.position.y, pz = eye.position.z;
    r.m[12] = -(r.m[0] * px + r.m[4] * py + r.m[8] * pz);
    r.m[13] = -(r.m[1] * px + r.m[5] * py + r.m[9] * pz);
    r.m[14] = -(r.m[2] * px + r.m[6] * py + r.m[10] * pz);
    return r;
}

// Asymmetric perspective projection from OpenXR field-of-view angles (radians), OpenGL clip space (-1..1 depth).
inline Mat4 ProjectionFromFov(const XrFovf& fov, float nearZ, float farZ) {
    const float left = std::tan(fov.angleLeft);
    const float right = std::tan(fov.angleRight);
    const float down = std::tan(fov.angleDown);
    const float up = std::tan(fov.angleUp);
    const float width = right - left;
    const float height = up - down;
    Mat4 r{};
    r.m[0] = 2.0f / width;
    r.m[5] = 2.0f / height;
    r.m[8] = (right + left) / width;
    r.m[9] = (up + down) / height;
    r.m[10] = -(farZ + nearZ) / (farZ - nearZ);
    r.m[11] = -1.0f;
    r.m[14] = -(2.0f * farZ * nearZ) / (farZ - nearZ);
    return r;
}

}  // namespace nuvioxr
