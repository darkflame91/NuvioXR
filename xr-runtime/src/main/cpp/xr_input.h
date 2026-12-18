// Controller input through OpenXR actions: per hand the aim pose (ray origin + direction, -Z forward), the trigger
// value and (P2.5b, Oculus Touch only) A/X, B/Y and the thumbstick. Bindings: Oculus Touch and the KHR simple
// controller (select/click -> trigger). Mapping to keys and pointer events is done in Kotlin (ARCHITECTURE-input §5.9).
#pragma once

#include <string>

#include "xr_common.h"

namespace nuvioxr {

struct HandState {
    bool active = false;     // an interaction profile is bound and the trigger action is active
    bool poseValid = false;  // aim pose located (position + orientation valid)
    XrPosef aim{{0, 0, 0, 1}, {0, 0, 0}};
    float trigger = 0.0f;
    bool primary = false;    // A (right) / X (left) click; Oculus Touch only
    bool secondary = false;  // B (right) / Y (left) click; Oculus Touch only
    float stickX = 0.0f;     // thumbstick -1..1, +x right
    float stickY = 0.0f;     // thumbstick -1..1, +y up
};

class ControllerInput {
public:
    static constexpr int kHands = 2;  // 0 = left, 1 = right

    // Creates the action set and suggests bindings (once per instance: suggestions are refused after any session of
    // the instance attached action sets), then attaches it to `session` and creates the aim spaces.
    // Returns false (input disabled, rendering unaffected) on failure.
    bool Init(XrInstance instance, XrSession session);
    // xrSyncActions + trigger, button and thumbstick states + aim poses at displayTime (call only while the session is FOCUSED).
    void Sync(XrSession session, XrSpace baseSpace, XrTime displayTime, HandState out[kHands]);
    // Current interaction profile path of a hand ("" if none), e.g. /interaction_profiles/oculus/touch_controller.
    std::string CurrentProfile(XrInstance instance, XrSession session, int hand) const;
    // P2.1 session recreation: destroys the session-scoped aim spaces only; the next Init(new session) re-attaches the
    // same (instance-level) action set.
    void DestroySessionObjects();
    // Everything, including the action set (before the instance is destroyed).
    void Destroy();

    bool ready() const { return attached_; }

private:
    // Action set, actions and suggested bindings (instance-level, first Init only).
    bool CreateActions(XrInstance instance);

    XrActionSet actionSet_ = XR_NULL_HANDLE;
    XrAction aimAction_ = XR_NULL_HANDLE;
    XrAction triggerAction_ = XR_NULL_HANDLE;
    XrAction primaryAction_ = XR_NULL_HANDLE;    // P2.5b: A / X
    XrAction secondaryAction_ = XR_NULL_HANDLE;  // P2.5b: B / Y
    XrAction stickAction_ = XR_NULL_HANDLE;      // P2.5b: thumbstick (vector2f)
    XrPath handPaths_[kHands] = {XR_NULL_PATH, XR_NULL_PATH};
    XrSpace aimSpaces_[kHands] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    bool attached_ = false;  // actionSet_ attached to the current session
};

}  // namespace nuvioxr
