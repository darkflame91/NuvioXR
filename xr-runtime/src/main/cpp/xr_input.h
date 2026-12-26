// Controller and hand input through OpenXR actions: per hand the aim pose (ray origin + direction, -Z forward), the
// trigger value (OH3: or the pinch) and, on controllers that have them, A/X, B/Y and the thumbstick. Which devices are
// bound and to what: com.nuvio.xr.runtime.input.InteractionProfiles. Mapping to keys and pointer events is done in Kotlin (ARCHITECTURE-input §5.9).
#pragma once

#include <string>
#include <vector>

#include "xr_common.h"

namespace nuvioxr {

struct HandState {
    bool active = false;     // an interaction profile is bound and the trigger action is active
    bool poseValid = false;  // aim pose located (position + orientation valid)
    XrPosef aim{{0, 0, 0, 1}, {0, 0, 0}};
    float trigger = 0.0f;
    bool primary = false;    // A (right) / X (left) click
    bool secondary = false;  // B (right) / Y (left) click
    float stickX = 0.0f;     // thumbstick -1..1, +x right
    float stickY = 0.0f;     // thumbstick -1..1, +y up
    bool byHand = false;     // OH3: XR_EXT_hand_interaction, trigger = the raw pinch value
};

class ControllerInput {
public:
    static constexpr int kHands = 2;  // 0 = left, 1 = right

    // Creates the action set and suggests bindings (once per instance: suggestions are refused after any session of
    // the instance attached action sets), then attaches it to `session` and creates the aim spaces.
    // Returns false (input disabled, rendering unaffected) on failure. `suggestions`: a profile path, then its bindings
    // as "action path", then the next profile; a profile the runtime refuses is only logged.
    bool Init(XrInstance instance, XrSession session, const std::vector<std::string>& suggestions);
    // xrSyncActions + trigger, button and thumbstick states + aim poses at displayTime (call only while the session is FOCUSED).
    // In the frame in which a hand's device changes (controller laid down, hand seen) that hand is reported inactive: the
    // new device has nothing pressed, and that must not look like the release of a press.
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
    bool CreateActions(XrInstance instance, const std::vector<std::string>& suggestions);

    XrActionSet actionSet_ = XR_NULL_HANDLE;
    XrAction aimAction_ = XR_NULL_HANDLE;
    XrAction triggerAction_ = XR_NULL_HANDLE;
    XrAction primaryAction_ = XR_NULL_HANDLE;    // P2.5b: A / X
    XrAction secondaryAction_ = XR_NULL_HANDLE;  // P2.5b: B / Y
    XrAction stickAction_ = XR_NULL_HANDLE;      // P2.5b: thumbstick (vector2f)
    XrPath handPaths_[kHands] = {XR_NULL_PATH, XR_NULL_PATH};
    XrPath profiles_[kHands] = {XR_NULL_PATH, XR_NULL_PATH};  // the device of each hand at the last Sync
    XrPath handProfile_ = XR_NULL_PATH;                       // hand_interaction_ext
    XrSpace aimSpaces_[kHands] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    bool attached_ = false;  // actionSet_ attached to the current session
};

}  // namespace nuvioxr
