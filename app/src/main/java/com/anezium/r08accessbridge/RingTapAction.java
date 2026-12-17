package com.anezium.r08accessbridge;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import com.anezium.r08bridgeprotocol.BridgeProtocol;

enum RingTapAction {
    NONE("none", "동작 없음", "이 탭 횟수는 무시합니다", "동작 없음"),
    LAUNCH_APP("launch_app", "앱 실행", "설치된 앱을 골라 엽니다", "앱 실행"),
    AI_ASSIST("ai_assist", "Rokid AI", "AI 어시스턴트 화면을 엽니다", "Rokid AI"),
    NEXUS_LAUNCHER("nexus_launcher", "Nexus 런처", "Rokid Nexus HUD 런처를 켜고 끕니다", "Nexus 런처"),
    HI_ROKID_SHORTCUT(BridgeProtocol.ACTION_HI_ROKID_SHORTCUT, "Hi Rokid 단축키", "폰 브리지로 실제 두 손가락 AI 단축키를 실행합니다", "Hi 단축키"),
    TAKE_PHOTO("take_photo", "사진 찍기", "일반 카메라로 사진을 찍습니다", "사진 찍기"),
    VIDEO_RECORD_TOGGLE("toggle_video", "동영상 녹화", "동영상을 켜고 다음 트리거에 멈춥니다", "동영상"),
    AUDIO_RECORD_TOGGLE("toggle_audio", "녹음", "녹음을 켜고 다음 트리거에 멈춥니다", "녹음"),
    AR_SCREENSHOT("ar_screenshot", "AR 캡처", "AR/HUD 화면을 캡처합니다", "AR 캡처"),
    AR_RECORD_TOGGLE("toggle_ar_record", "AR 동영상", "AR 동영상을 켜고 다음 트리거에 멈춥니다", "AR 동영상");

    private static final String NEXUS_PACKAGE = "com.anezium.rokidbus.glasses";
    private static final String NEXUS_LAUNCHER_ACTION = "com.anezium.rokidbus.glasses.action.OPEN_LAUNCHER";

    private final String id;
    private final String title;
    private final String detail;
    private final String feedback;

    RingTapAction(String id, String title, String detail, String feedback) {
        this.id = id;
        this.title = title;
        this.detail = detail;
        this.feedback = feedback;
    }

    String id() {
        return id;
    }

    String title() {
        return title;
    }

    String detail() {
        return detail;
    }

    String feedback() {
        return feedback;
    }

    String feedback(Context context) {
        switch (this) {
            case HI_ROKID_SHORTCUT:
                return PrivilegedShortcutBridge.isArmed(context) ? feedback : "폰 브리지 준비";
            case AI_ASSIST:
                if (RokidSystemActions.sceneCommandsAvailable() || RingControlAccessibilityService.nativeRecordingReady()
                        || PrivilegedShortcutBridge.supportsAiKey(context)) {
                    return feedback;
                }
                return PrivilegedShortcutBridge.isArmed(context) ? "폰 브리지 다시 준비" : "폰 브리지 준비";
            case TAKE_PHOTO:
                return RokidSystemActions.sceneCommandsAvailable()
                        || RingControlAccessibilityService.nativeRecordingReady()
                        || PrivilegedShortcutBridge.supportsFunctionKeys(context) ? feedback : "폰 브리지 다시 준비";
            case VIDEO_RECORD_TOGGLE:
                if (!RokidSystemActions.sceneCommandsAvailable()) {
                    return feedback;
                }
                return RingActionMappings.isVideoRecordingRequested(context) ? "동영상 중지 요청" : "동영상 시작 요청";
            case AR_SCREENSHOT:
                return RokidSystemActions.sceneCommandsAvailable() ? feedback : "펌웨어가 AR 캡처를 막음";
            case AR_RECORD_TOGGLE:
                if (!RokidSystemActions.sceneCommandsAvailable()) {
                    return "펌웨어가 AR 캡처를 막음";
                }
                return RingActionMappings.isArRecordingRequested(context) ? "AR 동영상 중지 요청" : "AR 동영상 시작 요청";
            default:
                return feedback;
        }
    }

    boolean execute(Context context, AccessibilityNavigator navigator) {
        switch (this) {
            case LAUNCH_APP:
                return false;
            case AI_ASSIST:
                if (RokidSystemActions.openAiAssist(context)) {
                    return true;
                }
                if (navigator != null && RokidSystemActions.sceneCommandsAvailable()) {
                    navigator.longPress();
                    return true;
                }
                return false;
            case NEXUS_LAUNCHER:
                try {
                    context.getPackageManager().getPackageInfo(NEXUS_PACKAGE, 0);
                } catch (PackageManager.NameNotFoundException e) {
                    return false;
                }
                context.sendBroadcast(new Intent(NEXUS_LAUNCHER_ACTION).setPackage(NEXUS_PACKAGE));
                return true;
            case HI_ROKID_SHORTCUT:
                if (PrivilegedShortcutBridge.requestHiRokidShortcut(context)) {
                    return true;
                }
                return RokidSystemActions.sceneCommandsAvailable() && RokidSystemActions.openAiAssist(context);
            case TAKE_PHOTO:
                return RokidSystemActions.takePhoto(context);
            case VIDEO_RECORD_TOGGLE:
                return toggleVideoRecord(context);
            case AUDIO_RECORD_TOGGLE:
                return RingControlAccessibilityService.toggleNativeRecording(true);
            case AR_SCREENSHOT:
                return RokidSystemActions.takeArScreenshot(context);
            case AR_RECORD_TOGGLE:
                return toggleArRecord(context);
            case NONE:
            default:
                return true;
        }
    }

    boolean execute(Context context, AccessibilityNavigator navigator, String launchPackage) {
        if (this == LAUNCH_APP) {
            return launchApp(context, launchPackage);
        }
        return execute(context, navigator);
    }

    private boolean launchApp(Context context, String launchPackage) {
        if (launchPackage == null) {
            return false;
        }
        String packageName = launchPackage.trim();
        if (packageName.isEmpty()) {
            return false;
        }
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(packageName);
        if (intent == null) {
            return false;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean toggleVideoRecord(Context context) {
        if (!RokidSystemActions.sceneCommandsAvailable()) {
            RingActionMappings.setVideoRecordingRequested(context, false);
            return RingControlAccessibilityService.toggleNativeRecording(false);
        }
        boolean start = !RingActionMappings.isVideoRecordingRequested(context);
        boolean sent = start
                ? RokidSystemActions.startVideoRecord(context)
                : RokidSystemActions.stopVideoRecord(context);
        if (sent) {
            RingActionMappings.setVideoRecordingRequested(context, start);
        }
        return sent;
    }

    private boolean toggleArRecord(Context context) {
        boolean start = !RingActionMappings.isArRecordingRequested(context);
        boolean sent = start
                ? RokidSystemActions.startArRecord(context)
                : RokidSystemActions.stopArRecord(context);
        if (sent) {
            RingActionMappings.setArRecordingRequested(context, start);
        }
        return sent;
    }

    static RingTapAction fromId(String id, RingTapAction fallback) {
        if (id == null) {
            return fallback;
        }
        if ("start_video".equals(id) || "stop_video".equals(id)) {
            return VIDEO_RECORD_TOGGLE;
        }
        if ("start_ar_record".equals(id) || "stop_ar_record".equals(id)) {
            return AR_RECORD_TOGGLE;
        }
        for (RingTapAction action : values()) {
            if (action.id.equals(id)) {
                return action;
            }
        }
        return fallback;
    }
}
