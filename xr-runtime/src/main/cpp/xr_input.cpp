#include "xr_input.h"

#include <cstring>
#include <utility>

#include "resource_counters.h"

namespace nuvioxr {

namespace {

XrPath ToPath(XrInstance instance, const char* text) {
    XrPath path = XR_NULL_PATH;
    XrResult r = xrStringToPath(instance, text, &path);
    if (XR_FAILED(r)) XR_LOGW("xrStringToPath(%s) failed: %s", text, ResultName(r));
    return path;
}

bool Suggest(XrInstance instance, const char* profile, const std::vector<XrActionSuggestedBinding>& bindings) {
    XrInteractionProfileSuggestedBinding suggested{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
    suggested.interactionProfile = ToPath(instance, profile);
    suggested.suggestedBindings = bindings.data();
    suggested.countSuggestedBindings = static_cast<uint32_t>(bindings.size());
    XrResult r = xrSuggestInteractionProfileBindings(instance, &suggested);
    if (XR_FAILED(r)) {
        XR_LOGW("bindings for %s rejected: %s", profile, ResultName(r));
        return false;
    }
    return true;
}

}  // namespace

bool ControllerInput::Init(XrInstance instance, XrSession session, const std::vector<std::string>& suggestions) {
    DestroySessionObjects();
    if (actionSet_ == XR_NULL_HANDLE && !CreateActions(instance, suggestions)) return false;
    XrResult r;
    XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
    attach.countActionSets = 1;
    attach.actionSets = &actionSet_;
    if (XR_FAILED(r = xrAttachSessionActionSets(session, &attach))) {
        XR_LOGE("xrAttachSessionActionSets failed: %s", ResultName(r));
        return false;
    }
    attached_ = true;
    for (int hand = 0; hand < kHands; ++hand) {
        XrActionSpaceCreateInfo spaceInfo{XR_TYPE_ACTION_SPACE_CREATE_INFO};
        spaceInfo.action = aimAction_;
        spaceInfo.subactionPath = handPaths_[hand];
        spaceInfo.poseInActionSpace.orientation.w = 1.0f;
        if (XR_FAILED(r = xrCreateActionSpace(session, &spaceInfo, &aimSpaces_[hand]))) {
            XR_LOGW("aim space %d failed: %s", hand, ResultName(r));
            aimSpaces_[hand] = XR_NULL_HANDLE;
        } else {
            Resources().xrSpaces++;
        }
    }
    XR_LOGI("controller input ready");
    return true;
}

bool ControllerInput::CreateActions(XrInstance instance, const std::vector<std::string>& suggestions) {
    XrActionSetCreateInfo setInfo{XR_TYPE_ACTION_SET_CREATE_INFO};
    strncpy(setInfo.actionSetName, "nuvioxr_pointer", XR_MAX_ACTION_SET_NAME_SIZE - 1);
    strncpy(setInfo.localizedActionSetName, "NuvioXR pointer", XR_MAX_LOCALIZED_ACTION_SET_NAME_SIZE - 1);
    XrResult r = xrCreateActionSet(instance, &setInfo, &actionSet_);
    if (XR_FAILED(r)) {
        XR_LOGE("xrCreateActionSet failed: %s", ResultName(r));
        actionSet_ = XR_NULL_HANDLE;
        return false;
    }
    handPaths_[0] = ToPath(instance, "/user/hand/left");
    handPaths_[1] = ToPath(instance, "/user/hand/right");

    XrActionCreateInfo aimInfo{XR_TYPE_ACTION_CREATE_INFO};
    aimInfo.actionType = XR_ACTION_TYPE_POSE_INPUT;
    strncpy(aimInfo.actionName, "aim", XR_MAX_ACTION_NAME_SIZE - 1);
    strncpy(aimInfo.localizedActionName, "Aim", XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
    aimInfo.countSubactionPaths = kHands;
    aimInfo.subactionPaths = handPaths_;
    auto actionInfo = [&aimInfo](XrActionType type, const char* name, const char* localized) {
        XrActionCreateInfo info = aimInfo;
        info.actionType = type;
        memset(info.actionName, 0, sizeof(info.actionName));
        memset(info.localizedActionName, 0, sizeof(info.localizedActionName));
        strncpy(info.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
        strncpy(info.localizedActionName, localized, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
        return info;
    };
    const XrActionCreateInfo triggerInfo = actionInfo(XR_ACTION_TYPE_FLOAT_INPUT, "trigger", "Trigger");
    // P2.5b (D32/D66): A/X = select at the pointer (or OK), B/Y = back, thumbstick = D-pad directions.
    const XrActionCreateInfo primaryInfo = actionInfo(XR_ACTION_TYPE_BOOLEAN_INPUT, "primary", "Select (A / X)");
    const XrActionCreateInfo secondaryInfo = actionInfo(XR_ACTION_TYPE_BOOLEAN_INPUT, "secondary", "Back (B / Y)");
    const XrActionCreateInfo stickInfo = actionInfo(XR_ACTION_TYPE_VECTOR2F_INPUT, "thumbstick", "Thumbstick");
    if (XR_FAILED(r = xrCreateAction(actionSet_, &aimInfo, &aimAction_)) ||
        XR_FAILED(r = xrCreateAction(actionSet_, &triggerInfo, &triggerAction_)) ||
        XR_FAILED(r = xrCreateAction(actionSet_, &primaryInfo, &primaryAction_)) ||
        XR_FAILED(r = xrCreateAction(actionSet_, &secondaryInfo, &secondaryAction_)) ||
        XR_FAILED(r = xrCreateAction(actionSet_, &stickInfo, &stickAction_))) {
        XR_LOGE("xrCreateAction failed: %s", ResultName(r));
        Destroy();
        return false;
    }

    const std::pair<const char*, XrAction> actions[] = {{"aim", aimAction_},
                                                        {"trigger", triggerAction_},
                                                        {"primary", primaryAction_},
                                                        {"secondary", secondaryAction_},
                                                        {"thumbstick", stickAction_}};
    handProfile_ = ToPath(instance, "/interaction_profiles/ext/hand_interaction_ext");
    std::string accepted;
    for (size_t i = 0; i < suggestions.size();) {
        const std::string& profile = suggestions[i++];
        std::vector<XrActionSuggestedBinding> bindings;
        for (; i < suggestions.size() && suggestions[i][0] != '/'; ++i) {
            const size_t space = suggestions[i].find(' ');
            for (const auto& [name, action] : actions) {
                if (suggestions[i].compare(0, space, name) == 0) {
                    bindings.push_back({action, ToPath(instance, suggestions[i].c_str() + space + 1)});
                }
            }
        }
        if (Suggest(instance, profile.c_str(), bindings)) accepted += " " + profile;
    }
    XR_LOGI("input bindings accepted:%s", accepted.empty() ? " none" : accepted.c_str());
    if (accepted.empty()) {
        Destroy();
        return false;
    }
    return true;
}

void ControllerInput::Sync(XrSession session, XrSpace baseSpace, XrTime displayTime, HandState out[kHands]) {
    for (int hand = 0; hand < kHands; ++hand) out[hand] = HandState{};
    if (!attached_) return;
    XrActiveActionSet active{actionSet_, XR_NULL_PATH};
    XrActionsSyncInfo syncInfo{XR_TYPE_ACTIONS_SYNC_INFO};
    syncInfo.countActiveActionSets = 1;
    syncInfo.activeActionSets = &active;
    XrResult r = xrSyncActions(session, &syncInfo);
    if (XR_FAILED(r)) return;  // e.g. XR_SESSION_NOT_FOCUSED (a success code, but nothing to read)
    for (int hand = 0; hand < kHands; ++hand) {
        XrInteractionProfileState profile{XR_TYPE_INTERACTION_PROFILE_STATE};
        if (XR_SUCCEEDED(xrGetCurrentInteractionProfile(session, handPaths_[hand], &profile)) &&
            profile.interactionProfile != profiles_[hand]) {
            profiles_[hand] = profile.interactionProfile;
            continue;
        }
        out[hand].byHand = handProfile_ != XR_NULL_PATH && profiles_[hand] == handProfile_;
        XrActionStateGetInfo getInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        getInfo.action = triggerAction_;
        getInfo.subactionPath = handPaths_[hand];
        XrActionStateFloat trigger{XR_TYPE_ACTION_STATE_FLOAT};
        if (XR_SUCCEEDED(xrGetActionStateFloat(session, &getInfo, &trigger)) && trigger.isActive) {
            out[hand].active = true;
            out[hand].trigger = trigger.currentState;
        }
        XrActionStateBoolean button{XR_TYPE_ACTION_STATE_BOOLEAN};
        getInfo.action = primaryAction_;
        if (XR_SUCCEEDED(xrGetActionStateBoolean(session, &getInfo, &button)) && button.isActive) {
            out[hand].primary = button.currentState == XR_TRUE;
        }
        button = {XR_TYPE_ACTION_STATE_BOOLEAN};
        getInfo.action = secondaryAction_;
        if (XR_SUCCEEDED(xrGetActionStateBoolean(session, &getInfo, &button)) && button.isActive) {
            out[hand].secondary = button.currentState == XR_TRUE;
        }
        XrActionStateVector2f stick{XR_TYPE_ACTION_STATE_VECTOR2F};
        getInfo.action = stickAction_;
        if (XR_SUCCEEDED(xrGetActionStateVector2f(session, &getInfo, &stick)) && stick.isActive) {
            out[hand].stickX = stick.currentState.x;
            out[hand].stickY = stick.currentState.y;
        }
        if (aimSpaces_[hand] == XR_NULL_HANDLE) continue;
        XrSpaceLocation location{XR_TYPE_SPACE_LOCATION};
        if (XR_SUCCEEDED(xrLocateSpace(aimSpaces_[hand], baseSpace, displayTime, &location))) {
            const XrSpaceLocationFlags needed =
                    XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
            if ((location.locationFlags & needed) == needed) {
                out[hand].poseValid = true;
                out[hand].aim = location.pose;
            }
        }
    }
}

std::string ControllerInput::CurrentProfile(XrInstance instance, XrSession session, int hand) const {
    if (!attached_ || hand < 0 || hand >= kHands) return "";
    XrInteractionProfileState state{XR_TYPE_INTERACTION_PROFILE_STATE};
    if (XR_FAILED(xrGetCurrentInteractionProfile(session, handPaths_[hand], &state)) ||
        state.interactionProfile == XR_NULL_PATH) {
        return "";
    }
    char buffer[XR_MAX_PATH_LENGTH] = {};
    uint32_t length = 0;
    if (XR_FAILED(xrPathToString(instance, state.interactionProfile, sizeof(buffer), &length, buffer))) return "?";
    return buffer;
}

void ControllerInput::DestroySessionObjects() {
    for (auto& space : aimSpaces_) {
        if (space != XR_NULL_HANDLE) {
            xrDestroySpace(space);
            Resources().xrSpaces--;
        }
        space = XR_NULL_HANDLE;
    }
    for (auto& profile : profiles_) profile = XR_NULL_PATH;
    attached_ = false;
}

void ControllerInput::Destroy() {
    DestroySessionObjects();
    // Destroying the action set destroys its actions.
    if (actionSet_ != XR_NULL_HANDLE) xrDestroyActionSet(actionSet_);
    actionSet_ = XR_NULL_HANDLE;
    aimAction_ = XR_NULL_HANDLE;
    triggerAction_ = XR_NULL_HANDLE;
    primaryAction_ = XR_NULL_HANDLE;
    secondaryAction_ = XR_NULL_HANDLE;
    stickAction_ = XR_NULL_HANDLE;
}

}  // namespace nuvioxr
