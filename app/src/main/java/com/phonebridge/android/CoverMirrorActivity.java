package com.phonebridge.android;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.ScrollView;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.lang.ref.WeakReference;

import rikka.shizuku.Shizuku;

/** Mirrors the system's default display onto the Z Flip cover display. */
public class CoverMirrorActivity extends Activity {
    private static final int REQUEST_SHIZUKU = 721;
    private static final int USER_SERVICE_VERSION = 1;
    private static final String ACTION_SHOW = "com.phonebridge.android.action.SHOW_COVER_MIRROR";
    // Shared between the Activity thread, Shizuku callbacks, and mirror/input workers.
    private static volatile ICoverMirrorService bridge;
    private static volatile IBinder bridgeBinder;
    private static final Object bridgeLock = new Object();
    private static volatile IBinder.DeathRecipient bridgeDeathRecipient;
    private static volatile boolean bindRequested;
    // Shizuku keeps daemon UserServices alive beyond an Activity. A process-wide
    // connection must therefore never capture an Activity strongly.
    private static volatile WeakReference<CoverMirrorActivity> activeHost = new WeakReference<>(null);
    private static final java.util.concurrent.atomic.AtomicInteger hostEpochCounter =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile int activeHostEpoch;
    private int hostEpoch;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Keep injected input ordered while never blocking the cover-screen UI thread.
    private final ThreadPoolExecutor inputQueue = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), r -> {
                Thread thread = new Thread(r, "PhoneBridge-CoverInput");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    // SurfaceControl reflection and Shizuku Binder calls can block; never run them on the UI thread.
    // One process-wide queue preserves attach/detach ordering across Activity recreation.
    // A per-Activity executor could let an old host's delayed attach overtake its replacement.
    private static final java.util.concurrent.ExecutorService mirrorQueue =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "PhoneBridge-CoverMirror");
                thread.setDaemon(true);
                return thread;
            });
    private volatile int surfaceGeneration;
    private SurfaceView surface;
    private LinearLayout mirrorRoot;
    private TextView status;
    private boolean isCoverHost;
    private boolean fixedFoldedLaunch;
    private volatile boolean surfaceReady;
    private float downX, downY;
    private float maxTouchDistance;
    private int touchSlop;
    private long downAt;
    private boolean multiTouch;
    private int sourceWidth, sourceHeight, sourceRotation = Surface.ROTATION_0;
    // A gesture must use one stable source/host geometry from DOWN through UP.
    private int gestureSourceWidth, gestureSourceHeight, gestureSourceRotation;
    private int gestureHostWidth, gestureHostHeight;
    private int attachedSourceWidth, attachedSourceHeight, attachedSourceRotation;
    private int attachedHostWidth, attachedHostHeight;
    private boolean mirrorGeometryReady;
    // Bounded retry state for transient SurfaceControl/Binder attach failures.
    private int attachRetryGeneration = -1;
    private int attachRetryAttempt;
    // A replacement Shizuku Binder gets a fresh bounded retry window even when
    // Android keeps the same Surface generation alive across the reconnect.
    private ICoverMirrorService attachRetryService;
    private int hostDisplayId = Display.INVALID_DISPLAY;
    // Display ID discovered while Shizuku is reconnecting; consumed once the service returns.
    private volatile int pendingCoverDisplayId = Display.INVALID_DISPLAY;
    private int coverLaunchToken;
    // Invalidates delayed display-recovery work when a panel disappears or is re-added.
    private volatile int displayRecoveryGeneration;
    private boolean downInsideImage;
    private boolean hostResumed;
    private boolean displayListenerRegistered;
    // Prevent a reused, already-connected Shizuku Binder from launching the
    // cover host more than once for the same launcher Activity instance.
    private boolean launcherActionStarted;
    private int reconnectAttempts;
    private final Runnable reconnectService = new Runnable() {
        @Override public void run() {
            if (!hostResumed || bridge != null) return;
            reconnectAttempts++;
            if (!Shizuku.pingBinder()) {
                updateStatus("Shizuku 当前不可用，正在等待服务恢复……（第 " + reconnectAttempts + " 次尝试）");
            } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                updateStatus("Shizuku 权限已失效，请重新授权后连接系统显示服务。");
                return;
            } else {
                bindUserService();
            }
            // Keep recovering while the cover host remains visible. A short outage
            // should not permanently disable recovery after five attempts; exponential
            // backoff limits background work and caps the retry interval at 30 seconds.
            if (bridge == null && hostResumed) {
                long retryDelay = Math.min(30000L,
                        2000L << Math.min(4, Math.max(0, reconnectAttempts - 1)));
                scheduleReconnect(retryDelay);
            }
        }
    };
    private final Runnable refreshMirror = () -> attachWhenReady();
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) {
            // A launch Intent can mark this Activity as the cover host before
            // Android finishes assigning its secondary Display. In that window
            // hostDisplayId may still be DEFAULT_DISPLAY (0), not INVALID_DISPLAY.
            // Treat both values as unresolved so a late display enumeration can
            // recover the host instead of leaving it permanently on the default.
            if (isDestroyed() || !isCoverHost || hostDisplayId > Display.DEFAULT_DISPLAY) return;
            // A later removal/re-add invalidates every retry from this generation.
            final int recoveryGeneration = ++displayRecoveryGeneration;
            main.post(() -> recoverCoverDisplay(recoveryGeneration, 0));
        }
        @Override public void onDisplayRemoved(int displayId) {
            if (isDestroyed() || !isCoverHost || displayId != hostDisplayId) return;
            // Do not finish immediately: the cover panel may re-enumerate under a
            // different logical ID. Keep listening and wait for onDisplayAdded.
            hostDisplayId = Display.INVALID_DISPLAY;
            displayRecoveryGeneration++;
            pendingCoverDisplayId = Display.INVALID_DISPLAY;
            mirrorGeometryReady = false;
            surfaceReady = false;
            surfaceGeneration++;
            main.removeCallbacks(refreshMirror);
            // The old Surface may disappear without a normal Activity finish. Queue
            // explicit mirror removal before any later re-attach, otherwise a stale
            // SurfaceControl handle can make attachCoverSurface reject the new panel.
            final int removedHostEpoch = hostEpoch;
            final CoverMirrorActivity removedHost = CoverMirrorActivity.this;
            final ICoverMirrorService service = bridge;
            if (service != null) {
                try {
                    mirrorQueue.execute(() -> {
                        if (activeHost.get() != removedHost || activeHostEpoch != removedHostEpoch) return;
                        try {
                            String cleanup = service.detachCoverSurface();
                            Log.i("PhoneBridgeMirror", "Removed-display mirror cleanup: " + cleanup);
                        } catch (Exception error) {
                            Log.w("PhoneBridgeMirror", "Removed-display mirror cleanup failed", error);
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    Log.w("PhoneBridgeMirror", "Mirror queue rejected removed-display cleanup", rejected);
                }
            }
            updateStatus("外屏暂时断开，正在等待系统重新识别外屏……");
        }
        @Override public void onDisplayChanged(int displayId) {
            if (!isDestroyed() && isCoverHost
                    && (displayId == Display.DEFAULT_DISPLAY || displayId == hostDisplayId)) {
                mirrorGeometryReady = false;
                updateCoverLayoutWeights();
                main.removeCallbacks(refreshMirror);
                main.postDelayed(refreshMirror, 180L);
            }
        }
    };

    private static void clearBridgeIfCurrent(IBinder deadBinder) {
        CoverMirrorActivity host;
        synchronized (bridgeLock) {
            if (deadBinder != null && bridgeBinder != deadBinder) return;
            if (deadBinder == null && bridgeBinder != null && bridgeBinder.isBinderAlive()) return;
            IBinder oldBinder = bridgeBinder;
            IBinder.DeathRecipient oldRecipient = bridgeDeathRecipient;
            bridgeBinder = null;
            bridgeDeathRecipient = null;
            bridge = null;
            bindRequested = false;
            if (oldBinder != null && oldRecipient != null) {
                try { oldBinder.unlinkToDeath(oldRecipient, 0); }
                catch (Throwable ignored) { }
            }
        }
        host = activeHost.get();
        if (host != null) {
            host.main.post(() -> {
                if (activeHost.get() != host) return;
                host.mirrorGeometryReady = false;
                host.updateStatus("系统显示辅助服务连接已中断，正在尝试重新连接……");
                host.reconnectAttempts = 0;
                host.main.removeCallbacks(host.reconnectService);
                if (host.hostResumed) host.main.postDelayed(host.reconnectService, 1200L);
            });
        }
    }

    private static final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder == null || !binder.isBinderAlive()) {
                synchronized (bridgeLock) {
                    if (bridgeBinder == binder || bridgeBinder == null) {
                        if (bridgeBinder == binder) {
                            bridgeBinder = null;
                            bridgeDeathRecipient = null;
                            bridge = null;
                        }
                        bindRequested = false;
                    }
                }
                CoverMirrorActivity host = activeHost.get();
                if (host != null) host.main.post(() -> {
                    if (activeHost.get() == host && host.hostResumed && bridge == null) {
                        host.main.removeCallbacks(host.reconnectService);
                        host.main.postDelayed(host.reconnectService, 500L);
                    }
                });
                return;
            }
            boolean accepted = false;
            boolean retryRequired = false;
            synchronized (bridgeLock) {
                if (!binder.isBinderAlive()) return;
                if (bridgeBinder == binder && bridge != null) {
                    bindRequested = false;
                    accepted = true;
                } else {
                    IBinder oldBinder = bridgeBinder;
                    IBinder.DeathRecipient oldRecipient = bridgeDeathRecipient;
                    if (oldBinder != null && oldRecipient != null) {
                        try { oldBinder.unlinkToDeath(oldRecipient, 0); }
                        catch (Throwable ignored) { }
                    }
                    final IBinder connectedBinder = binder;
                    IBinder.DeathRecipient recipient = () -> clearBridgeIfCurrent(connectedBinder);
                    try {
                        binder.linkToDeath(recipient, 0);
                        bridgeBinder = binder;
                        bridgeDeathRecipient = recipient;
                        bridge = ICoverMirrorService.Stub.asInterface(binder);
                        bindRequested = false;
                        accepted = bridge != null;
                    } catch (android.os.RemoteException alreadyDead) {
                        bridgeBinder = null;
                        bridgeDeathRecipient = null;
                        bridge = null;
                        bindRequested = false;
                        retryRequired = true;
                    }
                }
            }
            if (retryRequired) {
                CoverMirrorActivity host = activeHost.get();
                if (host != null) host.main.post(() -> {
                    if (activeHost.get() == host && host.hostResumed && bridge == null) {
                        host.main.removeCallbacks(host.reconnectService);
                        host.main.postDelayed(host.reconnectService, 500L);
                    }
                });
            }
            if (!accepted) return;
            CoverMirrorActivity host = activeHost.get();
            if (host != null) {
                host.main.post(() -> {
                    if (activeHost.get() != host || bridgeBinder != binder) return;
                    host.reconnectAttempts = 0;
                    host.main.removeCallbacks(host.reconnectService);
                    host.onMirrorServiceConnected();
                });
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            // Shizuku may deliver a delayed disconnect after a replacement Binder
            // has already connected. Never clear a still-live current Binder.
            clearBridgeIfCurrent(null);
        }
    };
    private final Shizuku.OnBinderReceivedListener binderListener = () -> bindUserService();
    private final Shizuku.OnRequestPermissionResultListener permissionListener = (requestCode, grantResult) -> {
        if (requestCode == REQUEST_SHIZUKU && grantResult == PackageManager.PERMISSION_GRANTED) bindUserService();
        else updateStatus("未授予 Shizuku 权限。请授权后重新打开镜像。");
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        int displayId = 0;
        if (android.os.Build.VERSION.SDK_INT >= 30 && getDisplay() != null) displayId = getDisplay().getDisplayId();
        hostDisplayId = displayId;
        coverLaunchToken = getIntent().getIntExtra("phonebridge_launch_token", 0);
        fixedFoldedLaunch = getIntent().getBooleanExtra("phonebridge_fixed_folded_no_inner", false);
        isCoverHost = displayId != Display.DEFAULT_DISPLAY || getIntent().getBooleanExtra("phonebridge_cover_host", false);
        if (isCoverHost) {
            activeHost = new WeakReference<>(this);
            hostEpoch = hostEpochCounter.incrementAndGet();
            activeHostEpoch = hostEpoch;
        } else if (activeHost.get() == null) {
            // Keep the launcher reachable for the initial Shizuku bind, but do not
            // replace a live external-display host when the main app is opened later.
            activeHost = new WeakReference<>(this);
        }
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        if (isCoverHost) buildMirrorUi();
        else buildLauncherUi();
        Shizuku.addBinderReceivedListenerSticky(binderListener);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        bindUserService();
    }

    private Shizuku.UserServiceArgs userServiceArgs() {
        return new Shizuku.UserServiceArgs(new ComponentName(this, CoverMirrorUserService.class))
                .processNameSuffix("cover_mirror").tag("phonebridge-cover-mirror")
                .debuggable((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                .version(USER_SERVICE_VERSION);
    }

    /**
     * Re-discovers the Flex display and retries a failed recovery with bounded
     * backoff. This is deliberately separate from Shizuku reconnection: a live
     * Binder does not imply that startCoverMirror succeeded.
     */
    private void recoverCoverDisplay(int recoveryGeneration, int attempt) {
        if (isDestroyed() || !isCoverHost || recoveryGeneration != displayRecoveryGeneration
                || activeHost.get() != this || activeHostEpoch != hostEpoch) return;
        int recoveredDisplayId = findCoverDisplayId();
        if (recoveredDisplayId <= 0) {
            hostDisplayId = Display.INVALID_DISPLAY;
            pendingCoverDisplayId = Display.INVALID_DISPLAY;
            updateStatus("正在等待系统完成外屏识别……（恢复尝试 " + (attempt + 1) + "/6）");
            scheduleCoverDisplayRecoveryRetry(recoveryGeneration, attempt);
            return;
        }
        hostDisplayId = recoveredDisplayId;
        pendingCoverDisplayId = recoveredDisplayId;
        updateStatus("检测到外屏 Display " + recoveredDisplayId + "，正在恢复镜像窗口……");
        final ICoverMirrorService service = bridge;
        if (service == null) {
            // Preserve the display ID for onMirrorServiceConnected; Binder recovery
            // will invoke this method again and revalidate the display before launch.
            scheduleReconnect(500L);
            return;
        }
        pendingCoverDisplayId = Display.INVALID_DISPLAY;
        try {
            mirrorQueue.execute(() -> {
                if (activeHost.get() != this || activeHostEpoch != hostEpoch
                        || recoveryGeneration != displayRecoveryGeneration
                        || hostDisplayId != recoveredDisplayId || service != bridge) return;
                try {
                    String result = service.startCoverMirror(recoveredDisplayId);
                    main.post(() -> {
                        if (isDestroyed() || !isCoverHost || activeHost.get() != this
                                || recoveryGeneration != displayRecoveryGeneration
                                || hostDisplayId != recoveredDisplayId) return;
                        updateStatus(result);
                        if (result != null && result.startsWith("已确认镜像窗口实际运行于外屏 Display ")) {
                            main.removeCallbacks(refreshMirror);
                            main.postDelayed(refreshMirror, 350L);
                        } else {
                            pendingCoverDisplayId = recoveredDisplayId;
                            scheduleCoverDisplayRecoveryRetry(recoveryGeneration, attempt);
                        }
                    });
                } catch (Exception error) {
                    main.post(() -> {
                        if (recoveryGeneration != displayRecoveryGeneration
                                || isDestroyed() || !isCoverHost || hostDisplayId != recoveredDisplayId) return;
                        pendingCoverDisplayId = recoveredDisplayId;
                        updateStatus("外屏已识别，但镜像恢复失败：" + error.getMessage());
                        scheduleCoverDisplayRecoveryRetry(recoveryGeneration, attempt);
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            pendingCoverDisplayId = recoveredDisplayId;
            updateStatus("外屏已识别，但恢复任务未能排队；稍后重试……");
            Log.w("PhoneBridgeMirror", "Mirror queue rejected display recovery", rejected);
            scheduleCoverDisplayRecoveryRetry(recoveryGeneration, attempt);
        }
    }

    private void scheduleCoverDisplayRecoveryRetry(int recoveryGeneration, int attempt) {
        if (attempt >= 5) {
            updateStatus("外屏镜像自动恢复已达到本轮重试上限；外屏仍可重新插拔触发新一轮恢复。");
            return;
        }
        final long delayMs = Math.min(8000L, 500L << attempt);
        main.postDelayed(() -> recoverCoverDisplay(recoveryGeneration, attempt + 1), delayMs);
    }

    private void scheduleReconnect(long delayMs) {
        if (!hostResumed || bridge != null) return;
        main.removeCallbacks(reconnectService);
        main.postDelayed(reconnectService, Math.max(250L, delayMs));
    }

    private void bindUserService() {
        if (!Shizuku.pingBinder()) {
            updateStatus("Shizuku 当前不可用；请启动无线调试并保持此页面，PhoneBridge 将自动重试连接。");
            scheduleReconnect(2000L);
            return;
        }
        try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(REQUEST_SHIZUKU);
                updateStatus("等待你授予 PhoneBridge Shizuku 权限……");
                return;
            }
            if (bridge == null && !bindRequested) {
                bindRequested = true;
                Shizuku.bindUserService(userServiceArgs(), connection);
                updateStatus("正在连接系统显示辅助服务……");
            } else if (bridge != null) {
                // The daemon UserService may already be bound from a previous Activity.
                // In that case no new onServiceConnected callback is guaranteed, so
                // explicitly resume the launcher action instead of leaving the page idle.
                if (isCoverHost) attachWhenReady();
                else onMirrorServiceConnected();
            }
        } catch (Throwable e) {
            bindRequested = false;
            updateStatus("Shizuku 连接失败：" + e.getMessage());
            scheduleReconnect(2000L);
        }
    }

    private void reportActualHostDisplay() {
        if (!isCoverHost || coverLaunchToken <= 0) return;
        Display actualDisplay = android.os.Build.VERSION.SDK_INT >= 30 ? getDisplay() : null;
        if (actualDisplay == null) return;
        final int actualDisplayId = actualDisplay.getDisplayId();
        // During Activity migration Android can briefly deliver the launch intent
        // before getDisplay() is ready. Never report the default/invalid placeholder
        // as the final location; a Surface callback will retry this report.
        if (actualDisplayId <= Display.DEFAULT_DISPLAY) return;
        hostDisplayId = actualDisplayId;
        ICoverMirrorService service = bridge;
        if (service == null) return;
        final int token = coverLaunchToken;
        // Do not use mirrorQueue here: startCoverMirror may be waiting for this
        // very report while a recovery request occupies that queue.
        Thread reporter = new Thread(() -> {
            if (activeHost.get() != CoverMirrorActivity.this
                    || activeHostEpoch != hostEpoch || token != coverLaunchToken) return;
            try {
                String report = service.reportHostDisplay(token, actualDisplayId);
                Log.i("PhoneBridgeMirror", "Host display report: " + report);
            } catch (Exception error) {
                Log.w("PhoneBridgeMirror", "Unable to report actual host display", error);
            }
        }, "PhoneBridge-host-display-report");
        reporter.setDaemon(true);
        reporter.start();
    }

    private void onMirrorServiceConnected() {
        reportActualHostDisplay();
        if (fixedFoldedLaunch) {
            if (launcherActionStarted) return;
            launcherActionStarted = true;
            applyFixedFoldedState();
        } else if (isCoverHost) {
            ICoverMirrorService service = bridge;
            if (service == null) {
                scheduleReconnect(500L);
                return;
            }
            int recoveredDisplayId = pendingCoverDisplayId;
            if (recoveredDisplayId > 0 || hostDisplayId == Display.INVALID_DISPLAY) {
                final int recoveryGeneration = displayRecoveryGeneration;
                recoverCoverDisplay(recoveryGeneration, 0);
            } else {
                attachWhenReady();
            }
        } else {
            if (launcherActionStarted) return;
            launcherActionStarted = true;
            ICoverMirrorService service = bridge;
            new Thread(() -> {
                String result;
                try {
                    int targetDisplay = findCoverDisplayId();
                    result = targetDisplay > 0
                            ? service.startCoverMirror(targetDisplay)
                            : "未能识别 Flex Window 外屏；请检查显示器诊断。";
                } catch (Exception error) {
                    result = "启动外屏镜像失败：" + error.getMessage();
                }
                String finalResult = result;
                main.post(() -> {
                    updateStatus(finalResult);
                    if (finalResult.startsWith("已确认镜像窗口实际运行于外屏 Display ")) {
                        main.postDelayed(CoverMirrorActivity.this::finish, 500L);
                    } else {
                        // Keep the launcher visible after a failed request so the
                        // user can read the reason and retry without reopening the page.
                        launcherActionStarted = false;
                    }
                });
            }, "PhoneBridge-cover-launch").start();
        }
    }

    private void buildLauncherUi() {
        LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); layout.setPadding(28, 28, 28, 28);
        TextView title = new TextView(this); title.setText("内屏完整画面 → Z Flip 外屏"); title.setTextSize(22); layout.addView(title);
        status = new TextView(this); status.setText("正在准备 Shizuku 授权……"); layout.addView(status);
        Button retry = new Button(this); retry.setText("重新连接并启动外屏镜像"); retry.setOnClickListener(v -> bindUserService()); layout.addView(retry);
        Button inspect = new Button(this);
        inspect.setText("检查 One UI 支持的折叠状态");
        inspect.setOnClickListener(v -> inspectDeviceStates());
        layout.addView(inspect);
        Button restore = new Button(this); restore.setText("恢复系统自动折叠状态"); restore.setOnClickListener(v -> restoreDeviceState()); layout.addView(restore);
        Button close = new Button(this); close.setText("返回"); close.setOnClickListener(v -> finish()); layout.addView(close);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(layout);
        setContentView(scroll);
    }

    /** Run the Samsung state transition off the UI thread, then attach/start the cover mirror. */
    private void applyFixedFoldedState() {
        ICoverMirrorService service = bridge;
        if (service == null) {
            launcherActionStarted = false;
            updateStatus("系统控制服务尚未连接。");
            return;
        }
        updateStatus("正在请求 One UI 启用双屏逻辑状态……");
        new Thread(() -> {
            try {
                String state = service.setDeviceState("dual");
                if (state == null || !state.startsWith("OK:")) {
                    main.post(() -> {
                        launcherActionStarted = false;
                        updateStatus("双屏逻辑状态未启用：\n" + state);
                    });
                    return;
                }
                if (isCoverHost) {
                    main.postDelayed(() -> {
                        updateStatus(state + "\n正在附着主逻辑屏幕画面……");
                        attachWhenReady();
                    }, 700L);
                } else {
                    int targetDisplay = findCoverDisplayId();
                    String launched = targetDisplay > 0
                            ? service.startCoverMirror(targetDisplay)
                            : "未识别到 Flex Window 外屏；请查看显示设备诊断。";
                    main.post(() -> {
                        updateStatus(state + "\n" + launched);
                        if (launched.startsWith("已确认镜像窗口实际运行于外屏 Display ")) {
                            main.postDelayed(CoverMirrorActivity.this::finish, 500L);
                        } else {
                            // Keep the launcher visible when display discovery or Activity
                            // launch fails; the user can inspect diagnostics and retry.
                            launcherActionStarted = false;
                        }
                    });
                }
            } catch (Exception error) {
                main.post(() -> {
                    launcherActionStarted = false;
                    updateStatus("固定折叠模式启动失败：" + error.getMessage());
                });
            }
        }, "PhoneBridge-device-state").start();
    }

    private void inspectDeviceStates() {
        ICoverMirrorService service = bridge;
        if (service == null) {
            updateStatus("系统控制服务尚未连接；请先连接 Shizuku。");
            return;
        }
        updateStatus("正在读取 One UI 支持的设备状态……");
        new Thread(() -> {
            try {
                String result = service.getDeviceStateStatus();
                main.post(() -> updateStatus(result));
            } catch (Exception error) {
                main.post(() -> updateStatus("读取系统设备状态失败：" + error.getMessage()));
            }
        }, "PhoneBridge-device-state-inspect").start();
    }

    private void restoreDeviceState() {
        ICoverMirrorService service = bridge;
        if (service == null) { updateStatus("系统控制服务尚未连接，无法恢复。"); return; }
        new Thread(() -> {
            try {
                String result = service.resetDeviceState();
                main.post(() -> {
                    updateStatus(result);
                    if (result.startsWith("OK:")) main.postDelayed(this::finish, 500L);
                });
            } catch (Exception error) {
                main.post(() -> updateStatus("恢复系统状态失败：" + error.getMessage()));
            }
        }, "PhoneBridge-device-state-reset").start();
    }

    private void buildMirrorUi() {
        mirrorRoot = new LinearLayout(this); mirrorRoot.setOrientation(LinearLayout.HORIZONTAL); mirrorRoot.setBackgroundColor(0xFF000000);
        LinearLayout root = mirrorRoot;
        LinearLayout left = actionColumn();
        addKeyButton(left, "返回", 4); addKeyButton(left, "主页", 3); addKeyButton(left, "多任务", 187);
        Button restoreState = new Button(this); restoreState.setText("恢复自动折叠"); restoreState.setTextSize(10); restoreState.setPadding(1, 3, 1, 3); left.addView(restoreState, new LinearLayout.LayoutParams(-1, 0, 1)); restoreState.setOnClickListener(v -> restoreDeviceState());
        FrameLayout center = new FrameLayout(this);
        surface = new SurfaceView(this); center.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        status = new TextView(this); status.setTextColor(0xFFFFFFFF); status.setTextSize(11); status.setBackgroundColor(0x99000000); status.setText("正在连接系统画面……");
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2); sp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL; center.addView(status, sp);
        LinearLayout right = actionColumn();
        addKeyButton(right, "音量+", 24); addKeyButton(right, "音量-", 25); addKeyButton(right, "锁屏", 26);
        float centerWeight = calculateCoverCenterWeight();
        float sideWeight = (1f - centerWeight) / 2f;
        root.addView(left, new LinearLayout.LayoutParams(0, -1, sideWeight));
        root.addView(center, new LinearLayout.LayoutParams(0, -1, centerWeight));
        root.addView(right, new LinearLayout.LayoutParams(0, -1, sideWeight));
        setContentView(root);
        // Surface callbacks can arrive late when Android moves this Activity between
        // displays. Ignore callbacks from a retired SurfaceView so its delayed
        // surfaceDestroyed() cannot invalidate the replacement view's ready Surface.
        final SurfaceView callbackSurface = surface;
        callbackSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                if (surface != callbackSurface || !isCoverHost) return;
                surfaceReady = true;
                surfaceGeneration++;
                reportActualHostDisplay();
                attachWhenReady();
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (surface != callbackSurface || !isCoverHost) return;
                surfaceReady = true;
                surfaceGeneration++;
                attachWhenReady();
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if (surface != callbackSurface) return;
                surfaceReady = false;
                surfaceGeneration++;
                mirrorGeometryReady = false;

                // A Surface can be destroyed while this Activity remains alive (for
                // example, during display migration or window recreation). Retire its
                // mirror unless a replacement host has already taken ownership.
                // The process-wide queue orders this cleanup against later attaches;
                // the epoch check makes a delayed old-host cleanup harmless.
                if (!isFinishing() && hostEpoch != 0) {
                    final int retiredEpoch = hostEpoch;
                    final ICoverMirrorService service = bridge;
                    if (service != null) {
                        try {
                            mirrorQueue.execute(() -> {
                                if (activeHost.get() != CoverMirrorActivity.this
                                        || activeHostEpoch != retiredEpoch
                                        || hostEpoch != retiredEpoch) return;
                                try {
                                    String cleanup = service.detachCoverSurface();
                                    Log.i("PhoneBridgeMirror",
                                            "Destroyed-surface mirror cleanup: " + cleanup);
                                } catch (Exception error) {
                                    Log.w("PhoneBridgeMirror",
                                            "Destroyed-surface mirror cleanup failed", error);
                                }
                            });
                        } catch (java.util.concurrent.RejectedExecutionException rejected) {
                            Log.w("PhoneBridgeMirror",
                                    "Mirror queue rejected destroyed-surface cleanup", rejected);
                        }
                    }
                }
            }
        });
        surface.setOnTouchListener((view, event) -> handleTouch(event));
    }

    private float calculateCoverCenterWeight() {
        readSourceSize();
        if (sourceWidth <= 0 || sourceHeight <= 0) return 0.62f;
        Display hostDisplay = ((DisplayManager) getSystemService(DISPLAY_SERVICE))
                .getDisplay(hostDisplayId);
        if (hostDisplay == null) return 0.62f;
        DisplayMetrics hostMetrics = new DisplayMetrics();
        hostDisplay.getRealMetrics(hostMetrics);
        if (hostMetrics.widthPixels <= 0 || hostMetrics.heightPixels <= 0) return 0.62f;
        float sourceAspect = sourceWidth / (float) sourceHeight;
        float hostAspect = hostMetrics.widthPixels / (float) hostMetrics.heightPixels;
        // Reserve a center column just wide enough for the source aspect ratio,
        // leaving the remaining cover width for useful shortcut controls.
        float imageFraction = sourceAspect / hostAspect;
        return Math.max(0.36f, Math.min(0.62f, imageFraction * 1.08f));
    }

    private void updateCoverLayoutWeights() {
        if (mirrorRoot == null || mirrorRoot.getChildCount() != 3) return;
        float centerWeight = calculateCoverCenterWeight();
        float sideWeight = (1f - centerWeight) / 2f;
        View left = mirrorRoot.getChildAt(0);
        View center = mirrorRoot.getChildAt(1);
        View right = mirrorRoot.getChildAt(2);
        LinearLayout.LayoutParams leftParams = (LinearLayout.LayoutParams) left.getLayoutParams();
        LinearLayout.LayoutParams centerParams = (LinearLayout.LayoutParams) center.getLayoutParams();
        LinearLayout.LayoutParams rightParams = (LinearLayout.LayoutParams) right.getLayoutParams();
        leftParams.weight = sideWeight;
        centerParams.weight = centerWeight;
        rightParams.weight = sideWeight;
        left.setLayoutParams(leftParams);
        center.setLayoutParams(centerParams);
        right.setLayoutParams(rightParams);
    }

    private LinearLayout actionColumn() {
        LinearLayout column = new LinearLayout(this); column.setOrientation(LinearLayout.VERTICAL); column.setGravity(android.view.Gravity.CENTER); column.setPadding(2, 8, 2, 8); return column;
    }
    private interface InputCommand { String run(ICoverMirrorService service) throws Exception; }

    private void enqueueInput(String failurePrefix, InputCommand command) {
        ICoverMirrorService service = bridge;
        if (service == null) { updateStatus("系统控制服务尚未连接。"); return; }
        try {
            inputQueue.execute(() -> {
                try {
                    String result = command.run(service);
                    boolean failed = result != null
                            && (result.startsWith("ERROR:") || (result.startsWith("exit=") && !result.startsWith("exit=0")));
                    if (failed) main.post(() -> updateStatus(failurePrefix + result));
                } catch (Exception error) {
                    main.post(() -> updateStatus(failurePrefix + error.getMessage()));
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException overloaded) {
            updateStatus("外屏操作过于频繁，部分操作未排队；请稍候再试。");
        }
    }

    private void addKeyButton(LinearLayout parent, String label, int keyCode) {
        Button button = new Button(this); button.setText(label); button.setTextSize(10); button.setMinWidth(0); button.setPadding(1, 3, 1, 3);
        parent.addView(button, new LinearLayout.LayoutParams(-1, 0, 1));
        button.setOnClickListener(v -> enqueueInput("按键转发失败：", service -> service.keyEvent(keyCode)));
    }

    private int findCoverDisplayId() {
        DisplayManager manager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        Display primary = manager.getDisplay(Display.DEFAULT_DISPLAY);
        if (primary == null) return -1;
        DisplayMetrics primaryMetrics = new DisplayMetrics(); primary.getRealMetrics(primaryMetrics);
        long primaryArea = (long) primaryMetrics.widthPixels * primaryMetrics.heightPixels;
        Display best = null; int bestScore = Integer.MIN_VALUE;
        for (Display candidate : manager.getDisplays()) {
            if (candidate.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            // Use public DisplayManager metadata only; Android's public Display API
            // does not expose the physical/virtual type classification here.
            DisplayMetrics metrics = new DisplayMetrics(); candidate.getRealMetrics(metrics);
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) continue;
            float ratio = Math.max(metrics.widthPixels, metrics.heightPixels) / (float) Math.min(metrics.widthPixels, metrics.heightPixels);
            long area = (long) metrics.widthPixels * metrics.heightPixels;
            String name = candidate.getName() == null ? "" : candidate.getName().toLowerCase(java.util.Locale.ROOT);
            int score = Integer.MIN_VALUE;
            boolean namedCover = name.contains("cover") || name.contains("flex") || name.contains("sub display");
            boolean clearlyExternal = name.contains("hdmi") || name.contains("displayport")
                    || name.contains("usb") || name.contains("wireless")
                    || name.contains("cast") || name.contains("external")
                    || name.contains("virtual") || name.contains("overlay");
            boolean compactSecondary = ratio <= 1.45f && area < primaryArea;
            if (namedCover && !clearlyExternal) score = 1000;
            else if (!clearlyExternal && compactSecondary) score = 100 - (int) (ratio * 10);
            // Display 1 is only a fallback for a compact secondary panel; never
            // select a landscape USB-C/HDMI portable monitor as the cover screen.
            if (candidate.getDisplayId() == 1 && !clearlyExternal && compactSecondary && score < 0) score = 50;
            if (score > bestScore) { bestScore = score; best = candidate; }
        }
        return best == null ? -1 : best.getDisplayId();
    }
    private void readSourceSize() {
        Display source = ((DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
        if (source == null) {
            sourceWidth = 0;
            sourceHeight = 0;
            return;
        }
        DisplayMetrics metrics = new DisplayMetrics();
        source.getRealMetrics(metrics);
        sourceWidth = metrics.widthPixels;
        sourceHeight = metrics.heightPixels;
        sourceRotation = source.getRotation();
    }

    private void attachWhenReady() {
        // A cover-host launch Intent is not proof that Android has assigned
        // this Activity to the secondary display yet. In particular, getDisplay()
        // can briefly be null during singleTask display migration; never attach the
        // system display mirror to the default display as a fallback.
        if (!isCoverHost || hostDisplayId <= Display.DEFAULT_DISPLAY
                || !surfaceReady || surface == null || bridge == null
                || android.os.Build.VERSION.SDK_INT < 29) return;
        mirrorGeometryReady = false;
        readSourceSize();
        final SurfaceControl host = surface.getSurfaceControl();
        final int hostWidth = surface.getWidth();
        final int hostHeight = surface.getHeight();
        final int sourceW = sourceWidth;
        final int sourceH = sourceHeight;
        final int rotation = sourceRotation;
        final int generation = surfaceGeneration;
        final ICoverMirrorService service = bridge;
        if (attachRetryGeneration != generation || attachRetryService != service) {
            attachRetryGeneration = generation;
            attachRetryService = service;
            attachRetryAttempt = 0;
        }
        if (host == null || !host.isValid() || hostWidth <= 0 || hostHeight <= 0
                || sourceW <= 0 || sourceH <= 0) {
            scheduleAttachRetry(generation, hostEpoch);
            return;
        }
        try {
            final int epoch = hostEpoch;
            mirrorQueue.execute(() -> {
                // A queued attach from a replaced Activity must never run after the
                // replacement host has become active. The process-wide epoch is not
                // changed when the main-screen launcher is opened while mirroring.
                if (epoch == 0 || epoch != activeHostEpoch || generation != surfaceGeneration
                        || !surfaceReady || service != bridge) return;
                try {
                    final String attachResult = service.attachCoverSurface(
                            host, hostWidth, hostHeight, sourceW, sourceH);
                    main.post(() -> {
                        // The Binder call may finish after this Activity has been
                        // replaced. Check both local Surface generation and process-wide
                        // host ownership before publishing geometry for touch mapping.
                        if (isFinishing() || activeHost.get() != this || hostEpoch != epoch
                                || activeHostEpoch != epoch || generation != surfaceGeneration
                                || !surfaceReady || service != bridge || surface == null) return;
                        // A display-rotation callback is not guaranteed to be delivered
                        // before this Binder completion. Re-read the live source geometry
                        // before publishing the transform as touch-ready, otherwise a late
                        // attach for the previous rotation could briefly accept stale input.
                        readSourceSize();
                        boolean sourceGeometryStillMatches = sourceWidth == sourceW
                                && sourceHeight == sourceH && sourceRotation == rotation;
                        if (!sourceGeometryStillMatches) {
                            mirrorGeometryReady = false;
                            updateStatus("检测到源屏方向在附着期间发生变化，正在重新同步显示画面……");
                            main.removeCallbacks(refreshMirror);
                            main.postDelayed(refreshMirror, 120L);
                            return;
                        }
                        SurfaceControl currentHost = surface.getSurfaceControl();
                        // A still-valid old SurfaceControl is not sufficient: SurfaceView
                        // may already have replaced its native surface while the Binder
                        // attach was in flight. Only publish touch-ready geometry when the
                        // exact SurfaceControl passed to attach is still the current one.
                        boolean hostSurfaceStillValid = host.isValid()
                                && currentHost == host && currentHost.isValid();
                        boolean attached = attachResult != null
                                && attachResult.startsWith("系统画面镜像已附着")
                                && hostSurfaceStillValid;
                        String displayResult = attachResult;
                        if (!hostSurfaceStillValid && attachResult != null
                                && attachResult.startsWith("系统画面镜像已附着")) {
                            displayResult = "外屏 Surface 在镜像附着完成前已失效，正在重新建立画面连接。";
                        }
                        updateStatus(displayResult + " · 源屏 " + sourceW + "×" + sourceH + " / rotation=" + rotation);
                        if (attached && surface.getWidth() == hostWidth && surface.getHeight() == hostHeight) {
                            attachRetryAttempt = 0;
                            attachedSourceWidth = sourceW;
                            attachedSourceHeight = sourceH;
                            attachedSourceRotation = rotation;
                            attachedHostWidth = hostWidth;
                            attachedHostHeight = hostHeight;
                            mirrorGeometryReady = true;
                            main.postDelayed(() -> {
                                if (status != null && generation == surfaceGeneration) status.setVisibility(View.GONE);
                            }, 1500);
                        } else {
                            mirrorGeometryReady = false;
                            scheduleAttachRetry(generation, epoch);
                        }
                    });
                } catch (Exception error) {
                    main.post(() -> {
                        if (activeHost.get() == this && hostEpoch == epoch && activeHostEpoch == epoch
                                && generation == surfaceGeneration) {
                            mirrorGeometryReady = false;
                            updateStatus("镜像附着失败：" + error.getMessage());
                            scheduleAttachRetry(generation, epoch);
                        }
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            updateStatus("镜像服务暂时繁忙，稍后自动重试。");
            scheduleAttachRetry(generation, hostEpoch);
        }
    }

    private void scheduleAttachRetry(int generation, int epoch) {
        if (attachRetryGeneration != generation || attachRetryAttempt >= 5) {
            if (attachRetryGeneration == generation && attachRetryAttempt >= 5) {
                updateStatus("镜像附着已达到本轮自动重试上限；Surface 状态变化后会重新尝试。");
            }
            return;
        }
        final int attempt = ++attachRetryAttempt;
        final long delayMs = Math.min(8000L, 500L << (attempt - 1));
        main.postDelayed(() -> {
            if (isDestroyed() || isFinishing() || !isCoverHost || !surfaceReady
                    || generation != surfaceGeneration || epoch != hostEpoch
                    || activeHost.get() != this || activeHostEpoch != epoch
                    || bridge == null || attachRetryGeneration != generation) return;
            attachWhenReady();
        }, delayMs);
    }

    private float[] mapToSource(float x, float y) {
        if (surface == null || sourceWidth <= 0 || sourceHeight <= 0) return null;
        float scale = Math.min(surface.getWidth() / (float) sourceWidth, surface.getHeight() / (float) sourceHeight);
        float offsetX = (surface.getWidth() - sourceWidth * scale) / 2f;
        float offsetY = (surface.getHeight() - sourceHeight * scale) / 2f;
        if (x < offsetX || x >= offsetX + sourceWidth * scale || y < offsetY || y >= offsetY + sourceHeight * scale) return null;
        return new float[]{
                Math.max(0f, Math.min(sourceWidth - 1f, (x - offsetX) / scale)),
                Math.max(0f, Math.min(sourceHeight - 1f, (y - offsetY) / scale))
        };
    }
    private boolean handleTouch(MotionEvent event) {
        if (bridge == null || sourceWidth <= 0 || sourceHeight <= 0) return true;
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            readSourceSize();
            if (!mirrorGeometryReady || attachedSourceWidth != sourceWidth || attachedSourceHeight != sourceHeight
                    || attachedSourceRotation != sourceRotation || surface == null
                    || attachedHostWidth != surface.getWidth() || attachedHostHeight != surface.getHeight()) {
                mirrorGeometryReady = false;
                main.removeCallbacks(refreshMirror);
                main.post(refreshMirror);
                updateStatus("显示方向或尺寸正在同步，暂时暂停触控，请稍候。");
                downInsideImage = false;
                return true;
            }
            downX = event.getX(); downY = event.getY(); downAt = System.currentTimeMillis();
            gestureSourceWidth = sourceWidth;
            gestureSourceHeight = sourceHeight;
            gestureSourceRotation = sourceRotation;
            gestureHostWidth = surface.getWidth();
            gestureHostHeight = surface.getHeight();
            maxTouchDistance = 0f;
            multiTouch = false;
            downInsideImage = mapToSource(downX, downY) != null;
            return true;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < event.getPointerCount(); i++) {
                maxTouchDistance = Math.max(maxTouchDistance,
                        (float) Math.hypot(event.getX(i) - downX, event.getY(i) - downY));
            }
            return true;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) { multiTouch = true; return true; }
        if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            multiTouch = false;
            downInsideImage = false;
            maxTouchDistance = 0f;
            return true;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            // Clear gesture state immediately, including all early-return paths below.
            // This prevents a cancelled/multi-touch gesture from leaking into the next
            // input sequence if the platform delivers an unusual event ordering.
            boolean gestureStartedInside = downInsideImage;
            boolean gestureHadMultiplePointers = multiTouch;
            downInsideImage = false;
            multiTouch = false;
            maxTouchDistance = 0f;
            if (!gestureStartedInside) return true;
            // Re-read the live source geometry at UP as well: a display change can
            // happen before DisplayListener delivery, while this gesture is active.
            readSourceSize();
            // A rotation, source resize, host relayout, or invalidated mirror during
            // a finger gesture changes the fit-rect transform. Never inject mixed coordinates.
            if (!mirrorGeometryReady
                    || attachedSourceWidth != sourceWidth || attachedSourceHeight != sourceHeight
                    || attachedSourceRotation != sourceRotation
                    || attachedHostWidth != surface.getWidth() || attachedHostHeight != surface.getHeight()
                    || gestureSourceWidth != sourceWidth || gestureSourceHeight != sourceHeight
                    || gestureSourceRotation != sourceRotation
                    || gestureHostWidth != surface.getWidth() || gestureHostHeight != surface.getHeight()) {
                downInsideImage = false;
                updateStatus("屏幕方向或显示尺寸刚刚变化，本次触控已取消；请重新操作。");
                return true;
            }
            if (gestureHadMultiplePointers) { updateStatus("当前版本暂不转发多指手势；请使用单指操作。"); return true; }
            float[] from = mapToSource(downX, downY);
            float[] to = mapToSource(event.getX(), event.getY());
            if (from == null) return true;
            if (to == null) {
                // A swipe may legitimately leave the letterboxed image area.
                // Clamp only its endpoint to the nearest image edge; do not map
                // the blank sidebars themselves into arbitrary source coordinates.
                float scale = Math.min(surface.getWidth() / (float) sourceWidth,
                        surface.getHeight() / (float) sourceHeight);
                float offsetX = (surface.getWidth() - sourceWidth * scale) / 2f;
                float offsetY = (surface.getHeight() - sourceHeight * scale) / 2f;
                float right = offsetX + sourceWidth * scale;
                float bottom = offsetY + sourceHeight * scale;
                float clampedX = Math.max(offsetX, Math.min(right - 0.5f, event.getX()));
                float clampedY = Math.max(offsetY, Math.min(bottom - 0.5f, event.getY()));
                to = mapToSource(clampedX, clampedY);
            }
            if (to == null) return true;
            long elapsed = System.currentTimeMillis() - downAt;
            double distance = Math.max(maxTouchDistance, Math.hypot(event.getX() - downX, event.getY() - downY));
            final int targetX = Math.round(to[0]);
            final int targetY = Math.round(to[1]);
            final int startX = Math.round(from[0]);
            final int startY = Math.round(from[1]);
            final int duration = (int) Math.max(1L, Math.min(2000L, elapsed));
            if (distance <= touchSlop && elapsed >= 500) {
                enqueueInput("长按转发失败：", service -> service.longPress(targetX, targetY, duration));
            } else if (distance <= touchSlop) {
                enqueueInput("点击转发失败：", service -> service.tap(targetX, targetY));
            } else {
                enqueueInput("滑动转发失败：", service -> service.swipe(startX, startY, targetX, targetY, duration));
            }
            return true;
        }
        return true;
    }

    private void updateStatus(String value) { if (status != null) { status.setVisibility(View.VISIBLE); status.setText(value); } }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        coverLaunchToken = intent.getIntExtra("phonebridge_launch_token", coverLaunchToken);
        int newDisplayId = Display.DEFAULT_DISPLAY;
        if (android.os.Build.VERSION.SDK_INT >= 30 && getDisplay() != null) {
            newDisplayId = getDisplay().getDisplayId();
        }
        boolean displayChanged = newDisplayId != hostDisplayId;
        boolean wasCoverHost = isCoverHost;
        boolean nowCoverHost = newDisplayId != Display.DEFAULT_DISPLAY
                || intent.getBooleanExtra("phonebridge_cover_host", false);
        fixedFoldedLaunch = intent.getBooleanExtra("phonebridge_fixed_folded_no_inner", false);
        if (displayChanged || nowCoverHost != wasCoverHost) {
            hostDisplayId = newDisplayId;
            isCoverHost = nowCoverHost;
            mirrorGeometryReady = false;
            if (isCoverHost && !wasCoverHost) {
                // A singleTask launcher can be reused for a request targeted at the
                // cover display. Rebuild the actual host UI; changing only the display
                // ID would leave the launcher page without a Surface to mirror into.
                buildMirrorUi();
            } else if (!isCoverHost && wasCoverHost) {
                // Invalidate every queued attach from the former cover role before
                // rebuilding the launcher. Keep this instance as the weak callback
                // target so a live Shizuku connection can still serve the launcher.
                int retiredEpoch = hostEpoch;
                hostEpoch = 0;
                if (retiredEpoch != 0 && activeHostEpoch == retiredEpoch) activeHostEpoch = 0;
                surfaceReady = false;
                surfaceGeneration++;
                main.removeCallbacks(refreshMirror);
                buildLauncherUi();
            } else if (isCoverHost) {
                // A singleTask host can be re-targeted to a newly enumerated cover
                // Display. Recreate the SurfaceView on display migration rather than
                // assuming the old Surface survives the move. Also rebuild when the
                // old display was removed but Android reused its numeric ID: in that
                // case the Activity may still report the same display while its former
                // Surface has already been destroyed and will never become ready again.
                if (displayChanged || surface == null || !surfaceReady) {
                    surfaceReady = false;
                    surfaceGeneration++;
                    main.removeCallbacks(refreshMirror);
                    buildMirrorUi();
                } else {
                    updateCoverLayoutWeights();
                    readSourceSize();
                }
            }
        }
        // singleTask may change the Activity's assigned display while it is already
        // resumed; keep DisplayListener registration aligned with its new host role.
        syncDisplayListenerRegistration();
        if (isCoverHost) {
            // Promote this instance to the current host even when Android reuses the
            // launcher Activity across displays. Its queued attaches must get a fresh
            // epoch so the previous launcher/host identity cannot invalidate them.
            if (activeHost.get() != this || hostEpoch == 0 || activeHostEpoch != hostEpoch) {
                hostEpoch = hostEpochCounter.incrementAndGet();
                activeHost = new WeakReference<>(this);
                activeHostEpoch = hostEpoch;
            }
            // Repeated launches can be delivered to this singleTask host instead of
            // creating another Activity. Reattach even when the display ID is unchanged.
            mirrorGeometryReady = false;
            reportActualHostDisplay();
            main.removeCallbacks(refreshMirror);
            main.post(refreshMirror);
        } else {
            // The launcher is also singleTask. A second request may arrive as
            // onNewIntent rather than onCreate, so explicitly restart the requested flow.
            launcherActionStarted = false;
            if (bridge != null) onMirrorServiceConnected();
            else bindUserService();
        }
    }

    private void syncDisplayListenerRegistration() {
        DisplayManager manager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        if (isCoverHost && !displayListenerRegistered) {
            manager.registerDisplayListener(displayListener, main);
            displayListenerRegistered = true;
        } else if (!isCoverHost && displayListenerRegistered) {
            manager.unregisterDisplayListener(displayListener);
            displayListenerRegistered = false;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        hostResumed = true;
        syncDisplayListenerRegistration();
        if (isCoverHost) {
            mirrorGeometryReady = false;
            // Shizuku UserService Binder can die independently of this Activity.
            // Rebind on resume instead of leaving a live-looking but inert cover surface.
            if (bridge == null) bindUserService();
            // The vendor may remove the mirror layer while the cover host is paused or
            // the fold state changes. Re-read the source geometry and reattach on resume.
            main.removeCallbacks(refreshMirror);
            main.postDelayed(refreshMirror, 180L);
        }
    }

    @Override protected void onPause() {
        hostResumed = false;
        main.removeCallbacks(reconnectService);
        syncDisplayListenerRegistration();
        main.removeCallbacks(refreshMirror);
        super.onPause();
    }

    @Override protected void onDestroy() {
        hostResumed = false;
        main.removeCallbacks(reconnectService);
        // The listener intentionally remains registered while paused so a cover
        // display hot-plug is still observed, but it must not retain a destroyed
        // Activity or deliver stale callbacks after final teardown.
        if (displayListenerRegistered) {
            DisplayManager manager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (manager != null) manager.unregisterDisplayListener(displayListener);
            displayListenerRegistered = false;
        }
        Shizuku.removeBinderReceivedListener(binderListener);
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        if (isCoverHost && isFinishing() && bridge != null && activeHost.get() == this) {
            // Capture this host's epoch. The detach is serialized with attaches, but
            // must also re-check ownership when it executes: a replacement host may
            // become active after this task is queued and before it reaches the worker.
            final int retiringEpoch = hostEpoch;
            ICoverMirrorService service = bridge;
            try {
                mirrorQueue.execute(() -> {
                    if (retiringEpoch == 0 || activeHostEpoch != retiringEpoch) return;
                    CoverMirrorActivity currentHost = activeHost.get();
                    if (currentHost != null && currentHost != this) return;
                    try { service.detachCoverSurface(); }
                    catch (Exception error) { Log.w("PhoneBridgeMirror", "Final mirror detach failed", error); }
                    finally {
                        if (activeHostEpoch == retiringEpoch) activeHostEpoch = 0;
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) { }
        }
        // mirrorQueue is process-wide and intentionally remains alive for a replacement host.
        inputQueue.shutdownNow();
        // The static weak-host connection remains registered for the daemon UserService,
        // but cannot retain this Activity. A replacement host can reuse its live Binder.
        if (activeHost.get() == this) {
            activeHost = new WeakReference<>(null);
            // A finishing cover host keeps its epoch until the queued detach runs.
            // A replacement host will advance the epoch first, making that detach stale.
            if (!(isCoverHost && isFinishing()) && hostEpoch != 0 && activeHostEpoch == hostEpoch) {
                activeHostEpoch = 0;
            }
        }
        super.onDestroy();
    }
}
