package com.phonebridge.android;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.lang.ref.WeakReference;

/** Explicit, verified requests for foldable device states exposed by One UI. */
public final class DeviceModeActivity extends Activity {
    public static final String EXTRA_REQUESTED_MODE = "com.phonebridge.android.REQUESTED_DEVICE_MODE";
    private static final int REQUEST_SHIZUKU = 723;
    private static final int USER_SERVICE_VERSION = 2;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile ICoverMirrorService service;
    private boolean bindRequested;
    private boolean permissionRequestPending;
    private boolean permissionDenied;
    private boolean fixedFoldedNoInner;
    private String pendingMode;
    private TextView status;

    private static volatile WeakReference<DeviceModeActivity> activeActivity =
            new WeakReference<>(null);

    // The mirror Activity binds the same Shizuku UserServiceArgs/tag. Keep this
    // connection process-wide and weakly reference the screen so one page cannot
    // unbind/clear the mirror host's shared Shizuku callbacks.
    private static final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            DeviceModeActivity activity = activeActivity.get();
            if (activity != null) activity.handleUserServiceConnected(binder);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            DeviceModeActivity activity = activeActivity.get();
            if (activity != null) activity.handleUserServiceDisconnected();
        }
    };

    private final Shizuku.OnBinderReceivedListener binderListener = this::bindUserService;
    private final Shizuku.OnRequestPermissionResultListener permissionListener = (requestCode, grantResult) -> {
        if (requestCode != REQUEST_SHIZUKU) return;
        permissionRequestPending = false;
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            permissionDenied = false;
            bindUserService();
        } else {
            permissionDenied = true;
            updateStatus("未授予 Shizuku 权限；未修改设备状态。点击“重新连接 / 请求 Shizuku 权限”可再次尝试。");
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        fixedFoldedNoInner = getSharedPreferences("phonebridge_device_profile", MODE_PRIVATE)
                .getBoolean("fixed_folded_no_inner", false);
        activeActivity = new WeakReference<>(this);
        pendingMode = getIntent().getStringExtra(EXTRA_REQUESTED_MODE);
        buildUi();
        Shizuku.addBinderReceivedListenerSticky(binderListener);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        bindUserService();
    }

    @Override protected void onResume() {
        super.onResume();
        if (service == null && !permissionRequestPending && !permissionDenied) bindUserService();
    }

    private void handleUserServiceConnected(IBinder binder) {
        if (isFinishing() || isDestroyed()) return;
        bindRequested = false;
        service = ICoverMirrorService.Stub.asInterface(binder);
        if (service == null) {
            updateStatus("Shizuku 已连接，但系统状态服务不可用。");
            return;
        }
        updateStatus("Shizuku 系统状态服务已连接。请选择工作模式；只有 One UI 明确公开的状态才会被请求。");
        String requested = pendingMode;
        if (requested != null) requestMode(requested);
    }

    private void handleUserServiceDisconnected() {
        if (isFinishing() || isDestroyed()) return;
        service = null;
        bindRequested = false;
        updateStatus("系统状态服务连接已断开；返回页面或重新连接 Shizuku 后可重试。");
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        activeActivity = new WeakReference<>(this);
        fixedFoldedNoInner = getSharedPreferences("phonebridge_device_profile", MODE_PRIVATE)
                .getBoolean("fixed_folded_no_inner", false);
        pendingMode = intent.getStringExtra(EXTRA_REQUESTED_MODE);
        permissionDenied = false;
        buildUi();
        if (pendingMode != null && service != null) {
            requestMode(pendingMode);
        } else if (service == null) {
            bindUserService();
        } else {
            updateStatus(fixedFoldedNoInner
                    ? "Shizuku 已连接。当前固定折叠配置已禁用单内屏模式；可选择双屏、单外屏或交还 One UI 自动控制。"
                    : "Shizuku 系统状态服务已连接。请选择工作模式，或检查 One UI 支持的设备状态。");
        }
    }

    private Shizuku.UserServiceArgs userServiceArgs() {
        return new Shizuku.UserServiceArgs(new ComponentName(this, CoverMirrorUserService.class))
                .processNameSuffix("cover_mirror")
                .tag("phonebridge-cover-mirror")
                .debuggable((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                .version(USER_SERVICE_VERSION);
    }

    private void buildUi() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        content.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("屏幕工作模式");
        title.setTextSize(24f);
        title.setTextColor(0xFF172033);
        content.addView(title);

        TextView explanation = new TextView(this);
        explanation.setText("PhoneBridge 只请求 One UI 当前公开的折叠设备状态，并在系统确认后报告成功。自动模式会清除临时覆盖，把折叠状态交还 One UI。");
        explanation.setTextSize(14f);
        explanation.setTextColor(0xFF596273);
        explanation.setPadding(0, dp(8), 0, dp(12));
        content.addView(explanation);

        status = new TextView(this);
        status.setText("正在连接 Shizuku……");
        status.setTextSize(14f);
        status.setTextColor(0xFF172033);
        status.setPadding(0, 0, 0, dp(12));
        content.addView(status);

        addModeButton(content, "双屏工作（请求并发内外屏）", "dual", true);
        addModeButton(content,
                fixedFoldedNoInner ? "单内屏工作（固定折叠配置下不可用）" : "单内屏工作（请求 OPENED / OPEN）",
                "inner", !fixedFoldedNoInner);
        addModeButton(content, "单外屏工作（请求 CLOSED / FOLDED）", "cover", true);
        addModeButton(content, "根据折叠状态自动切换（交还 One UI）", "auto", true);

        Button retry = new Button(this);
        retry.setText("重新连接 / 请求 Shizuku 权限");
        retry.setAllCaps(false);
        retry.setOnClickListener(v -> {
            if (permissionRequestPending) return;
            permissionDenied = false;
            bindUserService();
        });
        content.addView(retry, buttonParams());

        Button inspect = new Button(this);
        inspect.setText("检查 One UI 支持的设备状态");
        inspect.setAllCaps(false);
        inspect.setOnClickListener(v -> inspectDeviceStates());
        content.addView(inspect, buttonParams());

        Button back = new Button(this);
        back.setText("返回");
        back.setAllCaps(false);
        back.setOnClickListener(v -> finish());
        content.addView(back, buttonParams());

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
        if (fixedFoldedNoInner) {
            updateStatus("当前启用了拆除内屏 / 固定折叠配置。为避免请求不存在的内屏，单内屏模式已禁用。");
        }
    }

    private void addModeButton(LinearLayout parent, String label, String mode, boolean enabled) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setEnabled(enabled);
        button.setOnClickListener(v -> requestMode(mode));
        parent.addView(button, buttonParams());
    }

    private LinearLayout.LayoutParams buttonParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void bindUserService() {
        if (service != null || bindRequested) return;
        if (!Shizuku.pingBinder()) {
            updateStatus("Shizuku 当前不可用。请先启动 Shizuku，再返回此页面连接；尚未修改设备状态。");
            return;
        }
        try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                if (permissionDenied) {
                    updateStatus("尚未授予 Shizuku 权限；点击“重新连接 / 请求 Shizuku 权限”后再试。");
                    return;
                }
                if (!permissionRequestPending) {
                    permissionRequestPending = true;
                    Shizuku.requestPermission(REQUEST_SHIZUKU);
                    updateStatus("等待你授予 PhoneBridge Shizuku 权限……");
                }
                return;
            }
            bindRequested = true;
            Shizuku.bindUserService(userServiceArgs(), connection);
            updateStatus("正在连接 One UI 设备状态服务……");
        } catch (Throwable failure) {
            bindRequested = false;
            permissionRequestPending = false;
            updateStatus("Shizuku 连接失败：" + (failure.getMessage() == null ? "系统暂不可用" : failure.getMessage()));
        }
    }

    private void requestMode(String mode) {
        if ("inner".equals(mode) && fixedFoldedNoInner) {
            pendingMode = null;
            updateStatus("当前设备配置为拆除内屏 / 固定折叠，已阻止请求单内屏状态。");
            return;
        }
        ICoverMirrorService target = service;
        if (target == null) {
            pendingMode = mode;
            updateStatus("系统状态服务尚未连接，正在尝试连接后执行所选模式……");
            bindUserService();
            return;
        }
        pendingMode = null;
        updateStatus("正在请求 One UI 切换屏幕工作模式：" + mode + "……");
        try {
            worker.execute(() -> {
                String result;
                try {
                    result = target.setDeviceState(mode);
                } catch (Exception failure) {
                    result = "ERROR: 状态切换调用失败：" +
                            (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
                }
                final String finalResult = result;
                main.post(() -> {
                    if (!isFinishing() && !isDestroyed()) updateStatus(finalResult);
                });
            });
        } catch (RejectedExecutionException rejected) {
            updateStatus("模式切换任务未能启动；请重新打开此页面。");
        }
    }

    private void inspectDeviceStates() {
        ICoverMirrorService target = service;
        if (target == null) {
            updateStatus("系统状态服务尚未连接，正在尝试连接……");
            bindUserService();
            return;
        }
        updateStatus("正在读取 One UI 支持的设备状态、当前状态和显示/触控映射……");
        try {
            worker.execute(() -> {
                String result;
                try {
                    result = target.getDeviceStateStatus();
                } catch (Exception failure) {
                    result = "读取设备状态失败：" +
                            (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
                }
                final String finalResult = result;
                main.post(() -> {
                    if (!isFinishing() && !isDestroyed()) updateStatus(finalResult);
                });
            });
        } catch (RejectedExecutionException rejected) {
            updateStatus("诊断任务未能启动；请重新打开此页面。");
        }
    }

    private void updateStatus(String message) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (status != null) status.setText(message);
        } else {
            main.post(() -> { if (status != null && !isDestroyed()) status.setText(message); });
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(binderListener);
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        if (activeActivity.get() == this) activeActivity = new WeakReference<>(null);
        // Do not unbind the shared daemon service here: CoverMirrorActivity uses the
        // same UserServiceArgs/tag and must retain its own active mirror connection.
        worker.shutdownNow();
        super.onDestroy();
    }
}
