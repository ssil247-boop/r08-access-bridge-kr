package com.anezium.r08accessbridge

import android.content.Context
import android.content.Intent
import com.anezium.r08bridgeprotocol.BridgeProtocol

object LocalSelfArmStatus {
    const val ACTION_CHANGED = "com.anezium.r08accessbridge.LOCAL_SELF_ARM_STATUS"

    private const val KEY_STATE = "local_self_arm_state"
    private const val KEY_MESSAGE = "local_self_arm_message"
    private const val KEY_ERROR = "local_self_arm_error"
    private const val KEY_UPDATED_AT = "local_self_arm_updated_at"

    @JvmStatic
    fun reportSimple(context: Context, setupState: String) {
        report(context, setupState = setupState)
    }

    @JvmStatic
    fun report(
        context: Context,
        setupState: String,
        wifiIp: String = "",
        adbPairCode: String = "",
        adbPairHost: String = "",
        adbPairPort: Int = 0,
        adbConnectPort: Int = 0,
        errorMessage: String = "",
    ) {
        val message = label(setupState, adbPairPort, adbConnectPort, errorMessage)
        context.applicationContext
            .getSharedPreferences(BridgeProtocol.PREFS_BRIDGE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, setupState)
            .putString(KEY_MESSAGE, message)
            .putString(KEY_ERROR, errorMessage)
            .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
            .apply()
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_CHANGED)
                    .setPackage(context.packageName)
                    .putExtra("state", setupState)
                    .putExtra("message", message)
                    .putExtra("wifiIp", wifiIp)
                    .putExtra("adbPairCodePresent", adbPairCode.isNotBlank())
                    .putExtra("adbPairHost", adbPairHost)
                    .putExtra("adbPairPort", adbPairPort)
                    .putExtra("adbConnectPort", adbConnectPort),
            )
        }
    }

    @JvmStatic
    fun summary(context: Context): String =
        context.applicationContext
            .getSharedPreferences(BridgeProtocol.PREFS_BRIDGE, Context.MODE_PRIVATE)
            .getString(KEY_MESSAGE, "")
            .orEmpty()

    @JvmStatic
    fun state(context: Context): String =
        context.applicationContext
            .getSharedPreferences(BridgeProtocol.PREFS_BRIDGE, Context.MODE_PRIVATE)
            .getString(KEY_STATE, "")
            .orEmpty()

    private fun label(
        setupState: String,
        adbPairPort: Int,
        adbConnectPort: Int,
        errorMessage: String,
    ): String =
        when (setupState) {
            "requested" -> "혼자 연결: 시작"
            "api_30_required" -> "혼자 연결: 안드로이드 11 이상 필요"
            "accessibility_service_needed" -> "먼저 접근성을 켜세요"
            "starting_wireless_debugging_setup" -> "혼자 연결: 설정 여는 중"
            "enabling_wifi" -> "혼자 연결: Wi-Fi 켜는 중"
            "wifi_on" -> "혼자 연결: Wi-Fi 켜짐"
            "waiting_for_settings" -> "혼자 연결: 설정 화면 기다리는 중"
            "developer_options_disabled" -> "혼자 연결: 개발자 옵션 켜는 중"
            "opening_developer_options" -> "혼자 연결: 개발자 옵션 여는 중"
            "enabling_developer_options" -> "혼자 연결: 빌드 번호 누르는 중"
            "searching_build_number" -> "혼자 연결: 빌드 번호 찾는 중"
            "developer_options_manual_step_needed" -> "혼자 연결: 개발자 옵션이 필요합니다"
            "opening_wireless_debugging" -> "혼자 연결: 무선 디버깅 여는 중"
            "searching_wireless_debugging" -> "혼자 연결: 무선 디버깅 찾는 중"
            "turning_wireless_debugging_on" -> "혼자 연결: 무선 디버깅 켜는 중"
            "confirming_wireless_debugging" -> "혼자 연결: 무선 디버깅 확인 중"
            "wireless_debugging_open" -> portLabel("혼자 연결: 무선 디버깅 열림", adbConnectPort)
            "wireless_debugging_on" -> portLabel("혼자 연결: 무선 디버깅 켜짐", adbConnectPort)
            "opening_pairing_code" -> "혼자 연결: 페어링 코드 여는 중"
            "waiting_for_pairing_code" -> "혼자 연결: 페어링 코드 기다리는 중"
            "searching_pairing_code" -> "혼자 연결: 페어링 코드 찾는 중"
            "pairing_ready" -> portLabel("혼자 연결: 페어링 코드 준비됨", adbPairPort)
            "self_pairing_started" -> "혼자 연결: 로컬 ADB 페어링 중"
            "self_pairing_failed" -> "혼자 연결 실패: " + errorMessage.ifBlank { "로컬 ADB 페어링 실패" }
            "wireless_bootstrap_complete" -> "혼자 연결 완료"
            // Maintenance self-arm (boot / app launch / accessibility reconnect) outcomes.
            "auto_rearm_complete" -> "혼자 연결 완료 (자동 재연결)"
            "nexus_rearm_pending" -> "Nexus 대기: 필요하면 Nexus를 업데이트하거나 혼자 연결하세요"
            "wifi_rearm_pending" -> "Wi-Fi 대기: 연결되면 도우미를 다시 시작합니다"
            "usb_debugging_off" -> "Hi Rokid 설정에서 USB 디버깅을 켜세요"
            "adb_key_missing" -> "혼자 연결 필요: 혼자 연결 (폰 없이)를 누르세요"
            "adb_loopback_unreachable" -> "혼자 연결 필요: ADB 루프백에 닿지 않습니다"
            "wireless_adb_unreachable" -> "혼자 연결 필요: 무선 ADB 실패, 혼자 연결 (폰 없이)를 누르세요"
            "bootstrap_rearm_failed" -> "혼자 연결 필요: 도우미가 멈췄습니다, 다시 눌러 주세요"
            "pairing_code_expired" -> "혼자 연결 실패: 페어링 코드가 만료됐습니다"
            "wifi_enable_timeout" -> "혼자 연결 실패: Wi-Fi가 켜지지 않았습니다"
            "wireless_setup_timeout" -> "혼자 연결 실패: 설정 시간이 초과됐습니다"
            "wireless_debugging_manual_step_needed" -> "혼자 연결: 설정에서 한 번 눌러야 합니다"
            else -> "혼자 연결: " + setupState.replace('_', ' ')
        }

    private fun portLabel(prefix: String, port: Int): String =
        if (port > 0) "$prefix :$port" else prefix
}
