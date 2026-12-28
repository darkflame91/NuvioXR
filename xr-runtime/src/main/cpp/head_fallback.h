// The picture while the runtime cannot say where the head looks (tracking starts or was lost: the views' orientation is not
// valid). Without a layer in the frame the headset is black, so the scene is fixed to the head as it was seen last, and
// goes back to its place when the head is found again. Pure; tested by head_fallback_test.cpp.
#pragma once

#include <cmath>

namespace nuvioxr {

// The rigid transform that undoes `pose` (XrPosef, or a type with the same fields).
template <typename Pose>
Pose InversePose(const Pose& pose) {
    Pose r = pose;
    const float x = -pose.orientation.x, y = -pose.orientation.y, z = -pose.orientation.z, w = pose.orientation.w;
    r.orientation.x = x;
    r.orientation.y = y;
    r.orientation.z = z;
    r.orientation.w = w;
    const float px = -pose.position.x, py = -pose.position.y, pz = -pose.position.z;
    // v + 2w(q x v) + 2(q x (q x v))
    const float cx = y * pz - z * py, cy = z * px - x * pz, cz = x * py - y * px;
    r.position.x = px + 2.0f * (w * cx + y * cz - z * cy);
    r.position.y = py + 2.0f * (w * cy + z * cx - x * cz);
    r.position.z = pz + 2.0f * (w * cz + x * cy - y * cx);
    return r;
}

// Between the eyes, looking as the first view does.
template <typename View, typename Pose>
Pose HeadOf(const View* views, int count, const Pose& looking) {
    Pose head = looking;
    head.position.x = head.position.y = head.position.z = 0.0f;
    for (int i = 0; i < count; ++i) {
        head.position.x += views[i].pose.position.x / static_cast<float>(count);
        head.position.y += views[i].pose.position.y / static_cast<float>(count);
        head.position.z += views[i].pose.position.z / static_cast<float>(count);
    }
    return head;
}

// The direction of a point seen from the origin, about the vertical (rad, + = left, 0 = straight ahead).
template <typename Vector>
float HeadingOf(const Vector& point) {
    return std::atan2(-point.x, -point.z);
}

// No view located since the session began: eyes 63 mm apart at the origin, looking level at heading `yaw` (the screen's).
// The field of view is kept if the runtime gave one.
template <typename View>
void DefaultViews(View* views, int count, float yaw = 0.0f) {
    for (int i = 0; i < count; ++i) {
        auto& pose = views[i].pose;
        pose.orientation.x = pose.orientation.z = 0.0f;
        pose.orientation.y = std::sin(yaw / 2);
        pose.orientation.w = std::cos(yaw / 2);
        const float side = count == 2 ? (i == 0 ? -0.0315f : 0.0315f) : 0.0f;
        pose.position.x = side * std::cos(yaw);
        pose.position.y = 0.0f;
        pose.position.z = -side * std::sin(yaw);
        auto& fov = views[i].fov;
        if (!(fov.angleRight > fov.angleLeft) || !(fov.angleUp > fov.angleDown)) {
            fov.angleLeft = fov.angleDown = -0.785f;
            fov.angleRight = fov.angleUp = 0.785f;
        }
    }
}

}  // namespace nuvioxr
