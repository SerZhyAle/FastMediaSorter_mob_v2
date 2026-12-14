// XR input module implementation.
// Manages controller actions, hand tracking lifecycles, and haptic feedback.

#include "xr_input.h"
#include <android/log.h>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

namespace fms::xr {

namespace {
constexpr const char* kLogTag = "DiagnosticXrInput";
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, kLogTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  kLogTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

// OpenXR dynamic function pointers
PFN_xrCreateHandTrackerEXT pfnCreateHandTrackerEXT = nullptr;
PFN_xrDestroyHandTrackerEXT pfnDestroyHandTrackerEXT = nullptr;
PFN_xrLocateHandJointsEXT pfnLocateHandJointsEXT = nullptr;
PFN_xrApplyHapticFeedback pfnApplyHapticFeedback = nullptr;

XrInstance g_instance{XR_NULL_HANDLE};
XrSession  g_session{XR_NULL_HANDLE};

XrHandTrackerEXT g_leftHandTracker{XR_NULL_HANDLE};
XrHandTrackerEXT g_rightHandTracker{XR_NULL_HANDLE};

// OpenXR Actions
XrActionSet g_actionSet{XR_NULL_HANDLE};
XrAction    g_exitAction{XR_NULL_HANDLE};
XrAction    g_prevAction{XR_NULL_HANDLE};        // Left select (trigger / pinch strength)
XrAction    g_nextAction{XR_NULL_HANDLE};        // Right select (trigger / pinch strength)
XrAction    g_gripAction{XR_NULL_HANDLE};        // Drag placement
XrAction    g_thumbstickAction{XR_NULL_HANDLE};  // Volume & Parallax controls
XrAction    g_menuAction{XR_NULL_HANDLE};        // S1271: left menu button - settings panel toggle
XrAction    g_backAction{XR_NULL_HANDLE};        // B / Y buttons - navigate back / exit
XrAction    g_aimPoseAction{XR_NULL_HANDLE};     // Aim ray pose
XrAction    g_gripPoseAction{XR_NULL_HANDLE};    // Physical grip pose
XrAction    g_hapticAction{XR_NULL_HANDLE};      // Tactile feedback

// Spaces for aim poses
XrSpace     g_leftAimSpace{XR_NULL_HANDLE};
XrSpace     g_rightAimSpace{XR_NULL_HANDLE};
XrSpace     g_leftGripSpace{XR_NULL_HANDLE};
XrSpace     g_rightGripSpace{XR_NULL_HANDLE};

bool g_prevTriggerDownState[2] = {false, false};
bool g_prevIsHand[2] = {false, false};
bool g_handGestureSuppress[2] = {false, false};
bool g_prevHandMenuDown[2] = {false, false};

bool createAction(
    XrActionSet actionSet,
    const char* actionName,
    const char* localizedName,
    XrActionType actionType,
    const XrPath* subactionPaths,
    uint32_t subactionPathCount,
    XrAction* outAction
) {
    XrActionCreateInfo info{XR_TYPE_ACTION_CREATE_INFO};
    std::snprintf(info.actionName, sizeof(info.actionName), "%s", actionName);
    std::snprintf(info.localizedActionName, sizeof(info.localizedActionName), "%s", localizedName);
    info.actionType = actionType;
    info.countSubactionPaths = subactionPathCount;
    info.subactionPaths = subactionPaths;

    XrResult result = xrCreateAction(actionSet, &info, outAction);
    if (XR_FAILED(result)) {
        LOGE("xrCreateAction(%s) failed: %d", actionName, (int)result);
        return false;
    }
    return true;
}

} // namespace

HandInputState g_handInputStates[2];

NativeResult xr_input_init(XrInstance instance, XrSession session) {
    LOGD("xr_input_init: initializing XR input system");
    g_instance = instance;
    g_session = session;

    // 1. Resolve dynamic OpenXR function pointers (Step 01.2)
    xrGetInstanceProcAddr(g_instance, "xrCreateHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreateHandTrackerEXT));
    xrGetInstanceProcAddr(g_instance, "xrDestroyHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnDestroyHandTrackerEXT));
    xrGetInstanceProcAddr(g_instance, "xrLocateHandJointsEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnLocateHandJointsEXT));
    xrGetInstanceProcAddr(g_instance, "xrApplyHapticFeedback", reinterpret_cast<PFN_xrVoidFunction*>(&pfnApplyHapticFeedback));

    LOGD("Input function pointers: createHandTracker=%p destroyHandTracker=%p locateHandJoints=%p applyHaptic=%p",
         reinterpret_cast<void*>(pfnCreateHandTrackerEXT),
         reinterpret_cast<void*>(pfnDestroyHandTrackerEXT),
         reinterpret_cast<void*>(pfnLocateHandJointsEXT),
         reinterpret_cast<void*>(pfnApplyHapticFeedback));

    // 2. Initialize Left/Right Hand Trackers (Step 01.3)
    if (pfnCreateHandTrackerEXT) {
        XrHandTrackerCreateInfoEXT leftInfo{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
        leftInfo.hand = XR_HAND_LEFT_EXT;
        leftInfo.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
        XrResult r = pfnCreateHandTrackerEXT(g_session, &leftInfo, &g_leftHandTracker);
        if (XR_FAILED(r)) {
            LOGW("Failed to create Left Hand Tracker: %d", (int)r);
        } else {
            LOGD("Left Hand Tracker initialized successfully");
        }

        XrHandTrackerCreateInfoEXT rightInfo{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
        rightInfo.hand = XR_HAND_RIGHT_EXT;
        rightInfo.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
        r = pfnCreateHandTrackerEXT(g_session, &rightInfo, &g_rightHandTracker);
        if (XR_FAILED(r)) {
            LOGW("Failed to create Right Hand Tracker: %d", (int)r);
        } else {
            LOGD("Right Hand Tracker initialized successfully");
        }
    } else {
        LOGW("Hand tracking extension pointers not resolved. Skipping tracker creation.");
    }

    // 3. Create Action Set and Actions (Step 01.4)
    XrActionSetCreateInfo asInfo{XR_TYPE_ACTION_SET_CREATE_INFO};
    std::snprintf(asInfo.actionSetName, sizeof(asInfo.actionSetName), "diagnostic_input");
    std::snprintf(asInfo.localizedActionSetName, sizeof(asInfo.localizedActionSetName), "Diagnostic input");
    XrResult r = xrCreateActionSet(g_instance, &asInfo, &g_actionSet);
    if (XR_FAILED(r)) {
        LOGE("xrCreateActionSet failed: %d", (int)r);
        return NativeResult::UnexpectedRuntimeError;
    }

    XrPath leftPath{XR_NULL_PATH};
    XrPath rightPath{XR_NULL_PATH};
    xrStringToPath(g_instance, "/user/hand/left", &leftPath);
    xrStringToPath(g_instance, "/user/hand/right", &rightPath);
    const XrPath bothHands[2] = {leftPath, rightPath};
    const XrPath leftHand[1] = {leftPath};
    const XrPath rightHand[1] = {rightPath};

    const bool actionsCreated =
        createAction(g_actionSet, "exit_click", "Exit session", XR_ACTION_TYPE_BOOLEAN_INPUT,
                     bothHands, 2, &g_exitAction) &&
        createAction(g_actionSet, "prev_trigger", "Previous media / Left select", XR_ACTION_TYPE_FLOAT_INPUT,
                     leftHand, 1, &g_prevAction) &&
        createAction(g_actionSet, "next_trigger", "Next media / Right select", XR_ACTION_TYPE_FLOAT_INPUT,
                     rightHand, 1, &g_nextAction) &&
        createAction(g_actionSet, "grip_squeeze", "Grip squeeze", XR_ACTION_TYPE_FLOAT_INPUT,
                     bothHands, 2, &g_gripAction) &&
        createAction(g_actionSet, "thumbstick_input", "Thumbstick input", XR_ACTION_TYPE_VECTOR2F_INPUT,
                     bothHands, 2, &g_thumbstickAction) &&
        createAction(g_actionSet, "menu_click", "Settings panel toggle", XR_ACTION_TYPE_BOOLEAN_INPUT,
                     leftHand, 1, &g_menuAction) &&
        createAction(g_actionSet, "back_click", "Navigate back", XR_ACTION_TYPE_BOOLEAN_INPUT,
                     bothHands, 2, &g_backAction) &&
        createAction(g_actionSet, "aim_pose", "Aim pose", XR_ACTION_TYPE_POSE_INPUT,
                     bothHands, 2, &g_aimPoseAction) &&
        createAction(g_actionSet, "grip_pose", "Grip pose", XR_ACTION_TYPE_POSE_INPUT,
                     bothHands, 2, &g_gripPoseAction) &&
        createAction(g_actionSet, "haptic_feedback", "Tactile vibration feedback", XR_ACTION_TYPE_VIBRATION_OUTPUT,
                     bothHands, 2, &g_hapticAction);

    if (!actionsCreated) {
        return NativeResult::UnexpectedRuntimeError;
    }

    // 4. Bind Interaction Profiles
    auto suggestProfile = [&](const char* profilePath,
                              const std::vector<std::pair<XrAction, const char*>>& items) {
        XrPath profile; xrStringToPath(g_instance, profilePath, &profile);
        std::vector<XrActionSuggestedBinding> bindings;
        bindings.reserve(items.size());
        for (const auto& [action, path] : items) {
            if (action == XR_NULL_HANDLE) continue;
            XrPath p; xrStringToPath(g_instance, path, &p);
            bindings.push_back({action, p});
        }
        XrInteractionProfileSuggestedBinding s{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        s.interactionProfile = profile;
        s.countSuggestedBindings = (uint32_t)bindings.size();
        s.suggestedBindings = bindings.data();
        XrResult sr = xrSuggestInteractionProfileBindings(g_instance, &s);
        if (XR_FAILED(sr)) LOGW("xrSuggestInteractionProfileBindings(%s)=%d", profilePath, (int)sr);
    };

    // Oculus Touch Controller profile with symmetric mappings (Step 01.4)
    suggestProfile("/interaction_profiles/oculus/touch_controller", {
        {g_exitAction, "/user/hand/left/input/x/click"},
        {g_exitAction, "/user/hand/right/input/a/click"},
        {g_prevAction, "/user/hand/left/input/trigger/value"},
        {g_nextAction, "/user/hand/right/input/trigger/value"},
        {g_gripAction, "/user/hand/left/input/squeeze/value"},
        {g_gripAction, "/user/hand/right/input/squeeze/value"},
        {g_thumbstickAction, "/user/hand/left/input/thumbstick"},
        {g_thumbstickAction, "/user/hand/right/input/thumbstick"},
        // S1271: only the LEFT menu button is application-bindable on Touch controllers.
        {g_menuAction, "/user/hand/left/input/menu/click"},
        {g_backAction, "/user/hand/left/input/y/click"},
        {g_backAction, "/user/hand/right/input/b/click"},
        {g_aimPoseAction, "/user/hand/left/input/aim/pose"},
        {g_aimPoseAction, "/user/hand/right/input/aim/pose"},
        {g_gripPoseAction, "/user/hand/left/input/grip/pose"},
        {g_gripPoseAction, "/user/hand/right/input/grip/pose"},
        {g_hapticAction, "/user/hand/left/output/haptic"},
        {g_hapticAction, "/user/hand/right/output/haptic"},
    });

    // Cross-vendor Hand Interaction Profile (XR_EXT_hand_interaction) (Step 01.1 & Step 01.4)
    suggestProfile("/interaction_profiles/ext/hand_interaction_ext", {
        {g_prevAction, "/user/hand/left/input/pinch_ext/value"},
        {g_nextAction, "/user/hand/right/input/pinch_ext/value"},
        {g_gripAction, "/user/hand/left/input/grasp_ext/value"},
        {g_gripAction, "/user/hand/right/input/grasp_ext/value"},
        {g_aimPoseAction, "/user/hand/left/input/aim_ext/pose"},
        {g_aimPoseAction, "/user/hand/right/input/aim_ext/pose"},
    });

    // 5. Attach Session Action Sets
    XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
    attach.countActionSets = 1;
    attach.actionSets = &g_actionSet;
    r = xrAttachSessionActionSets(g_session, &attach);
    if (XR_FAILED(r)) {
        LOGE("xrAttachSessionActionSets failed: %d", (int)r);
        return NativeResult::UnexpectedRuntimeError;
    }

    // 6. Create Action Spaces for Left/Right Aim Ray Poses
    XrActionSpaceCreateInfo leftAimInfo{XR_TYPE_ACTION_SPACE_CREATE_INFO};
    leftAimInfo.action = g_aimPoseAction;
    leftAimInfo.poseInActionSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    leftAimInfo.poseInActionSpace.position = {0.0f, 0.0f, 0.0f};
    leftAimInfo.subactionPath = leftPath;
    r = xrCreateActionSpace(g_session, &leftAimInfo, &g_leftAimSpace);
    if (XR_FAILED(r)) {
        LOGW("Failed to create Left Aim Space: %d", (int)r);
    }

    XrActionSpaceCreateInfo rightAimInfo{XR_TYPE_ACTION_SPACE_CREATE_INFO};
    rightAimInfo.action = g_aimPoseAction;
    rightAimInfo.poseInActionSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    rightAimInfo.poseInActionSpace.position = {0.0f, 0.0f, 0.0f};
    rightAimInfo.subactionPath = rightPath;
    r = xrCreateActionSpace(g_session, &rightAimInfo, &g_rightAimSpace);
    if (XR_FAILED(r)) {
        LOGW("Failed to create Right Aim Space: %d", (int)r);
    }

    XrActionSpaceCreateInfo leftGripInfo{XR_TYPE_ACTION_SPACE_CREATE_INFO};
    leftGripInfo.action = g_gripPoseAction;
    leftGripInfo.poseInActionSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    leftGripInfo.poseInActionSpace.position = {0.0f, 0.0f, 0.0f};
    leftGripInfo.subactionPath = leftPath;
    r = xrCreateActionSpace(g_session, &leftGripInfo, &g_leftGripSpace);
    if (XR_FAILED(r)) {
        LOGW("Failed to create Left Grip Space: %d", (int)r);
    }

    XrActionSpaceCreateInfo rightGripInfo{XR_TYPE_ACTION_SPACE_CREATE_INFO};
    rightGripInfo.action = g_gripPoseAction;
    rightGripInfo.poseInActionSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
    rightGripInfo.poseInActionSpace.position = {0.0f, 0.0f, 0.0f};
    rightGripInfo.subactionPath = rightPath;
    r = xrCreateActionSpace(g_session, &rightGripInfo, &g_rightGripSpace);
    if (XR_FAILED(r)) {
        LOGW("Failed to create Right Grip Space: %d", (int)r);
    }

    LOGD("xr_input_init complete");
    return NativeResult::Ok;
}

void xr_input_reset_interaction_state() {
    for (int hand = 0; hand < 2; ++hand) {
        g_prevTriggerDownState[hand] = false;
        g_handGestureSuppress[hand] = false;
        g_prevHandMenuDown[hand] = false;
        g_handInputStates[hand].gripIsModifier = false;
        g_handInputStates[hand].triggerDown = false;
        g_handInputStates[hand].triggerClicked = false;
    }
}

void xr_input_poll(XrSpace baseSpace, XrTime predictedTime) {
    if (g_actionSet == XR_NULL_HANDLE) return;

    // Sync Action Sets
    XrActiveActionSet aas{g_actionSet, XR_NULL_PATH};
    XrActionsSyncInfo syncInfo{XR_TYPE_ACTIONS_SYNC_INFO};
    syncInfo.countActiveActionSets = 1;
    syncInfo.activeActionSets = &aas;
    XrResult r = xrSyncActions(g_session, &syncInfo);
    if (XR_FAILED(r)) {
        // Silent ignore in transient states
        return;
    }

    XrPath subactionPaths[2] = {XR_NULL_PATH, XR_NULL_PATH};
    xrStringToPath(g_instance, "/user/hand/left", &subactionPaths[0]);
    xrStringToPath(g_instance, "/user/hand/right", &subactionPaths[1]);

    for (int hand = 0; hand < 2; ++hand) {
        HandInputState& state = g_handInputStates[hand];
        state.active = false;
        state.isHand = false;
        state.gripPoseActive = false;
        state.triggerClicked = false;
        state.triggerDown = false;
        state.triggerValue = 0.0f;
        state.gripDown = false;
        state.thumbstickX = 0.0f;
        state.thumbstickY = 0.0f;
        state.menuClicked = false;
        state.backClicked = false;
        state.systemGestureActive = false;
        // S0290 (owner feedback round 2 2026-05-22): explicitly reset poses to identity so
        // a lost-then-restored tracking frame does not leave the previous frame's stale
        // pose around. Stale pointerPose was the root cause of "random ray stripes" the
        // owner observed - the ray was rendered from a hand position several frames old.
        state.pointerPose.position = {0.0f, 0.0f, 0.0f};
        state.pointerPose.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
        state.gripPose.position = {0.0f, 0.0f, 0.0f};
        state.gripPose.orientation = {0.0f, 0.0f, 0.0f, 1.0f};

        // Check if hand joints are tracking to set the hand tracking flag and read Meta aim state
        bool hasAimFb = false;
        bool aimValidFb = false;
        XrHandTrackingAimStateFB aimStateFb{XR_TYPE_HAND_TRACKING_AIM_STATE_FB};
        if (pfnLocateHandJointsEXT) {
            XrHandTrackerEXT tracker = (hand == 0) ? g_leftHandTracker : g_rightHandTracker;
            if (tracker != XR_NULL_HANDLE) {
                XrHandJointsLocateInfoEXT locateInfo{XR_TYPE_HAND_JOINTS_LOCATE_INFO_EXT};
                locateInfo.baseSpace = baseSpace;
                locateInfo.time = predictedTime;

                // Allocate joint array and chain XR_FB_hand_tracking_aim for system gesture & menu bits
                XrHandJointLocationEXT jointLocations[XR_HAND_JOINT_COUNT_EXT];
                XrHandJointLocationsEXT locations{XR_TYPE_HAND_JOINT_LOCATIONS_EXT};
                locations.next = &aimStateFb;
                locations.jointCount = XR_HAND_JOINT_COUNT_EXT;
                locations.jointLocations = jointLocations;

                XrResult locResult = pfnLocateHandJointsEXT(tracker, &locateInfo, &locations);
                if (XR_SUCCEEDED(locResult) && locations.isActive) {
                    state.isHand = true;
                    hasAimFb = (aimStateFb.status & XR_HAND_TRACKING_AIM_COMPUTED_BIT_FB) != 0;
                    aimValidFb = hasAimFb && ((aimStateFb.status & XR_HAND_TRACKING_AIM_VALID_BIT_FB) != 0);
                    if (hasAimFb && ((aimStateFb.status & XR_HAND_TRACKING_AIM_SYSTEM_GESTURE_BIT_FB) != 0)) {
                        state.systemGestureActive = true;
                        g_handGestureSuppress[hand] = true;
                    }
                }
            }
        }

        // VRC.Quest.Input.7: reset edge latches when switching between hands and controllers.
        if (state.isHand != g_prevIsHand[hand]) {
            g_prevTriggerDownState[hand] = false;
            g_handGestureSuppress[hand] = false;
            g_prevHandMenuDown[hand] = false;
            state.gripIsModifier = false;
            g_prevIsHand[hand] = state.isHand;
        }

        if (state.isHand && !state.systemGestureActive && hasAimFb) {
            const bool handMenuDown = (aimStateFb.status & XR_HAND_TRACKING_AIM_MENU_PRESSED_BIT_FB) != 0;
            if (handMenuDown && !g_prevHandMenuDown[hand]) {
                state.menuClicked = true;
            }
            g_prevHandMenuDown[hand] = handMenuDown;
        } else {
            g_prevHandMenuDown[hand] = false;
        }

        // Poll Exit Action
        XrActionStateGetInfo exitGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        exitGetInfo.action = g_exitAction;
        exitGetInfo.subactionPath = subactionPaths[hand];
        XrActionStateBoolean exitState{XR_TYPE_ACTION_STATE_BOOLEAN};
        if (xrGetActionStateBoolean(g_session, &exitGetInfo, &exitState) == XR_SUCCESS) {
            if (exitState.isActive && exitState.changedSinceLastSync && exitState.currentState) {
                LOGD("Exit action triggered, requesting session exit");
                xr_session_request_exit();
            }
        }

        // Check if this hand is active / tracking aim ray
        XrActionStateGetInfo aimGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        aimGetInfo.action = g_aimPoseAction;
        aimGetInfo.subactionPath = subactionPaths[hand];
        XrActionStatePose aimState{XR_TYPE_ACTION_STATE_POSE};
        xrGetActionStatePose(g_session, &aimGetInfo, &aimState);

        // S0290 (owner feedback round 2 2026-05-22): only mark hand active when we actually
        // have a valid aim pose this frame. Previously state.active was set on aimState.isActive
        // alone - but isActive can be true while xrLocateSpace fails or returns invalid flags,
        // in which case the ray downstream used a stale or zero-pose and appeared at random
        // positions. Tracking-lost = no ray rendered.
        if (aimState.isActive && !state.systemGestureActive && (!state.isHand || !hasAimFb || aimValidFb)) {
            XrSpace aimSpace = (hand == 0) ? g_leftAimSpace : g_rightAimSpace;
            if (aimSpace != XR_NULL_HANDLE) {
                XrSpaceLocation aimLoc{XR_TYPE_SPACE_LOCATION};
                XrResult locR = xrLocateSpace(aimSpace, baseSpace, predictedTime, &aimLoc);
                if (XR_SUCCEEDED(locR) && (aimLoc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) &&
                    (aimLoc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) {
                    state.pointerPose = aimLoc.pose;
                    state.active = true;
                }
            }
        }
        if (state.isHand && !state.systemGestureActive && !state.active && aimValidFb) {
            state.pointerPose = aimStateFb.aimPose;
            state.active = true;
        }

        XrActionStateGetInfo gripPoseGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        gripPoseGetInfo.action = g_gripPoseAction;
        gripPoseGetInfo.subactionPath = subactionPaths[hand];
        XrActionStatePose gripPoseState{XR_TYPE_ACTION_STATE_POSE};
        if (xrGetActionStatePose(g_session, &gripPoseGetInfo, &gripPoseState) == XR_SUCCESS && gripPoseState.isActive) {
            XrSpace gripSpace = (hand == 0) ? g_leftGripSpace : g_rightGripSpace;
            if (gripSpace != XR_NULL_HANDLE) {
                XrSpaceLocation gripLoc{XR_TYPE_SPACE_LOCATION};
                XrResult gripLocR = xrLocateSpace(gripSpace, baseSpace, predictedTime, &gripLoc);
                if (XR_SUCCEEDED(gripLocR) && (gripLoc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) &&
                    (gripLoc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) {
                    state.gripPose = gripLoc.pose;
                    state.gripPoseActive = true;
                }
            }
        }

        // Poll Select (Trigger / Pinch) Action even when aim pose is temporarily inactive.
        XrActionStateGetInfo selectGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        selectGetInfo.action = (hand == 0) ? g_prevAction : g_nextAction;
        selectGetInfo.subactionPath = subactionPaths[hand];
        XrActionStateFloat selectState{XR_TYPE_ACTION_STATE_FLOAT};
        if (xrGetActionStateFloat(g_session, &selectGetInfo, &selectState) == XR_SUCCESS && selectState.isActive) {
            state.triggerValue = selectState.currentState;
            if (state.isHand && (state.systemGestureActive || g_handGestureSuppress[hand])) {
                if (!state.systemGestureActive && selectState.currentState < 0.2f) {
                    g_handGestureSuppress[hand] = false;
                }
                g_prevTriggerDownState[hand] = false;
            } else if (state.isHand && hasAimFb && !aimValidFb) {
                g_prevTriggerDownState[hand] = false;
            } else {
                const bool isDown = state.isHand
                    ? (g_prevTriggerDownState[hand]
                        ? (selectState.currentState >= 0.3f)
                        : (selectState.currentState >= 0.7f))
                    : (selectState.currentState >= 0.4f);
                state.triggerClicked = (isDown && !g_prevTriggerDownState[hand]);
                state.triggerDown = isDown;
                g_prevTriggerDownState[hand] = isDown;
            }
        } else {
            if (!state.systemGestureActive) {
                g_handGestureSuppress[hand] = false;
            }
            g_prevTriggerDownState[hand] = false;
        }

        // Poll Grip Action
        XrActionStateGetInfo gripGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        gripGetInfo.action = g_gripAction;
        gripGetInfo.subactionPath = subactionPaths[hand];
        XrActionStateFloat gripState{XR_TYPE_ACTION_STATE_FLOAT};
        if (!state.systemGestureActive &&
            xrGetActionStateFloat(g_session, &gripGetInfo, &gripState) == XR_SUCCESS &&
            gripState.isActive) {
            state.gripDown = (gripState.currentState >= 0.4f);
            // S1240: the modifier latch lives exactly as long as the hold that set it.
            if (!state.gripDown) {
                state.gripIsModifier = false;
            }
        } else {
            state.gripIsModifier = false;
        }

        // S1271: poll the left menu button. changedSinceLastSync + currentState is the rising
        // edge - one click per press, never one per frame while held (the exit action above is
        // the shipped precedent of this shape).
        if (hand == 0 && g_menuAction != XR_NULL_HANDLE) {
            XrActionStateGetInfo menuGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
            menuGetInfo.action = g_menuAction;
            menuGetInfo.subactionPath = subactionPaths[hand];
            XrActionStateBoolean menuState{XR_TYPE_ACTION_STATE_BOOLEAN};
            if (xrGetActionStateBoolean(g_session, &menuGetInfo, &menuState) == XR_SUCCESS) {
                if (menuState.isActive && menuState.changedSinceLastSync && menuState.currentState) {
                    state.menuClicked = true;
                }
            }
        }

        if (g_backAction != XR_NULL_HANDLE) {
            XrActionStateGetInfo backGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
            backGetInfo.action = g_backAction;
            backGetInfo.subactionPath = subactionPaths[hand];
            XrActionStateBoolean backState{XR_TYPE_ACTION_STATE_BOOLEAN};
            if (xrGetActionStateBoolean(g_session, &backGetInfo, &backState) == XR_SUCCESS) {
                state.backClicked =
                    backState.isActive && backState.changedSinceLastSync && backState.currentState;
            }
        }

        // Poll Thumbstick Action
        XrActionStateGetInfo stickGetInfo{XR_TYPE_ACTION_STATE_GET_INFO};
        stickGetInfo.action = g_thumbstickAction;
        stickGetInfo.subactionPath = subactionPaths[hand];
        XrActionStateVector2f stickState{XR_TYPE_ACTION_STATE_VECTOR2F};
        if (xrGetActionStateVector2f(g_session, &stickGetInfo, &stickState) == XR_SUCCESS && stickState.isActive) {
            state.thumbstickX = stickState.currentState.x;
            state.thumbstickY = stickState.currentState.y;
        }
    }
}

void xr_input_apply_haptic(int hand, float durationSeconds, float frequency, float amplitude) {
    if (!pfnApplyHapticFeedback || g_hapticAction == XR_NULL_HANDLE) return;

    XrPath subactionPath = XR_NULL_PATH;
    if (hand == 0) {
        xrStringToPath(g_instance, "/user/hand/left", &subactionPath);
    } else {
        xrStringToPath(g_instance, "/user/hand/right", &subactionPath);
    }

    XrHapticActionInfo actionInfo{XR_TYPE_HAPTIC_ACTION_INFO};
    actionInfo.action = g_hapticAction;
    actionInfo.subactionPath = subactionPath;

    XrHapticVibration vibration{XR_TYPE_HAPTIC_VIBRATION};
    vibration.duration = static_cast<XrDuration>(durationSeconds * 1e9f); // convert to nanoseconds
    vibration.frequency = frequency;
    vibration.amplitude = amplitude;

    XrResult r = pfnApplyHapticFeedback(g_session, &actionInfo, reinterpret_cast<const XrHapticBaseHeader*>(&vibration));
    if (XR_FAILED(r)) {
        LOGW("xrApplyHapticFeedback failed: %d", (int)r);
    }
}

void xr_input_shutdown() {
    LOGD("xr_input_shutdown: tearing down XR input system");

    // Clean up spaces
    if (g_leftAimSpace != XR_NULL_HANDLE) {
        xrDestroySpace(g_leftAimSpace);
        g_leftAimSpace = XR_NULL_HANDLE;
    }
    if (g_rightAimSpace != XR_NULL_HANDLE) {
        xrDestroySpace(g_rightAimSpace);
        g_rightAimSpace = XR_NULL_HANDLE;
    }
    if (g_leftGripSpace != XR_NULL_HANDLE) {
        xrDestroySpace(g_leftGripSpace);
        g_leftGripSpace = XR_NULL_HANDLE;
    }
    if (g_rightGripSpace != XR_NULL_HANDLE) {
        xrDestroySpace(g_rightGripSpace);
        g_rightGripSpace = XR_NULL_HANDLE;
    }

    // Clean up trackers (Step 01.3)
    if (pfnDestroyHandTrackerEXT) {
        if (g_leftHandTracker != XR_NULL_HANDLE) {
            pfnDestroyHandTrackerEXT(g_leftHandTracker);
            g_leftHandTracker = XR_NULL_HANDLE;
        }
        if (g_rightHandTracker != XR_NULL_HANDLE) {
            pfnDestroyHandTrackerEXT(g_rightHandTracker);
            g_rightHandTracker = XR_NULL_HANDLE;
        }
    }

    // Clean up Action Set
    if (g_actionSet != XR_NULL_HANDLE) {
        xrDestroyActionSet(g_actionSet);
        g_actionSet = XR_NULL_HANDLE;
        g_exitAction = XR_NULL_HANDLE;
        g_prevAction = XR_NULL_HANDLE;
        g_nextAction = XR_NULL_HANDLE;
        g_gripAction = XR_NULL_HANDLE;
        g_thumbstickAction = XR_NULL_HANDLE;
        g_menuAction = XR_NULL_HANDLE;
        g_backAction = XR_NULL_HANDLE;
        g_aimPoseAction = XR_NULL_HANDLE;
        g_gripPoseAction = XR_NULL_HANDLE;
        g_hapticAction = XR_NULL_HANDLE;
    }

    pfnCreateHandTrackerEXT = nullptr;
    pfnDestroyHandTrackerEXT = nullptr;
    pfnLocateHandJointsEXT = nullptr;
    pfnApplyHapticFeedback = nullptr;
}

} // namespace fms::xr
