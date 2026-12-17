package com.anezium.r08accessbridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.anezium.ringhealth.HealthSample;
import com.anezium.ringhealth.HealthBackupResult;
import com.anezium.ringhealth.PeriodicSyncPolicy;
import com.anezium.ringhealth.RingHealthBackend;
import com.anezium.ringhealth.RingHealthSnapshot;
import com.anezium.ringhealth.SleepSession;
import com.anezium.ringhealth.domain.AutoMeasurementSettings;
import com.anezium.ringhealth.domain.ConnectionState;
import com.anezium.ringhealth.domain.HealthMetric;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MainActivity extends Activity implements RingHealthBackend.Listener {
    private static final String TAG = "R08Activity";
    private static final String EXTRA_PROBE_APP_TYPE = "probe_app_type";
    private static final String EXTRA_EXIT_AFTER_PROBE = "exit_after_probe";
    private static final long NAV_DEBOUNCE_MS = 220L;
    private static final long SELECT_BOUNCE_IGNORE_MS = 120L;
    private static final long DOUBLE_SELECT_MAX_MS = 650L;
    private static final long SINGLE_SELECT_DELAY_MS = DOUBLE_SELECT_MAX_MS + 50L;

    private final List<View> actionViews = new ArrayList<>();
    private final Set<View> passiveFocusViews = new HashSet<>();
    private final ArrayDeque<Screen> backStack = new ArrayDeque<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private AccessBridgeHealthBackend activityBleController;
    private RingHealthSnapshot healthSnapshot;
    private HealthMetric selectedHealthMetric;
    private long selectedSleepSessionId = -1L;
    private HealthChartRange healthChartRange = HealthChartRange.LAST_12_HOURS;
    private int stepChartDays = 7;
    private boolean healthListenerRegistered;
    private boolean syncAttemptedThisVisit;
    private String syncSessionResult;
    private boolean healthBackupBusy;
    private String healthBackupStatus = "준비됨";
    private final Runnable healthProgressTick = new Runnable() {
        @Override public void run() {
            if (screen == Screen.HEALTH_METRIC && healthSnapshot != null
                    && healthSnapshot.activeMeasurement == selectedHealthMetric) {
                render();
                mainHandler.postDelayed(this, 500L);
            }
        }
    };
    private LinearLayout content;
    private ScrollView scrollView;
    private Screen screen = Screen.HOME;
    private MappingTarget pendingLaunchAppTarget;
    private long lastNavAt;
    private int lastNavDirection;
    private long pendingSelectAt;
    private Runnable pendingSelect;
    private int selectedActionIndex;
    private boolean localSelfArmStatusReceiverRegistered;
    private AppUpdateController updates;
    private AppUpdateController.Phase lastUpdatePhase;
    private TextView updateSummary;
    private final AppUpdateController.Listener updateListener = this::onUpdateChanged;

    private final BroadcastReceiver localSelfArmStatusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            render();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean fastDefaultApplied = RingControlAccessibilityService.ensureFastModeDefault(this);
        PrivilegedShortcutBridge.ensureReady(this);
        CxrBootstrapBridge.start(this);
        SelfArmController.armOnLaunch(this);
        requestRuntimePermissions();
        setContentView(buildView());
        updates = AppUpdateController.get(this);
        showHome();
        updates.check(false);
        if (fastDefaultApplied && isAccessibilityEnabled()) {
            sendServiceCommand(RingControlAccessibilityService.COMMAND_CONFIGURE_GESTURE);
        }
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerLocalSelfArmStatusReceiver();
        updates.addListener(updateListener);
        if (!healthListenerRegistered) {
            activityBleController = AccessBridgeHealthRuntime.repository(this);
            activityBleController.addListener(this);
            activityBleController.start();
            healthListenerRegistered = true;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncMeasurementScreenAwake();
        requestRingBatteryRefresh();
        render();
    }

    @Override
    protected void onStop() {
        updates.removeListener(updateListener);
        applyMeasurementScreenAwake(this, false);
        unregisterLocalSelfArmStatusReceiver();
        if (activityBleController != null && healthListenerRegistered) {
            activityBleController.removeListener(this);
            healthListenerRegistered = false;
        }
        mainHandler.removeCallbacks(healthProgressTick);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        activityBleController = null;
        clearPendingSelect();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    @Override
    public void onSnapshot(RingHealthSnapshot snapshot) {
        healthSnapshot = snapshot;
        syncMeasurementScreenAwake();
        if (syncAttemptedThisVisit) {
            if (!snapshot.syncing && syncSessionResult == null
                    && isManualSyncTerminal(snapshot.syncStatus)) {
                syncSessionResult = snapshot.syncStatus.contains("완료") ? "성공" : "오류";
            }
        }
        if (screen == Screen.HEALTH || screen == Screen.HEALTH_METRIC
                || screen == Screen.HEALTH_INTERVAL || screen == Screen.HEALTH_AUTOSYNC
                || screen == Screen.HEALTH_STEPS
                || screen == Screen.HEALTH_SLEEP || screen == Screen.HEALTH_SLEEP_DETAIL
                || screen == Screen.HEALTH_BACKUP) {
            render();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 42 && activityBleController != null) {
            activityBleController.onPermissionsChanged();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (handleNavigationKey(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            navigateBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private boolean handleNavigationKey(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (!isNavigationKey(keyCode)) {
            return false;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true;
        }
        if (event.getRepeatCount() > 0) {
            return true;
        }
        Log.d(TAG, "Navigation key code=" + keyCode + " screen=" + screen);
        if (isBackKey(keyCode)) {
            navigateBack();
            return true;
        }
        if (isNextKey(keyCode)) {
            clearPendingSelect();
            focusRelativeDebounced(1);
            return true;
        }
        if (isPreviousKey(keyCode)) {
            clearPendingSelect();
            focusRelativeDebounced(-1);
            return true;
        }
        if (isSelectKey(keyCode)) {
            View target = currentAction();
            if (target != null) {
                handleSelect(target);
            }
            return true;
        }
        return false;
    }

    private View buildView() {
        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setBackgroundColor(Color.BLACK);
        scrollView.setFocusable(false);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(18), dp(10), dp(18), dp(10));

        scrollView.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        return scrollView;
    }

    private void showHome() {
        backStack.clear();
        setScreen(Screen.HOME);
    }

    private void showModes() {
        navigateTo(Screen.MODES);
    }

    private void showMapping() {
        navigateTo(Screen.MAPPING);
    }

    private void showTripleTapMapping() {
        navigateTo(Screen.TRIPLE_TAP_MAPPING);
    }

    private void showQuadrupleTapMapping() {
        navigateTo(Screen.QUADRUPLE_TAP_MAPPING);
    }

    private void showOneTapSwipeUpMapping() {
        navigateTo(Screen.ONE_TAP_SWIPE_UP_MAPPING);
    }

    private void showOneTapSwipeDownMapping() {
        navigateTo(Screen.ONE_TAP_SWIPE_DOWN_MAPPING);
    }

    private void showTwoTapSwipeUpMapping() {
        navigateTo(Screen.TWO_TAP_SWIPE_UP_MAPPING);
    }

    private void showTwoTapSwipeDownMapping() {
        navigateTo(Screen.TWO_TAP_SWIPE_DOWN_MAPPING);
    }

    private void showLaunchAppPicker(MappingTarget target) {
        pendingLaunchAppTarget = target;
        navigateTo(Screen.LAUNCH_APP_PICKER);
    }

    private void showSystem() {
        navigateTo(Screen.SYSTEM);
    }

    private void showHealth() {
        syncAttemptedThisVisit = false;
        syncSessionResult = null;
        navigateTo(Screen.HEALTH);
    }

    private void showHealthMetric(HealthMetric metric) {
        selectedHealthMetric = metric;
        healthChartRange = HealthChartRange.LAST_12_HOURS;
        navigateTo(Screen.HEALTH_METRIC);
    }

    private void showHealthInterval() {
        navigateTo(Screen.HEALTH_INTERVAL);
    }

    private void showHealthAutosync() {
        navigateTo(Screen.HEALTH_AUTOSYNC);
    }

    private void showHealthSteps() {
        stepChartDays = 7;
        navigateTo(Screen.HEALTH_STEPS);
    }

    private void showHealthSleep() {
        navigateTo(Screen.HEALTH_SLEEP);
    }

    private void showHealthSleepDetail(SleepSession session) {
        selectedSleepSessionId = session.id();
        navigateTo(Screen.HEALTH_SLEEP_DETAIL);
    }

    private void showHealthBackup() {
        navigateTo(Screen.HEALTH_BACKUP);
    }

    private void showForgetConfirm() {
        navigateTo(Screen.FORGET_CONFIRM);
    }

    private void showProbe() {
        navigateTo(Screen.PROBE);
    }

    private void navigateTo(Screen target) {
        if (screen != target) {
            backStack.push(screen);
        }
        setScreen(target);
    }

    private void setScreen(Screen target) {
        screen = target;
        selectedActionIndex = 0;
        render();
    }

    private void render() {
        if (content == null) {
            return;
        }
        content.removeAllViews();
        updateSummary = null;
        actionViews.clear();
        passiveFocusViews.clear();
        addHeader();

        switch (screen) {
            case HOME:
                action(R.string.action_pair_reconnect, R.string.detail_pair_reconnect,
                        v -> pairOrReconnect());
                action(R.string.action_self_arm_no_phone, R.string.detail_self_arm_no_phone,
                        v -> startLocalSelfArm());
                action(R.string.action_modes, R.string.detail_modes, v -> showModes());
                action(R.string.action_mapping, R.string.detail_mapping, v -> showMapping());
                action(R.string.action_system, R.string.detail_system, v -> showSystem());
                action("건강", "측정, 수면, 기록, 자동 측정, HUD",
                        v -> showHealth());
                action("업데이트", updates.release() == null ? "새 버전 확인" : "버전 " + updates.release().version + " 사용 가능",
                        v -> navigateTo(Screen.UPDATES));
                break;
            case UPDATES:
                renderUpdates();
                break;
            case MODES:
                action(getString(R.string.action_stable_mode), modeDetail(
                                RingModeSettings.isTouchMode(this) || RingModeSettings.isFastNavigationMode(this),
                                getString(R.string.detail_stable_mode)),
                        v -> enableStableMode());
                action(getString(R.string.action_fast_mode), modeDetail(
                                !RingModeSettings.isTouchMode(this) && !RingModeSettings.isFastNavigationMode(this),
                                getString(R.string.detail_fast_mode)),
                        v -> enableFastMode());
                action(getString(R.string.action_touch_fallback), modeDetail(
                                !RingModeSettings.isTouchMode(this),
                                getString(R.string.detail_touch_fallback)),
                        v -> enableTouchFallbackMode());
                action(getString(R.string.action_media_guard), mediaGuardDetail(),
                        v -> cycleMediaGuardMode());
                action(getString(R.string.action_show_ring_battery_indicator), ringBatteryIndicatorDetail(),
                        v -> toggleRingBatteryIndicator());
                action(R.string.action_probe_app_type, R.string.detail_probe_app_type, v -> showProbe());
                break;
            case MAPPING:
                action(getString(R.string.action_triple_tap), mappingSummary(MappingTarget.TRIPLE_TAP),
                        v -> showTripleTapMapping());
                action(getString(R.string.action_quadruple_tap), mappingSummary(MappingTarget.QUADRUPLE_TAP),
                        v -> showQuadrupleTapMapping());
                action(getString(R.string.action_one_tap_swipe_up), mappingSummary(MappingTarget.ONE_TAP_SWIPE_UP),
                        v -> showOneTapSwipeUpMapping());
                action(getString(R.string.action_one_tap_swipe_down), mappingSummary(MappingTarget.ONE_TAP_SWIPE_DOWN),
                        v -> showOneTapSwipeDownMapping());
                action(getString(R.string.action_two_tap_swipe_up), mappingSummary(MappingTarget.TWO_TAP_SWIPE_UP),
                        v -> showTwoTapSwipeUpMapping());
                action(getString(R.string.action_two_tap_swipe_down), mappingSummary(MappingTarget.TWO_TAP_SWIPE_DOWN),
                        v -> showTwoTapSwipeDownMapping());
                break;
            case TRIPLE_TAP_MAPPING:
                addMappingActions(MappingTarget.TRIPLE_TAP);
                break;
            case QUADRUPLE_TAP_MAPPING:
                addMappingActions(MappingTarget.QUADRUPLE_TAP);
                break;
            case ONE_TAP_SWIPE_UP_MAPPING:
                addMappingActions(MappingTarget.ONE_TAP_SWIPE_UP);
                break;
            case ONE_TAP_SWIPE_DOWN_MAPPING:
                addMappingActions(MappingTarget.ONE_TAP_SWIPE_DOWN);
                break;
            case TWO_TAP_SWIPE_UP_MAPPING:
                addMappingActions(MappingTarget.TWO_TAP_SWIPE_UP);
                break;
            case TWO_TAP_SWIPE_DOWN_MAPPING:
                addMappingActions(MappingTarget.TWO_TAP_SWIPE_DOWN);
                break;
            case LAUNCH_APP_PICKER:
                addLaunchAppPickerActions();
                break;
            case SYSTEM:
                action(R.string.action_accessibility, R.string.detail_accessibility,
                        v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
                action(R.string.action_wifi_settings, R.string.detail_wifi_settings,
                        v -> GlassesWifiSettings.enableThenOpen(this));
                action(R.string.action_app_settings, R.string.detail_app_settings, v -> openAppSettings());
                action(R.string.action_forget_r08, R.string.detail_forget_r08, v -> showForgetConfirm());
                break;
            case FORGET_CONFIRM:
                action(R.string.action_cancel, R.string.detail_cancel_forget, v -> navigateBack());
                action(R.string.action_confirm_forget, R.string.detail_confirm_forget, v -> {
                    forgetR08();
                    showHome();
                });
                break;
            case PROBE:
                action(R.string.action_stable_mode, R.string.detail_restore_fast_mode,
                        v -> enableStableMode());
                for (int appType = 0; appType <= 7; appType++) {
                    int value = appType;
                    action("AppType " + value, "R08을 설정하고 키코드를 기록합니다",
                            v -> probeAppType(value));
                }
                break;
            case HEALTH:
                renderHealthOverview();
                break;
            case HEALTH_METRIC:
                renderHealthMetric();
                break;
            case HEALTH_INTERVAL:
                renderHealthIntervals();
                break;
            case HEALTH_AUTOSYNC:
                renderHealthAutosync();
                break;
            case HEALTH_STEPS:
                renderHealthSteps();
                break;
            case HEALTH_SLEEP:
                renderHealthSleep();
                break;
            case HEALTH_SLEEP_DETAIL:
                renderHealthSleepDetail();
                break;
            case HEALTH_BACKUP:
                renderHealthBackup();
                break;
            default:
                break;
        }
        if (!actionViews.isEmpty() && selectedActionIndex >= actionViews.size()) {
            selectedActionIndex = actionViews.size() - 1;
        }
        scrollView.post(() -> focusAction(selectedActionIndex));
    }

    private void addHeader() {
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(topBar, fullWidth(dp(32)));

        TextView title = new TextView(this);
        title.setText(titleForScreen());
        title.setTextColor(Color.rgb(248, 250, 249));
        title.setTextSize(screen == Screen.FORGET_CONFIRM ? 19 : 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        topBar.addView(title, weighted(dp(30), 1f));

        TextView mode = new TextView(this);
        mode.setText(RingModeSettings.modeLabel(this));
        mode.setTextColor(modeColor());
        mode.setTextSize(11);
        mode.setTypeface(Typeface.DEFAULT_BOLD);
        mode.setGravity(Gravity.CENTER);
        mode.setBackground(modeOutline());
        LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(dp(82), dp(24));
        topBar.addView(mode, modeParams);

        TextView status = new TextView(this);
        status.setText(statusForScreen());
        status.setTextColor(Color.rgb(197, 218, 208));
        status.setTextSize(12);
        status.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(status, fullWidth(dp(24)));
    }

    private String titleForScreen() {
        switch (screen) {
            case MODES:
                return getString(R.string.title_modes);
            case MAPPING:
                return getString(R.string.title_mapping);
            case TRIPLE_TAP_MAPPING:
                return getString(R.string.title_triple_tap);
            case QUADRUPLE_TAP_MAPPING:
                return getString(R.string.title_quadruple_tap);
            case ONE_TAP_SWIPE_UP_MAPPING:
                return getString(R.string.title_one_tap_swipe_up);
            case ONE_TAP_SWIPE_DOWN_MAPPING:
                return getString(R.string.title_one_tap_swipe_down);
            case TWO_TAP_SWIPE_UP_MAPPING:
                return getString(R.string.title_two_tap_swipe_up);
            case TWO_TAP_SWIPE_DOWN_MAPPING:
                return getString(R.string.title_two_tap_swipe_down);
            case LAUNCH_APP_PICKER:
                return getString(R.string.title_launch_app_picker);
            case SYSTEM:
                return getString(R.string.title_system);
            case UPDATES:
                return "업데이트";
            case FORGET_CONFIRM:
                return getString(R.string.title_forget_confirm);
            case PROBE:
                return getString(R.string.title_probe_app_type);
            case HEALTH:
                return "건강";
            case HEALTH_METRIC:
                return selectedHealthMetric == null ? "건강" : healthMetricTitle(selectedHealthMetric);
            case HEALTH_INTERVAL:
                return "측정 주기";
            case HEALTH_AUTOSYNC:
                return "자동 동기화";
            case HEALTH_STEPS:
                return "걸음";
            case HEALTH_SLEEP:
                return "수면";
            case HEALTH_SLEEP_DETAIL:
                return "수면 상세";
            case HEALTH_BACKUP:
                return "백업";
            case HOME:
            default:
                return getString(R.string.app_name);
        }
    }

    private String statusForScreen() {
        if (screen == Screen.UPDATES) return "R08 액세스 브리지 " + updates.installedVersion();
        if (screen == Screen.FORGET_CONFIRM) {
            return getString(R.string.status_forget_confirm);
        }
        String service = getString(isAccessibilityEnabled() ? R.string.status_service_on : R.string.status_service_off);
        String localSelfArm = LocalSelfArmStatus.summary(this);
        if (!TextUtils.isEmpty(localSelfArm) && (screen == Screen.HOME || screen == Screen.SYSTEM)) {
            return service + " - " + localSelfArm;
        }
        switch (screen) {
            case MODES:
                return getString(R.string.status_modes, service);
            case MAPPING:
                return getString(R.string.status_mapping, service);
            case TRIPLE_TAP_MAPPING:
            case QUADRUPLE_TAP_MAPPING:
            case ONE_TAP_SWIPE_UP_MAPPING:
            case ONE_TAP_SWIPE_DOWN_MAPPING:
            case TWO_TAP_SWIPE_UP_MAPPING:
            case TWO_TAP_SWIPE_DOWN_MAPPING:
                return getString(R.string.status_mapping_select, service);
            case LAUNCH_APP_PICKER:
                return getString(R.string.status_launch_app_picker, service);
            case SYSTEM:
                return getString(R.string.status_system, service);
            case PROBE:
                return getString(R.string.status_probe_app_type, service);
            case HEALTH:
                return healthConnectionStatus();
            case HEALTH_METRIC:
                return healthChartRange.title() + " · 측정 설정";
            case HEALTH_INTERVAL:
                return "링 자동 측정 주기를 고릅니다";
            case HEALTH_AUTOSYNC:
                return "배터리를 살피며 건강 기록을 계속 동기화합니다";
            case HEALTH_STEPS:
                return "일별 합계 · 그래프를 눌러 7일/30일 전환";
            case HEALTH_SLEEP:
                return "밤잠과 낮잠 기록을 자동으로 모읍니다";
            case HEALTH_SLEEP_DETAIL:
                return "수면 단계와 시간을 자세히 봅니다";
            case HEALTH_BACKUP:
                return "건강 데이터를 계속 내보내고 가져옵니다";
            case HOME:
            default:
                return getString(R.string.status_home, service);
        }
    }

    private void renderUpdates() {
        updateSummary = new TextView(this);
        updateSummary.setText(updates.summary());
        updateSummary.setTextSize(17);
        updateSummary.setTextColor(Color.WHITE);
        updateSummary.setPadding(0, dp(10), 0, dp(12));
        content.addView(updateSummary, fullWidth(LinearLayout.LayoutParams.WRAP_CONTENT));
        if (updates.phase() == AppUpdateController.Phase.READY) {
            updateAction("install", "업데이트 설치", "안경에서 설치를 확인합니다", v -> installAppUpdate());
        } else if (!updates.busy() && updates.release() != null) {
            updateAction("download", "업데이트 내려받기", "버전 " + updates.release().version,
                    v -> updates.download());
        }
        if (!updates.busy()) {
            updateAction("check", "업데이트 확인", "GitHub 최신 릴리스를 확인합니다", v -> updates.check(true));
        } else if (updates.phase() == AppUpdateController.Phase.INSTALLING) {
            updateAction("cancel", "설치 취소", "업데이트 화면으로 돌아갑니다", v -> updates.cancelInstall());
        }
        updateAction("wifi", "Wi-Fi 설정", "업데이트를 받으려면 Wi-Fi에 연결하세요", v -> GlassesWifiSettings.enableThenOpen(this));
        updateAction("back", "뒤로", "R08 액세스 브리지로 돌아갑니다", v -> navigateBack());
    }

    private void updateAction(String id, String title, String detail, View.OnClickListener listener) {
        action(title, detail, listener);
        actionViews.get(actionViews.size() - 1).setTag("update:" + id);
    }

    private void installAppUpdate() {
        if (updates.canInstall()) {
            updates.install();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
            Toast.makeText(this, "R08에서 업데이트를 허용한 뒤 업데이트 설치를 누르세요", Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) {
            Toast.makeText(this, "앱 설정에서 업데이트 설치를 허용하세요", Toast.LENGTH_LONG).show();
        }
    }

    private void onUpdateChanged() {
        AppUpdateController.Phase phase = updates.phase();
        if (phase == lastUpdatePhase) {
            if (screen == Screen.UPDATES && updateSummary != null) updateSummary.setText(updates.summary());
            return;
        }
        boolean focusInstall = phase == AppUpdateController.Phase.READY
                && lastUpdatePhase == AppUpdateController.Phase.DOWNLOADING;
        lastUpdatePhase = phase;
        if (screen != Screen.UPDATES && screen != Screen.HOME) return;
        Object selected = selectedActionIndex < actionViews.size()
                ? actionViews.get(selectedActionIndex).getTag() : null;
        if (focusInstall) selectedActionIndex = 0;
        render();
        if (!focusInstall && selected != null) {
            for (int i = 0; i < actionViews.size(); i++) {
                if (selected.equals(actionViews.get(i).getTag())) { selectedActionIndex = i; break; }
            }
        }
    }

    private void renderHealthOverview() {
        RingHealthSnapshot snapshot = healthSnapshot;
        boolean ready = isHealthReady(snapshot);
        long lastSync = latestSyncTime(snapshot);
        boolean manualSyncQueued = snapshot != null && isManualSyncQueued(snapshot.syncStatus);
        String syncDetail = snapshot != null && (snapshot.syncing || manualSyncQueued)
                ? snapshot.syncStatus
                : "마지막 동기화: " + (lastSync > 0L
                        ? HealthValueFormatter.timestamp(lastSync) : "없음");
        if (syncSessionResult != null && (snapshot == null || !snapshot.syncing)) {
            syncDetail += " · " + syncSessionResult;
        }
        if (!ready && (snapshot == null || !snapshot.syncing)) {
            syncDetail += " · 링 " + (snapshot == null
                    ? "시작 중" : connectionStateLabel(snapshot.connectionState));
        }
        boolean syncEnabled = snapshot == null || !snapshot.syncing;
        healthAction("전체 동기화", syncDetail,
                snapshot != null && snapshot.syncing ? "…" : manualSyncQueued ? "대기" : "",
                v -> {
                    syncAttemptedThisVisit = true;
                    syncSessionResult = null;
                    activityBleController.synchronizeToday();
                    render();
                }, syncEnabled);

        addHealthMetricAction(HealthMetric.HEART_RATE);
        addHealthMetricAction(HealthMetric.SPO2);
        addHealthMetricAction(HealthMetric.TEMPERATURE);
        addHealthMetricAction(HealthMetric.HRV);
        addHealthMetricAction(HealthMetric.STRESS);

        int todaySteps = snapshot == null ? 0 : snapshot.todaySteps;
        String stepSync = snapshot == null || snapshot.lastStepSyncAt <= 0L
                ? "없음" : HealthValueFormatter.timestamp(snapshot.lastStepSyncAt);
        healthAction("걸음", "오늘 · 마지막 동기화: " + stepSync + " · 자정에 초기화",
                Integer.toString(todaySteps), v -> showHealthSteps(), true);

        SleepSession latestSleep = snapshot == null ? null : snapshot.latestSleep;
        String sleepDetail = latestSleep == null ? "아직 수면 기록이 없습니다"
                : SleepUiFormatter.sessionDetail(latestSleep);
        healthAction("수면", sleepDetail,
                latestSleep == null ? "--"
                        : SleepUiFormatter.duration(latestSleep.totalSleepMinutes()),
                v -> showHealthSleep(), true);

        boolean autosyncEnabled = snapshot != null
                ? snapshot.periodicSyncEnabled
                : RingHealthBackend.savedPeriodicSyncEnabled(this);
        long lastAutosync = snapshot != null
                ? snapshot.lastPeriodicSyncAt
                : RingHealthBackend.savedLastPeriodicSyncAt(this);
        healthAction("자동 동기화",
                "마지막 자동 동기화: " + (lastAutosync > 0L
                        ? HealthValueFormatter.timestamp(lastAutosync) : "없음"),
                autosyncEnabled ? "켜짐" : "꺼짐",
                v -> showHealthAutosync(), true);
        healthAction("백업", "건강 기록을 내보내거나 가져옵니다", "",
                v -> showHealthBackup(), true);
    }

    private void addHealthMetricAction(HealthMetric metric) {
        HealthSample sample = healthSnapshot == null ? null : healthSnapshot.latest.get(metric);
        String detail = sample == null ? "측정 기록 없음"
                : "마지막 측정 " + HealthValueFormatter.timestamp(sample.observedAtEpochMs());
        healthAction(healthMetricTitle(metric), detail,
                HealthValueFormatter.menu(this, metric, sample),
                v -> showHealthMetric(metric), true);
    }

    private void renderHealthMetric() {
        HealthMetric metric = selectedHealthMetric;
        if (metric == null) {
            navigateBack();
            return;
        }
        RingHealthSnapshot snapshot = healthSnapshot;
        boolean active = snapshot != null && snapshot.activeMeasurement == metric;
        boolean ready = isHealthReady(snapshot);
        boolean supported = snapshot == null || snapshot.capabilities.supportsManual(metric);
        boolean measureEnabled = active || (ready && supported && !snapshot.syncing
                && snapshot.activeMeasurement == null);
        String measureTitle = active ? "움직이지 마세요" : "지금 측정";
        String measureDetail = active ? measurementRemaining(snapshot)
                : supported ? healthMetricTitle(metric) + " 측정을 시작합니다"
                : "연결된 링이 지원하지 않습니다";
        healthAction(measureTitle, measureDetail,
                active ? measurementTimer(snapshot) : "",
                v -> {
                    if (healthSnapshot != null && healthSnapshot.activeMeasurement == metric) {
                        activityBleController.cancelMeasurement("Cancelled");
                    } else {
                        applyMeasurementScreenAwake(this, true);
                        activityBleController.measure(metric);
                    }
                }, measureEnabled);
        if (active) addMeasurementProgress(snapshot);

        HealthSample latest = snapshot == null ? null : snapshot.latest.get(metric);
        String latestDetail = latest == null ? "저장된 측정 기록이 없습니다"
                : HealthValueFormatter.timestamp(latest.observedAtEpochMs())
                        + " · " + (latest.source() == HealthSample.Source.MANUAL ? "직접 측정" : "기록");
        healthInfoRow("최근 측정", latestDetail,
                HealthValueFormatter.menu(this, metric, latest));

        TextView chartTitle = new TextView(this);
        chartTitle.setText(healthChartRange.title());
        chartTitle.setTextColor(Color.rgb(248, 250, 249));
        chartTitle.setTextSize(14);
        chartTitle.setTypeface(Typeface.DEFAULT_BOLD);
        chartTitle.setPadding(dp(8), dp(8), 0, dp(4));
        content.addView(chartTitle, fullWidth(dp(34)));
        HealthHistoryChartView chart = new HealthHistoryChartView(this);
        chart.setRange(healthChartRange);
        chart.setData(snapshot == null ? List.of() : snapshot.history, metric,
                TemperatureUnitSettings.isFahrenheit(this));
        registerHealthAction(chart, v -> {
            healthChartRange = healthChartRange.next();
            render();
        });
        LinearLayout.LayoutParams chartParams = fullWidth(dp(158));
        chartParams.setMargins(0, 0, 0, dp(4));
        content.addView(chart, chartParams);

        if (metric == HealthMetric.TEMPERATURE) {
            boolean fahrenheit = TemperatureUnitSettings.isFahrenheit(this);
            healthAction("온도 단위",
                    "메뉴, 그래프, HUD에 함께 적용됩니다", fahrenheit ? "°F" : "°C",
                    v -> {
                        TemperatureUnitSettings.setFahrenheit(this, !fahrenheit);
                        refreshHealthHud();
                        render();
                    }, true);
        }

        if (metric.hasAutoSettings()) {
            renderAutoMeasurementSettings(metric, snapshot, ready);
        }
        if (metric == HealthMetric.TEMPERATURE) {
            renderTemperatureHudThreshold();
        }
    }

    private void renderTemperatureHudThreshold() {
        boolean enabled = HealthHudSettings.isTemperatureHighOnly(this);
        boolean fahrenheit = TemperatureUnitSettings.isFahrenheit(this);
        double threshold = TemperatureUnitSettings.displayValue(this,
                HealthHudSettings.TEMPERATURE_HIGH_THRESHOLD_CELSIUS);
        String thresholdText = String.format(Locale.US, "%.1f °%s", threshold,
                fahrenheit ? "F" : "C");
        healthAction("고온만 표시",
                thresholdText + " 이상일 때만 HUD에 표시",
                enabled ? "켜짐" : "꺼짐",
                v -> {
                    HealthHudSettings.setTemperatureHighOnly(this, !enabled);
                    refreshHealthHud();
                    render();
                }, true);
    }

    private void renderAutoMeasurementSettings(HealthMetric metric,
                                               RingHealthSnapshot snapshot,
                                               boolean ready) {
        AutoMeasurementSettings.MetricSetting auto = snapshot == null
                ? AutoMeasurementSettings.UNKNOWN
                : snapshot.autoMeasurementSettings.forMetric(metric);
        boolean settingsBusy = snapshot != null && snapshot.autoMeasurementSettings.updating;
        String autoDetail = !auto.loaded() ? "링에서 설정을 읽는 중"
                : auto.enabled() ? "자동 측정 켜짐"
                : "자동 측정 꺼짐";
        healthAction("자동 측정", autoDetail,
                auto.loaded() && auto.enabled() ? "켜짐" : "꺼짐",
                v -> activityBleController.setAutoMeasurement(metric, !auto.enabled()),
                ready && auto.loaded() && !settingsBusy && snapshot != null
                        && !snapshot.syncing && snapshot.activeMeasurement == null);

        if (metric == HealthMetric.HEART_RATE && auto.loaded()) {
            healthAction("측정 주기",
                    "링 자동 측정 간격을 고릅니다",
                    auto.intervalMinutes() > 0 ? auto.intervalMinutes() + "분" : "--",
                    v -> showHealthInterval(), ready && !settingsBusy);
        }

        boolean storedHud = HealthHudSettings.isStoredEnabled(this, metric);
        boolean effectiveHud = HealthHudSettings.isEffective(this, metric, auto);
        String hudDetail;
        if (!auto.loaded()) {
            hudDetail = "자동 측정 설정을 기다리는 중";
        } else if (!auto.enabled()) {
            hudDetail = "자동 측정이 꺼져 있으면 표시하지 않습니다 · 저장됨 "
                    + (storedHud ? "켜짐" : "꺼짐");
        } else {
            hudDetail = "안경 배터리 위에 [아이콘] [값]을 표시합니다";
        }
        healthAction("HUD에 표시", hudDetail,
                effectiveHud ? "켜짐" : "꺼짐",
                v -> {
                    HealthHudSettings.setStoredEnabled(this, metric, !storedHud);
                    refreshHealthHud();
                    render();
                }, auto.loaded() && auto.enabled());
    }

    private void renderHealthIntervals() {
        RingHealthSnapshot snapshot = healthSnapshot;
        AutoMeasurementSettings.MetricSetting auto = snapshot == null
                ? AutoMeasurementSettings.UNKNOWN
                : snapshot.autoMeasurementSettings.forMetric(HealthMetric.HEART_RATE);
        if (!auto.loaded()) {
            healthInfoRow("측정 주기",
                    "링 설정을 아직 읽지 못했습니다", "--");
            return;
        }
        for (int interval : RingHealthBackend.supportedHeartRateIntervals(auto.minimumIntervalMinutes())) {
            boolean selected = interval == auto.intervalMinutes();
            healthAction(interval + "분",
                    selected ? "현재 주기" : "자동 측정 주기로 설정",
                    selected ? "✓" : "",
                    v -> {
                        activityBleController.setHeartRateInterval(interval);
                        navigateBack();
                    }, true);
        }
    }

    private void renderHealthAutosync() {
        RingHealthSnapshot snapshot = healthSnapshot;
        boolean enabled = snapshot != null
                ? snapshot.periodicSyncEnabled
                : RingHealthBackend.savedPeriodicSyncEnabled(this);
        int interval = snapshot != null
                ? snapshot.periodicSyncIntervalMinutes
                : RingHealthBackend.savedPeriodicSyncIntervalMinutes(this);
        long last = snapshot != null
                ? snapshot.lastPeriodicSyncAt
                : RingHealthBackend.savedLastPeriodicSyncAt(this);
        healthAction("자동 동기화",
                "마지막 자동 동기화: " + (last > 0L
                        ? HealthValueFormatter.timestamp(last) : "없음"),
                enabled ? "켜짐" : "꺼짐",
                v -> activityBleController.setPeriodicSyncEnabled(!enabled),
                activityBleController != null);

        String periodDetail;
        if (!enabled) {
            periodDetail = "주기를 바꾸려면 자동 동기화를 켜세요";
        } else if (snapshot != null && snapshot.nextPeriodicSyncAt > 0L) {
            periodDetail = "다음 자동 동기화: "
                    + HealthValueFormatter.timestamp(snapshot.nextPeriodicSyncAt);
        } else {
            periodDetail = "안경이 잠든 동안에도 배터리를 살펴 깨웁니다";
        }
        healthAction("자동 동기화 주기", periodDetail, interval + "분",
                v -> activityBleController.setPeriodicSyncInterval(nextAutosyncInterval(interval)),
                enabled && activityBleController != null);

        boolean backgroundAccess = HealthBackgroundAccess.isGranted(this);
        healthAction("백그라운드 허용",
                backgroundAccess
                        ? "안경이 잠든 동안 자동 동기화가 앱을 깨울 수 있습니다"
                        : "앱이 닫혀 있거나 안경이 잠든 동안 예약 실행에 필요합니다",
                backgroundAccess ? "허용됨" : "필요",
                v -> HealthBackgroundAccess.request(this), !backgroundAccess);
    }

    private void renderHealthSleep() {
        RingHealthSnapshot snapshot = healthSnapshot;
        String lastSync = snapshot == null || snapshot.lastSleepSyncAt <= 0L
                ? "동기화한 적 없음"
                : HealthValueFormatter.timestamp(snapshot.lastSleepSyncAt);

        healthInstructionRow("수면 자동 감지",
                "R08은 밤잠과 낮잠을 스스로 감지합니다. 수면 기록은 전체 동기화와 "
                        + "자동 동기화로 불러오며, 링 녹음은 따로 켤 필요가 없습니다.");
        healthInfoRow("마지막 수면 동기화",
                lastSync + " · 전체 동기화와 자동 동기화로 가져옴", "");

        if (snapshot == null) {
            healthInfoRow("수면 기록", "링 데이터를 기다리는 중", "--");
            return;
        }
        if (!snapshot.capabilities.newSleepProtocol) {
            healthInfoRow("수면 기록",
                    "연결된 링이 새 수면 프로토콜을 지원하지 않습니다", "--");
            return;
        }

        List<SleepSession> recent = SleepUiFormatter.recentSessions(snapshot.sleepHistory, 7);
        if (recent.isEmpty()) {
            healthInfoRow("수면 기록",
                    "아직 수면 기록이 없습니다 · 링이 수면을 자동으로 기록합니다", "--");
            return;
        }
        for (SleepSession session : recent) {
            healthAction(SleepUiFormatter.listTitle(session),
                    SleepUiFormatter.listSummary(session),
                    SleepUiFormatter.duration(session.totalSleepMinutes()),
                    v -> showHealthSleepDetail(session), true);
        }
    }

    private void renderHealthSteps() {
        RingHealthSnapshot snapshot = healthSnapshot;
        int today = snapshot == null ? 0 : snapshot.todaySteps;
        String lastSync = snapshot == null || snapshot.lastStepSyncAt <= 0L
                ? "동기화한 적 없음" : HealthValueFormatter.timestamp(snapshot.lastStepSyncAt);
        healthInfoRow("오늘", "자정에 자동으로 초기화 · 마지막 동기화: " + lastSync,
                Integer.toString(today));

        StepHistoryChartView chart = new StepHistoryChartView(this);
        chart.setData(snapshot == null ? List.of() : snapshot.stepHistory, stepChartDays);
        registerHealthAction(chart, v -> {
            stepChartDays = stepChartDays == 7 ? 30 : 7;
            render();
        });
        LinearLayout.LayoutParams chartParams = fullWidth(dp(170));
        chartParams.setMargins(0, dp(3), 0, dp(3));
        content.addView(chart, chartParams);

        boolean showOnHud = HealthHudSettings.isStepsEnabled(this);
        healthAction("HUD에 표시",
                "안경 배터리 위에 오늘 걸음 수를 표시합니다",
                showOnHud ? "켜짐" : "꺼짐",
                v -> {
                    HealthHudSettings.setStepsEnabled(this, !showOnHud);
                    refreshHealthHud();
                    render();
                }, true);
    }

    private void renderHealthSleepDetail() {
        RingHealthSnapshot snapshot = healthSnapshot;
        SleepSession session = snapshot == null ? null
                : SleepUiFormatter.findById(snapshot.sleepHistory, selectedSleepSessionId);
        if (session == null) {
            healthFocusableInfoRow("수면 기록",
                    "고른 기록을 볼 수 없습니다", "--");
            return;
        }

        healthFocusableInfoRow(SleepUiFormatter.kindLabel(session.kind()),
                SleepUiFormatter.range(session),
                SleepUiFormatter.duration(session.totalSleepMinutes()));

        SleepStageChartView chart = new SleepStageChartView(this);
        chart.setSession(session);
        registerPassiveHealthFocus(chart);
        LinearLayout.LayoutParams chartParams = fullWidth(dp(150));
        chartParams.setMargins(0, dp(3), 0, dp(3));
        content.addView(chart, chartParams);

        if (session.kind() == SleepSession.Kind.NIGHT) {
            healthFocusableInfoRow("얕은잠", "이 수면의 합계",
                    SleepUiFormatter.duration(session.lightMinutes()));
            healthFocusableInfoRow("깊은잠", "이 수면의 합계",
                    SleepUiFormatter.duration(session.deepMinutes()));
            healthFocusableInfoRow("렘", "이 수면의 합계",
                    SleepUiFormatter.duration(session.remMinutes()));
            healthFocusableInfoRow("깨어 있음", "이 수면의 합계",
                    SleepUiFormatter.duration(session.awakeMinutes()));
        }

        if (!session.stages().isEmpty()) {
            healthFocusableInfoRow("단계 흐름",
                    session.stages().size() + "구간", "");
            for (SleepSession.Segment segment : session.stages()) {
                healthFocusableInfoRow(SleepUiFormatter.stageLabel(segment.stage()),
                        SleepUiFormatter.range(segment.startEpochMs(), segment.endEpochMs()),
                        SleepUiFormatter.duration(segment.durationMinutes()));
            }
        } else if (!session.sleepIntervals().isEmpty()) {
            int index = 1;
            for (SleepSession.Interval interval : session.sleepIntervals()) {
                int durationMinutes = (int) Math.max(0L,
                        (interval.endEpochMs() - interval.startEpochMs()) / 60_000L);
                healthFocusableInfoRow("수면 구간 " + index++,
                        SleepUiFormatter.range(interval.startEpochMs(), interval.endEpochMs()),
                        SleepUiFormatter.duration(durationMinutes));
            }
        }
    }

    private int nextAutosyncInterval(int current) {
        int[] intervals = PeriodicSyncPolicy.supportedIntervalsMinutes();
        for (int index = 0; index < intervals.length; index++) {
            if (intervals[index] == current) return intervals[(index + 1) % intervals.length];
        }
        return intervals[0];
    }

    private void renderHealthBackup() {
        healthInstructionRow("가져오기 방식",
                "가져오기는 파일 이름의 시각이 가장 최신인 백업을 "
                        + HealthBackupStorage.DISPLAY_PATH
                        + "에서 골라 기록에 합치고, 중복은 건너뜁니다.");
        String storageDetail = HealthBackupStorage.hasAccess(this)
                ? HealthBackupStorage.DISPLAY_PATH
                : "파일 접근 필요 · 안드로이드 설정이 열립니다";
        healthAction("건강 데이터 내보내기",
                "저장된 측정값을 시각이 붙은 JSON 백업으로 만듭니다 · " + storageDetail,
                healthBackupBusy ? "…" : "",
                v -> exportHealthData(), !healthBackupBusy);
        healthAction("건강 데이터 가져오기",
                "가장 최신 시각의 JSON 백업을 가져옵니다 · " + storageDetail,
                healthBackupBusy ? "…" : "",
                v -> importHealthData(), !healthBackupBusy);
        healthInfoRow("백업 상태", healthBackupStatus, "");
    }

    private void exportHealthData() {
        if (!HealthBackupStorage.ensureAccess(this) || activityBleController == null) return;
        healthBackupBusy = true;
        healthBackupStatus = "저장된 건강 측정값을 내보내는 중…";
        render();
        activityBleController.exportHealthData(HealthBackupStorage.directory(),
                result -> finishHealthBackup("내보내기", result));
    }

    private void importHealthData() {
        if (!HealthBackupStorage.ensureAccess(this) || activityBleController == null) return;
        healthBackupBusy = true;
        healthBackupStatus = "가장 최신 백업을 찾는 중…";
        render();
        activityBleController.importLatestHealthData(HealthBackupStorage.directory(),
                result -> finishHealthBackup("가져오기", result));
    }

    private void finishHealthBackup(String operation, HealthBackupResult result) {
        healthBackupBusy = false;
        healthBackupStatus = (result.success ? "성공 · " : "오류 · ")
                + result.message
                + (result.fileName.isEmpty() ? "" : " · " + result.fileName);
        Toast.makeText(this, operation + (result.success ? " 완료" : " 실패"),
                Toast.LENGTH_SHORT).show();
        if (screen == Screen.HEALTH_BACKUP) render();
    }

    private void healthAction(String titleText, String detailText,
                              String valueText, View.OnClickListener listener, boolean enabled) {
        LinearLayout row = buildHealthRow(titleText, detailText, valueText);
        row.setEnabled(enabled);
        if (enabled) {
            registerHealthAction(row, listener);
        } else {
            row.setBackground(inactiveOutline());
            row.setClickable(false);
            row.setFocusable(false);
        }
        LinearLayout.LayoutParams params = fullWidth(dp(48));
        params.setMargins(0, dp(3), 0, dp(3));
        content.addView(row, params);
    }

    private void registerHealthAction(View view, View.OnClickListener listener) {
        int rowIndex = actionViews.size();
        view.setBackground(outline(rowIndex == selectedActionIndex));
        view.setClickable(true);
        view.setFocusable(true);
        view.setEnabled(true);
        view.setOnFocusChangeListener((v, focused) -> {
            if (focused) {
                int index = actionViews.indexOf(v);
                if (index >= 0) {
                    selectedActionIndex = index;
                    updateActionSelection();
                }
                reveal(v);
            }
        });
        view.setOnClickListener(listener);
        view.setOnKeyListener((v, keyCode, event) -> handleActionKey(v, keyCode, event));
        actionViews.add(view);
    }

    private void healthInfoRow(String titleText, String detailText, String valueText) {
        LinearLayout row = buildHealthRow(titleText, detailText, valueText);
        row.setBackground(inactiveOutline());
        LinearLayout.LayoutParams params = fullWidth(dp(48));
        params.setMargins(0, dp(3), 0, dp(3));
        content.addView(row, params);
    }

    private void healthFocusableInfoRow(String titleText, String detailText, String valueText) {
        LinearLayout row = buildHealthRow(titleText, detailText, valueText);
        registerPassiveHealthFocus(row);
        LinearLayout.LayoutParams params = fullWidth(dp(48));
        params.setMargins(0, dp(3), 0, dp(3));
        content.addView(row, params);
    }

    private void registerPassiveHealthFocus(View view) {
        int rowIndex = actionViews.size();
        passiveFocusViews.add(view);
        view.setBackground(rowIndex == selectedActionIndex ? outline(true) : inactiveOutline());
        view.setClickable(true);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setEnabled(true);
        view.setOnClickListener(v -> {
            // Intentionally passive: this is a focus target so glasses navigation can scroll it.
        });
        view.setOnFocusChangeListener((v, focused) -> {
            if (!focused) return;
            int index = actionViews.indexOf(v);
            if (index >= 0) {
                selectedActionIndex = index;
                updateActionSelection();
            }
            reveal(v);
        });
        view.setOnKeyListener((v, keyCode, event) -> handlePassiveFocusKey(keyCode, event));
        actionViews.add(view);
    }

    private boolean handlePassiveFocusKey(int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (event.getRepeatCount() > 0) return true;
        if (isBackKey(keyCode)) {
            navigateBack();
            return true;
        }
        if (isNextKey(keyCode)) {
            clearPendingSelect();
            focusRelativeDebounced(1);
            return true;
        }
        if (isPreviousKey(keyCode)) {
            clearPendingSelect();
            focusRelativeDebounced(-1);
            return true;
        }
        return isSelectKey(keyCode);
    }

    private void healthInstructionRow(String titleText, String detailText) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(5), dp(14), dp(5));
        row.setBackground(inactiveOutline());

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(Color.rgb(248, 250, 249));
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(22)));

        TextView detail = new TextView(this);
        detail.setText(detailText);
        detail.setTextColor(Color.rgb(161, 183, 172));
        detail.setTextSize(10);
        detail.setMaxLines(4);
        row.addView(detail, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54)));

        LinearLayout.LayoutParams params = fullWidth(dp(84));
        params.setMargins(0, dp(3), 0, dp(3));
        content.addView(row, params);
    }

    private LinearLayout buildHealthRow(String titleText, String detailText, String valueText) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), 0, dp(14), 0);

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(Color.rgb(248, 250, 249));
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        labels.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(22)));
        TextView detail = new TextView(this);
        detail.setText(detailText);
        detail.setTextColor(Color.rgb(161, 183, 172));
        detail.setTextSize(10);
        detail.setSingleLine(true);
        labels.addView(detail, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(18)));
        row.addView(labels, weighted(dp(40), 1f));

        TextView value = new TextView(this);
        value.setText(valueText);
        value.setTextColor(Color.rgb(248, 250, 249));
        value.setTextSize(19);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        value.setSingleLine(true);
        value.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        valueParams.setMargins(dp(8), 0, 0, 0);
        row.addView(value, valueParams);
        return row;
    }

    private boolean handleActionKey(View view, int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (event.getRepeatCount() > 0) return true;
        if (isBackKey(keyCode)) {
            navigateBack();
            return true;
        }
        if (isNextKey(keyCode)) {
            clearPendingSelect();
            focusRelativeDebounced(1);
            return true;
        }
        if (isPreviousKey(keyCode)) {
            clearPendingSelect();
            focusRelativeDebounced(-1);
            return true;
        }
        if (isSelectKey(keyCode)) {
            handleSelect(view);
            return true;
        }
        return false;
    }

    private void addMeasurementProgress(RingHealthSnapshot snapshot) {
        long total = Math.max(1L,
                snapshot.measurementDeadlineAtEpochMs - snapshot.measurementStartedAtEpochMs);
        long elapsed = Math.max(0L, System.currentTimeMillis() - snapshot.measurementStartedAtEpochMs);
        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setProgress((int) Math.min(1000L, elapsed * 1000L / total));
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(
                Color.rgb(102, 242, 165)));
        LinearLayout.LayoutParams params = fullWidth(dp(5));
        params.setMargins(dp(8), 0, dp(8), dp(3));
        content.addView(progress, params);
        mainHandler.removeCallbacks(healthProgressTick);
        mainHandler.postDelayed(healthProgressTick, 500L);
    }

    private String measurementRemaining(RingHealthSnapshot snapshot) {
        long remaining = Math.max(0L, snapshot.measurementDeadlineAtEpochMs
                - System.currentTimeMillis());
        return "움직이지 마세요 · 일찍 끝날 수 있습니다";
    }

    private String measurementTimer(RingHealthSnapshot snapshot) {
        long remaining = Math.max(0L, snapshot.measurementDeadlineAtEpochMs
                - System.currentTimeMillis());
        return String.format(Locale.US, "%d초", (remaining + 999L) / 1000L);
    }

    private String healthConnectionStatus() {
        if (healthSnapshot == null) return "링 연결 준비 중";
        return healthSnapshot.ringName + " · " + connectionStateLabel(healthSnapshot.connectionState);
    }

    private boolean isHealthReady(RingHealthSnapshot snapshot) {
        return snapshot != null && snapshot.connectionState == ConnectionState.READY;
    }

    static boolean isManualSyncQueued(String status) {
        return status != null && status.startsWith("수동: 대기");
    }

    static boolean isManualSyncTerminal(String status) {
        return status != null && (status.startsWith("수동: 완료")
                || status.startsWith("수동: 일부 실패")
                || status.startsWith("수동: 지원 안 됨")
                || status.startsWith("수동: 사용할 수 없음"));
    }

    private long latestSyncTime(RingHealthSnapshot snapshot) {
        if (snapshot == null) return 0L;
        long latest = Math.max(snapshot.lastSleepSyncAt, snapshot.lastStepSyncAt);
        for (Map.Entry<HealthMetric, Long> entry : snapshot.lastHistorySyncAt.entrySet()) {
            latest = Math.max(latest, entry.getValue());
        }
        return latest;
    }

    private String connectionStateLabel(ConnectionState state) {
        if (state == null) return "시작 중";
        return switch (state) {
            case UNPAIRED -> "페어링 안 됨";
            case SCANNING -> "R08 찾는 중";
            case BONDING -> "페어링 중";
            case CONNECTING_GATT -> "연결 중";
            case DISCOVERING_SERVICES -> "서비스 확인 중";
            case ENABLING_NOTIFICATIONS -> "알림 설정 중";
            case INITIALIZING -> "초기화 중";
            case READY -> "준비됨";
            case WAITING_FOR_WAKE -> "깨우기 대기";
            case DISCONNECTED_RETRYING -> "다시 연결 중";
            case FATAL_ERROR -> "오류";
        };
    }

    private String healthMetricTitle(HealthMetric metric) {
        return switch (metric) {
            case HEART_RATE -> "심박수";
            case SPO2 -> "SpO₂";
            case TEMPERATURE -> "체온";
            case HRV -> "HRV";
            case STRESS -> "스트레스 점수";
        };
    }

    private void refreshHealthHud() {
        sendServiceCommand(RingControlAccessibilityService.COMMAND_REFRESH_HEALTH_HUD);
    }

    private void syncMeasurementScreenAwake() {
        applyMeasurementScreenAwake(this,
                healthSnapshot != null && healthSnapshot.activeMeasurement != null);
    }

    static void applyMeasurementScreenAwake(Activity activity, boolean measuring) {
        if (measuring) {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void action(int titleRes, int detailRes, View.OnClickListener listener) {
        action(getString(titleRes), getString(detailRes), listener);
    }

    private String modeDetail(boolean inactive, String detail) {
        return inactive ? detail : getString(R.string.detail_mode_active);
    }

    private String mediaGuardDetail() {
        switch (RingModeSettings.getMediaGuardMode(this)) {
            case RingModeSettings.MEDIA_GUARD_SCREEN_OFF:
                return getString(R.string.detail_media_guard_screen_off);
            case RingModeSettings.MEDIA_GUARD_ALWAYS:
                return getString(R.string.detail_media_guard_always);
            case RingModeSettings.MEDIA_GUARD_OFF:
            default:
                return getString(R.string.detail_media_guard_off);
        }
    }

    private String ringBatteryIndicatorDetail() {
        String detail = getString(R.string.detail_show_ring_battery_indicator);
        if (RingModeSettings.isRingBatteryIndicatorEnabled(this)) {
            return getString(R.string.detail_show_ring_battery_indicator_active, detail);
        }
        return detail;
    }

    private void enableStableMode() {
        RingModeSettings.setTouchMode(this, false);
        RingModeSettings.setFastNavigationMode(this, false);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_CONFIGURE_GESTURE);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_SET_FAST_NAVIGATION, false);
        Toast.makeText(this, R.string.toast_stable_mode, Toast.LENGTH_SHORT).show();
        render();
    }

    private void enableFastMode() {
        RingModeSettings.setTouchMode(this, false);
        RingModeSettings.setFastNavigationMode(this, true);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_CONFIGURE_GESTURE);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_SET_FAST_NAVIGATION, true);
        Toast.makeText(this, R.string.toast_fast_mode, Toast.LENGTH_SHORT).show();
        render();
    }

    private void enableTouchFallbackMode() {
        RingModeSettings.setTouchMode(this, true);
        RingModeSettings.setFastNavigationMode(this, false);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_CONFIGURE_TOUCH);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_SET_FAST_NAVIGATION, false);
        Toast.makeText(this, R.string.toast_touch_mode, Toast.LENGTH_SHORT).show();
        render();
    }

    private void cycleMediaGuardMode() {
        int mode = RingModeSettings.getMediaGuardMode(this);
        int nextMode = mode == RingModeSettings.MEDIA_GUARD_ALWAYS
                ? RingModeSettings.MEDIA_GUARD_OFF : mode + 1;
        RingModeSettings.setMediaGuardMode(this, nextMode);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_SET_MEDIA_GUARD_MODE,
                RingControlAccessibilityService.EXTRA_MODE, nextMode);
        int toast;
        switch (nextMode) {
            case RingModeSettings.MEDIA_GUARD_SCREEN_OFF:
                toast = R.string.toast_media_guard_screen_off;
                break;
            case RingModeSettings.MEDIA_GUARD_ALWAYS:
                toast = R.string.toast_media_guard_always;
                break;
            case RingModeSettings.MEDIA_GUARD_OFF:
            default:
                toast = R.string.toast_media_guard_off;
                break;
        }
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
        render();
    }

    private void toggleRingBatteryIndicator() {
        boolean enabled = !RingModeSettings.isRingBatteryIndicatorEnabled(this);
        RingModeSettings.setRingBatteryIndicatorEnabled(this, enabled);
        sendServiceCommand(RingControlAccessibilityService.COMMAND_SET_RING_BATTERY_INDICATOR, enabled);
        Toast.makeText(this,
                enabled ? R.string.toast_ring_battery_indicator_shown
                        : R.string.toast_ring_battery_indicator_hidden,
                Toast.LENGTH_SHORT).show();
        render();
    }

    private void addMappingActions(MappingTarget target) {
        RingTapAction selected = actionForMapping(target);
        for (RingTapAction action : RingTapAction.values()) {
            String detail = action == selected
                    ? getString(R.string.detail_mapping_selected, action.detail())
                    : action.detail();
            if (action == RingTapAction.LAUNCH_APP) {
                action(action.title(), detail, v -> showLaunchAppPicker(target));
            } else {
                action(action.title(), detail, v -> saveMapping(target, action));
            }
        }
    }

    private void addLaunchAppPickerActions() {
        MappingTarget target = pendingLaunchAppTarget;
        List<LaunchAppInfo> apps = launcherApps();
        if (target == null || apps.isEmpty()) {
            action(R.string.action_no_launch_apps, R.string.detail_no_launch_apps, v -> navigateBack());
            return;
        }
        for (LaunchAppInfo app : apps) {
            action(app.label, app.packageName, v -> saveLaunchAppMapping(target, app));
        }
    }

    private List<LaunchAppInfo> launcherApps() {
        PackageManager packageManager = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = packageManager.queryIntentActivities(intent, 0);
        List<LaunchAppInfo> apps = new ArrayList<>();
        Set<String> seenPackages = new HashSet<>();
        for (ResolveInfo resolveInfo : resolved) {
            if (resolveInfo.activityInfo == null) {
                continue;
            }
            String packageName = resolveInfo.activityInfo.packageName;
            if (TextUtils.isEmpty(packageName) || getPackageName().equals(packageName)) {
                continue;
            }
            if (!seenPackages.add(packageName)) {
                continue;
            }
            CharSequence label = resolveInfo.loadLabel(packageManager);
            String title = label == null || label.length() == 0 ? packageName : label.toString();
            apps.add(new LaunchAppInfo(title, packageName));
        }
        Collections.sort(apps, (left, right) -> {
            int labelCompare = left.label.compareToIgnoreCase(right.label);
            if (labelCompare != 0) {
                return labelCompare;
            }
            return left.packageName.compareToIgnoreCase(right.packageName);
        });
        return apps;
    }

    private RingTapAction actionForMapping(MappingTarget target) {
        switch (target) {
            case TRIPLE_TAP:
                return RingActionMappings.tripleTap(this);
            case QUADRUPLE_TAP:
                return RingActionMappings.quadrupleTap(this);
            case ONE_TAP_SWIPE_UP:
                return RingActionMappings.oneTapSwipeUp(this);
            case ONE_TAP_SWIPE_DOWN:
                return RingActionMappings.oneTapSwipeDown(this);
            case TWO_TAP_SWIPE_UP:
                return RingActionMappings.twoTapSwipeUp(this);
            case TWO_TAP_SWIPE_DOWN:
                return RingActionMappings.twoTapSwipeDown(this);
            default:
                return RingTapAction.NONE;
        }
    }

    private String mappingSummary(MappingTarget target) {
        RingTapAction action = actionForMapping(target);
        if (action == RingTapAction.LAUNCH_APP) {
            return getString(R.string.detail_mapping_launch, appLabelForPackage(launchPackageForMapping(target)));
        }
        if (action == RingTapAction.HI_ROKID_SHORTCUT) {
            return getString(R.string.detail_mapping_current_bridge, action.title(),
                    PrivilegedShortcutBridge.statusLabel(this));
        }
        return getString(R.string.detail_mapping_current, action.title());
    }

    private void saveMapping(MappingTarget target, RingTapAction action) {
        setMappingAction(target, action);
        Toast.makeText(this, getString(R.string.toast_mapping_saved, action.title()), Toast.LENGTH_SHORT).show();
        navigateBack();
    }

    private void saveLaunchAppMapping(MappingTarget target, LaunchAppInfo app) {
        setMappingAction(target, RingTapAction.LAUNCH_APP);
        setLaunchPackageForMapping(target, app.packageName);
        Toast.makeText(this, getString(R.string.toast_mapping_saved, app.label), Toast.LENGTH_SHORT).show();
        pendingLaunchAppTarget = null;
        navigateBackToMapping();
    }

    private void setMappingAction(MappingTarget target, RingTapAction action) {
        switch (target) {
            case TRIPLE_TAP:
                RingActionMappings.setTripleTap(this, action);
                break;
            case QUADRUPLE_TAP:
                RingActionMappings.setQuadrupleTap(this, action);
                break;
            case ONE_TAP_SWIPE_UP:
                RingActionMappings.setOneTapSwipeUp(this, action);
                break;
            case ONE_TAP_SWIPE_DOWN:
                RingActionMappings.setOneTapSwipeDown(this, action);
                break;
            case TWO_TAP_SWIPE_UP:
                RingActionMappings.setTwoTapSwipeUp(this, action);
                break;
            case TWO_TAP_SWIPE_DOWN:
                RingActionMappings.setTwoTapSwipeDown(this, action);
                break;
            default:
                break;
        }
    }

    private String launchPackageForMapping(MappingTarget target) {
        switch (target) {
            case TRIPLE_TAP:
                return RingActionMappings.tripleTapLaunchPackage(this);
            case QUADRUPLE_TAP:
                return RingActionMappings.quadrupleTapLaunchPackage(this);
            case ONE_TAP_SWIPE_UP:
                return RingActionMappings.oneTapSwipeUpLaunchPackage(this);
            case ONE_TAP_SWIPE_DOWN:
                return RingActionMappings.oneTapSwipeDownLaunchPackage(this);
            case TWO_TAP_SWIPE_UP:
                return RingActionMappings.twoTapSwipeUpLaunchPackage(this);
            case TWO_TAP_SWIPE_DOWN:
                return RingActionMappings.twoTapSwipeDownLaunchPackage(this);
            default:
                return null;
        }
    }

    private void setLaunchPackageForMapping(MappingTarget target, String launchPackage) {
        switch (target) {
            case TRIPLE_TAP:
                RingActionMappings.setTripleTapLaunchPackage(this, launchPackage);
                break;
            case QUADRUPLE_TAP:
                RingActionMappings.setQuadrupleTapLaunchPackage(this, launchPackage);
                break;
            case ONE_TAP_SWIPE_UP:
                RingActionMappings.setOneTapSwipeUpLaunchPackage(this, launchPackage);
                break;
            case ONE_TAP_SWIPE_DOWN:
                RingActionMappings.setOneTapSwipeDownLaunchPackage(this, launchPackage);
                break;
            case TWO_TAP_SWIPE_UP:
                RingActionMappings.setTwoTapSwipeUpLaunchPackage(this, launchPackage);
                break;
            case TWO_TAP_SWIPE_DOWN:
                RingActionMappings.setTwoTapSwipeDownLaunchPackage(this, launchPackage);
                break;
            default:
                break;
        }
    }

    private String appLabelForPackage(String launchPackage) {
        if (TextUtils.isEmpty(launchPackage) || launchPackage.trim().isEmpty()) {
            return getString(R.string.detail_launch_app_missing);
        }
        String packageName = launchPackage.trim();
        try {
            CharSequence label = getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(packageName, 0));
            if (label != null && label.length() > 0) {
                return label.toString();
            }
        } catch (PackageManager.NameNotFoundException e) {
            return packageName;
        }
        return packageName;
    }

    private void action(String titleText, String detailText, View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), 0, dp(14), 0);
        row.setFocusable(true);
        row.setClickable(true);
        int rowIndex = actionViews.size();
        row.setBackground(outline(rowIndex == selectedActionIndex));
        row.setOnFocusChangeListener((v, focused) -> {
            if (focused) {
                int index = actionViews.indexOf(v);
                if (index >= 0) {
                    selectedActionIndex = index;
                    updateActionSelection();
                }
                reveal(v);
            }
        });
        row.setOnClickListener(listener);
        row.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (event.getRepeatCount() > 0) {
                return true;
            }
            if (isBackKey(keyCode)) {
                navigateBack();
                return true;
            }
            if (isNextKey(keyCode)) {
                clearPendingSelect();
                focusRelativeDebounced(1);
                return true;
            }
            if (isPreviousKey(keyCode)) {
                clearPendingSelect();
                focusRelativeDebounced(-1);
                return true;
            }
            if (isSelectKey(keyCode)) {
                handleSelect(v);
                return true;
            }
            return false;
        });

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(Color.rgb(248, 250, 249));
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(title, fullWidth(dp(22)));

        TextView detail = new TextView(this);
        detail.setText(detailText);
        detail.setTextColor(Color.rgb(161, 183, 172));
        detail.setTextSize(10);
        detail.setSingleLine(true);
        detail.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(detail, fullWidth(dp(18)));

        LinearLayout.LayoutParams params = fullWidth(dp(48));
        params.setMargins(0, dp(3), 0, dp(3));
        content.addView(row, params);
        actionViews.add(row);
    }

    private boolean isNextKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN;
    }

    private boolean isPreviousKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_PAGE_UP
                || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP;
    }

    private boolean isSelectKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_SPACE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    }

    private boolean isBackKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KeyEvent.KEYCODE_ESCAPE
                || keyCode == 202;
    }

    private boolean isNavigationKey(int keyCode) {
        return isBackKey(keyCode) || isNextKey(keyCode) || isPreviousKey(keyCode) || isSelectKey(keyCode);
    }

    private View currentAction() {
        if (actionViews.isEmpty()) {
            return null;
        }
        if (selectedActionIndex < 0 || selectedActionIndex >= actionViews.size()) {
            selectedActionIndex = 0;
        }
        focusAction(selectedActionIndex);
        return actionViews.get(selectedActionIndex);
    }

    private void handleSelect(View target) {
        long now = SystemClock.uptimeMillis();
        if (pendingSelect != null) {
            long delta = now - pendingSelectAt;
            if (delta < SELECT_BOUNCE_IGNORE_MS) {
                return;
            }
            if (delta <= DOUBLE_SELECT_MAX_MS) {
                clearPendingSelect();
                navigateBack();
                return;
            }
        }
        pendingSelectAt = now;
        pendingSelect = () -> {
            Runnable current = pendingSelect;
            clearPendingSelect();
            if (current != null) {
                target.performClick();
            }
        };
        mainHandler.postDelayed(pendingSelect, SINGLE_SELECT_DELAY_MS);
    }

    private void clearPendingSelect() {
        if (pendingSelect != null) {
            mainHandler.removeCallbacks(pendingSelect);
            pendingSelect = null;
            pendingSelectAt = 0L;
        }
    }

    private void navigateBack() {
        clearPendingSelect();
        if (backStack.isEmpty()) {
            RingControlAccessibilityService.returnHome(this, "main_activity_back");
            finish();
        } else {
            setScreen(backStack.pop());
        }
    }

    private void navigateBackToMapping() {
        clearPendingSelect();
        while (!backStack.isEmpty()) {
            Screen previous = backStack.pop();
            if (previous == Screen.MAPPING) {
                setScreen(previous);
                return;
            }
        }
        setScreen(Screen.MAPPING);
    }

    private void focusRelative(int delta) {
        if (actionViews.isEmpty()) {
            return;
        }
        int current = selectedActionIndex;
        int next = current < 0 ? 0 : (current + delta + actionViews.size()) % actionViews.size();
        focusAction(next);
    }

    private void focusRelativeDebounced(int delta) {
        long now = SystemClock.uptimeMillis();
        if (delta == lastNavDirection && now - lastNavAt < NAV_DEBOUNCE_MS) {
            return;
        }
        lastNavAt = now;
        lastNavDirection = delta;
        focusRelative(delta);
    }

    private void focusAction(int index) {
        if (index < 0 || index >= actionViews.size()) {
            return;
        }
        selectedActionIndex = index;
        updateActionSelection();
        View target = actionViews.get(index);
        target.requestFocus();
        reveal(target);
    }

    private void updateActionSelection() {
        for (int i = 0; i < actionViews.size(); i++) {
            View view = actionViews.get(i);
            boolean focused = i == selectedActionIndex;
            view.setBackground(focused ? outline(true)
                    : passiveFocusViews.contains(view) ? inactiveOutline() : outline(false));
        }
    }

    private void reveal(View target) {
        if (scrollView == null) {
            return;
        }
        Rect rect = new Rect(0, 0, target.getWidth(), target.getHeight());
        target.requestRectangleOnScreen(rect, false);
        if (!passiveFocusViews.contains(target)) {
            return;
        }
        scrollView.post(() -> revealPassiveTarget(target));
    }

    private void revealPassiveTarget(View target) {
        if (scrollView == null || content == null || target.getParent() == null) {
            return;
        }
        Rect targetBounds = new Rect();
        target.getDrawingRect(targetBounds);
        content.offsetDescendantRectToMyCoords(target, targetBounds);
        int scrollY = calculateCenteredScrollY(targetBounds.top, targetBounds.height(),
                scrollView.getHeight(), content.getHeight());
        scrollView.scrollTo(0, scrollY);
    }

    static int calculateCenteredScrollY(int targetTop, int targetHeight,
                                        int viewportHeight, int contentHeight) {
        int maxScrollY = Math.max(0, contentHeight - viewportHeight);
        int centeredY = targetTop + targetHeight / 2 - viewportHeight / 2;
        return Math.max(0, Math.min(centeredY, maxScrollY));
    }

    private GradientDrawable outline(boolean focused) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(focused ? Color.rgb(18, 24, 21) : Color.TRANSPARENT);
        drawable.setCornerRadius(dp(6));
        drawable.setStroke(focused ? dp(3) : dp(1),
                focused ? Color.rgb(102, 242, 165) : Color.rgb(117, 142, 130));
        return drawable;
    }

    private GradientDrawable inactiveOutline() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(Color.TRANSPARENT);
        drawable.setCornerRadius(dp(6));
        drawable.setStroke(dp(1), Color.rgb(79, 96, 88));
        return drawable;
    }

    private GradientDrawable modeOutline() {
        return compactBadgeOutline(modeColor());
    }

    private GradientDrawable compactBadgeOutline(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(Color.TRANSPARENT);
        drawable.setCornerRadius(dp(5));
        drawable.setStroke(dp(1), color);
        return drawable;
    }

    private int modeColor() {
        if (RingModeSettings.isTouchMode(this)) {
            return Color.rgb(122, 210, 232);
        }
        if (RingModeSettings.isFastNavigationMode(this)) {
            return Color.rgb(238, 190, 92);
        }
        return Color.rgb(102, 242, 165);
    }

    private boolean isAccessibilityEnabled() {
        ComponentName component = new ComponentName(this, RingControlAccessibilityService.class);
        String flat = component.flattenToString();
        String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) {
            return false;
        }
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(enabled);
        while (splitter.hasNext()) {
            if (flat.equalsIgnoreCase(splitter.next())) {
                return true;
            }
        }
        return false;
    }

    private void requestRuntimePermissions() {
        List<String> permissions = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN);
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        List<String> missing = new ArrayList<>();
        for (String permission : permissions) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                missing.add(permission);
            }
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), 42);
        }
    }

    private void sendServiceCommand(String command) {
        Intent intent = new Intent(RingControlAccessibilityService.ACTION_COMMAND);
        intent.setPackage(getPackageName());
        intent.putExtra(RingControlAccessibilityService.EXTRA_COMMAND, command);
        sendBroadcast(intent, RingControlAccessibilityService.COMMAND_PERMISSION);
    }

    private void sendServiceCommand(String command, String extra, int value) {
        Intent intent = new Intent(RingControlAccessibilityService.ACTION_COMMAND);
        intent.setPackage(getPackageName());
        intent.putExtra(RingControlAccessibilityService.EXTRA_COMMAND, command);
        intent.putExtra(extra, value);
        sendBroadcast(intent, RingControlAccessibilityService.COMMAND_PERMISSION);
    }

    private void sendServiceCommand(String command, boolean enabled) {
        Intent intent = new Intent(RingControlAccessibilityService.ACTION_COMMAND);
        intent.setPackage(getPackageName());
        intent.putExtra(RingControlAccessibilityService.EXTRA_COMMAND, command);
        intent.putExtra(RingControlAccessibilityService.EXTRA_ENABLED, enabled);
        sendBroadcast(intent, RingControlAccessibilityService.COMMAND_PERMISSION);
    }

    private void probeAppType(int appType) {
        sendServiceCommand(RingControlAccessibilityService.COMMAND_PROBE_APP_TYPE,
                RingControlAccessibilityService.EXTRA_APP_TYPE, appType);
        Toast.makeText(this, "AppType " + appType + " 테스트", Toast.LENGTH_SHORT).show();
    }

    private void startLocalSelfArm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            LocalSelfArmStatus.reportSimple(this, "api_30_required");
            Toast.makeText(this, R.string.toast_self_arm_api_30_required, Toast.LENGTH_SHORT).show();
            render();
            return;
        }
        if (!isAccessibilityEnabled()) {
            LocalSelfArmStatus.reportSimple(this, "accessibility_service_needed");
            Toast.makeText(this, R.string.toast_self_arm_accessibility_needed, Toast.LENGTH_SHORT).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            render();
            return;
        }
        LocalSelfArmStatus.reportSimple(this, "requested");
        boolean started = RingControlAccessibilityService.requestLocalSelfArm(this);
        Toast.makeText(
                this,
                started ? R.string.toast_self_arm_started : R.string.toast_self_arm_accessibility_needed,
                Toast.LENGTH_SHORT).show();
        render();
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        if (!intent.hasExtra(EXTRA_PROBE_APP_TYPE)) {
            return;
        }
        int appType = intent.getIntExtra(EXTRA_PROBE_APP_TYPE, -1);
        if (appType < 0 || appType > 255) {
            return;
        }
        probeAppType(appType);
        if (intent.getBooleanExtra(EXTRA_EXIT_AFTER_PROBE, false)) {
            mainHandler.postDelayed(this::finish, 900);
        } else {
            render();
        }
    }

    private void pairOrReconnect() {
        if (isAccessibilityEnabled()) {
            sendServiceCommand(RingControlAccessibilityService.COMMAND_RECONNECT);
        } else {
            if (activityBleController == null) {
                activityBleController = AccessBridgeHealthRuntime.repository(this);
                activityBleController.start();
            } else {
                activityBleController.reconnect();
            }
        }
        Toast.makeText(this, R.string.toast_pair_reconnect_started, Toast.LENGTH_SHORT).show();
    }

    private void requestRingBatteryRefresh() {
        if (isAccessibilityEnabled()) {
            sendServiceCommand(RingControlAccessibilityService.COMMAND_REQUEST_BATTERY);
        }
        if (activityBleController != null) {
            activityBleController.requestBatteryNow();
        }
    }

    private void forgetR08() {
        AccessBridgeHealthBackend backend = AccessBridgeHealthRuntime.repository(this);
        backend.forgetBondedR08(submitted -> mainHandler.post(() -> Toast.makeText(
                this,
                submitted ? R.string.toast_forget_submitted : R.string.toast_no_bonded_r08,
                Toast.LENGTH_SHORT).show()));
    }

    private void openAppSettings() {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.fromParts("package", getPackageName(), null));
        startActivity(intent);
    }

    // Pre-Tiramisu registerReceiver has no flag parameter; the broadcast is app-internal
    // (LocalSelfArmStatus sends it with setPackage), so NOT_EXPORTED is correct on T+.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerLocalSelfArmStatusReceiver() {
        if (localSelfArmStatusReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(LocalSelfArmStatus.ACTION_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(localSelfArmStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(localSelfArmStatusReceiver, filter);
        }
        localSelfArmStatusReceiverRegistered = true;
    }

    private void unregisterLocalSelfArmStatusReceiver() {
        if (!localSelfArmStatusReceiverRegistered) {
            return;
        }
        localSelfArmStatusReceiverRegistered = false;
        try {
            unregisterReceiver(localSelfArmStatusReceiver);
        } catch (IllegalArgumentException ignored) {
            // Receiver was not registered.
        }
    }

    private LinearLayout.LayoutParams fullWidth(int height) {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height);
    }

    private LinearLayout.LayoutParams weighted(int height, float weight) {
        return new LinearLayout.LayoutParams(0, height, weight);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class LaunchAppInfo {
        final String label;
        final String packageName;

        LaunchAppInfo(String label, String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    private enum MappingTarget {
        TRIPLE_TAP,
        QUADRUPLE_TAP,
        ONE_TAP_SWIPE_UP,
        ONE_TAP_SWIPE_DOWN,
        TWO_TAP_SWIPE_UP,
        TWO_TAP_SWIPE_DOWN
    }

    private enum Screen {
        HOME,
        MODES,
        MAPPING,
        TRIPLE_TAP_MAPPING,
        QUADRUPLE_TAP_MAPPING,
        ONE_TAP_SWIPE_UP_MAPPING,
        ONE_TAP_SWIPE_DOWN_MAPPING,
        TWO_TAP_SWIPE_UP_MAPPING,
        TWO_TAP_SWIPE_DOWN_MAPPING,
        LAUNCH_APP_PICKER,
        SYSTEM,
        UPDATES,
        FORGET_CONFIRM,
        PROBE,
        HEALTH,
        HEALTH_METRIC,
        HEALTH_INTERVAL,
        HEALTH_AUTOSYNC,
        HEALTH_STEPS,
        HEALTH_SLEEP,
        HEALTH_SLEEP_DETAIL,
        HEALTH_BACKUP
    }
}
