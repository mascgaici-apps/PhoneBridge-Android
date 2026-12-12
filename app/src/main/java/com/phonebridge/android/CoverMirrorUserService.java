package com.phonebridge.android;

import android.view.SurfaceControl;
import android.util.Log;

import java.lang.reflect.Method;

/** Shell-identity helper. All privileged operations are explicitly user-authorized through Shizuku. */
public final class CoverMirrorUserService extends ICoverMirrorService.Stub {
    private static final String TAG = "PhoneBridgeMirror";
    private static final String COMPONENT = "com.phonebridge.android/.CoverMirrorHostActivity";
    // The mirrored source is the logical default display, not the cover host display.
    private static final String SOURCE_DISPLAY_ID = "0";
    private final Object lock = new Object();
    // Serialize explicit fold-state changes with the background keep-alive reapply loop.
    private final Object deviceStateLock = new Object();
    private Object activeMirror;
    // A removed layer can still require a later release() retry. Keep its handle
    // until both the compositor removal and local SurfaceControl release succeed.
    private boolean activeMirrorRemoved;
    private volatile boolean keepDualMode;
    private volatile String keepDualStateId;
    private volatile int lastCoverDisplayId = -1;
    private final java.util.concurrent.atomic.AtomicInteger coverLaunchTokens = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int activeCoverLaunchToken;
    private volatile int reportedCoverLaunchToken;
    private volatile int reportedCoverDisplayId = -1;
    private Thread keepDualThread;

    public CoverMirrorUserService() { }

    @Override public void destroy() {
        try {
            stopKeepDualMode();
            synchronized (lock) {
                detachLocked();
            }
        } catch (Throwable ignored) {
            // Shizuku is replacing this daemon process; always allow it to exit.
        } finally {
            System.exit(0);
        }
    }

    // Binder can dispatch simultaneous start requests on different pool threads.
    // Serialize the full launch/confirmation handshake so one request cannot replace
    // another request's active token while its Activity report is still pending.
    @Override public synchronized String startCoverMirror(int displayId) {
        if (displayId <= 0) return "未找到可用的外屏 Display ID";
        lastCoverDisplayId = displayId;
        final int launchToken = coverLaunchTokens.incrementAndGet();
        activeCoverLaunchToken = launchToken;
        reportedCoverLaunchToken = 0;
        reportedCoverDisplayId = -1;
        String enabled = run("/system/bin/cmd", "display", "enable-display", Integer.toString(displayId));
        if (!enabled.startsWith("exit=0")) return "外屏启用失败：" + enabled;
        try { Thread.sleep(250L); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "外屏启动等待被中断；未确认镜像窗口状态。";
        }
        String launched = run("/system/bin/am", "start", "--display", Integer.toString(displayId),
                "--ei", "phonebridge_launch_token", Integer.toString(launchToken),
                "--ez", "phonebridge_cover_host", "true",
                "-a", "com.phonebridge.android.action.SHOW_COVER_MIRROR", "-n", COMPONENT);
        if (!launched.startsWith("exit=0")
                || launched.contains("Error:")
                || launched.contains("Exception")
                || launched.contains("SecurityException")) {
            return "外屏镜像窗口启动失败：" + launched;
        }
        // am start only confirms that Android accepted the request. Wait for the
        // Activity itself to report getDisplay().getDisplayId() through this Binder.
        final long deadline = android.os.SystemClock.elapsedRealtime() + 3000L;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (activeCoverLaunchToken != launchToken) {
                return "外屏启动请求已被更新的请求取代；本次未确认。";
            }
            if (reportedCoverLaunchToken == launchToken) {
                if (reportedCoverDisplayId == displayId) {
                    return "已确认镜像窗口实际运行于外屏 Display " + displayId + "。\n" + launched;
                }
                return "镜像窗口已回报实际 Display " + reportedCoverDisplayId
                        + "，与目标 Display " + displayId + " 不一致；未确认外屏启动。\n" + launched;
            }
            try { Thread.sleep(100L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "等待镜像窗口回报实际 Display 时被中断；尚未确认。";
            }
        }
        return "启动命令已被系统接受，但 3 秒内未收到 Activity 的实际 Display 回报；不能确认窗口已在目标外屏显示。\n" + launched;
    }

    @Override public String reportHostDisplay(int launchToken, int actualDisplayId) {
        if (launchToken <= 0 || launchToken != activeCoverLaunchToken) {
            return "已忽略过期的外屏启动回报。";
        }
        if (actualDisplayId <= 0) {
            // An Activity can be created while Android is still assigning its
            // secondary display. Keep waiting for a later, valid Surface callback.
            return "已忽略尚未分配有效外屏 ID 的启动回报。";
        }
        reportedCoverDisplayId = actualDisplayId;
        reportedCoverLaunchToken = launchToken;
        return "已记录启动请求 " + launchToken + " 的实际 Display " + actualDisplayId;
    }

    /**
     * Collects fold-state, physical-display and input-viewport diagnostics.
     * Logical Display IDs are deliberately not described as physical panel IDs.
     */
    @Override public String getDeviceStateStatus() {
        StringBuilder report = new StringBuilder();
        appendSection(report, "ONE UI SUPPORTED DEVICE STATES",
                run("/system/bin/cmd", "device_state", "print-states"));
        appendSection(report, "CURRENT DEVICE STATE",
                run("/system/bin/cmd", "device_state", "print-state"));
        appendSection(report, "LOGICAL DISPLAY DEVICES",
                filterDiagnosticLines(run("/system/bin/dumpsys", "display"),
                        "(?i)(logicaldisplay|displaydeviceinfo|displayinfo|uniqueid|address|port=|mDisplayId|display id)", 4200));
        appendSection(report, "PHYSICAL DISPLAY IDENTIFIERS",
                run("/system/bin/dumpsys", "SurfaceFlinger", "--display-id"));
        appendSection(report, "TOUCH DEVICE DISPLAY ASSOCIATION",
                filterDiagnosticLines(run("/system/bin/dumpsys", "input"),
                        "(?i)(device \\d+:|touch|associateddisplay|displayid|viewport|descriptor|location:|sources:)", 4200));
        return limitDiagnosticText(report.toString(), 11500);
    }

    private void appendSection(StringBuilder target, String title, String value) {
        if (target.length() > 0) target.append("\n\n");
        target.append("=== ").append(title).append(" ===\n").append(value == null ? "(no output)" : value);
    }

    /** Keep only display/input mapping lines so the cover UI is not flooded by full dumpsys output. */
    private String filterDiagnosticLines(String commandOutput, String expression, int maxChars) {
        if (commandOutput == null || commandOutput.isEmpty()) return "(no output)";
        String[] lines = commandOutput.split("\\r?\\n");
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(expression);
        StringBuilder filtered = new StringBuilder();
        for (String line : lines) {
            if (!pattern.matcher(line).find()) continue;
            if (filtered.length() + line.length() + 1 > maxChars) {
                filtered.append("\n[truncated]");
                break;
            }
            filtered.append(line).append('\n');
        }
        return filtered.length() == 0 ? "(no matching display/input mapping lines)" : filtered.toString().trim();
    }

    private String limitDiagnosticText(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) return value;
        return value.substring(0, maxChars) + "\n[report truncated]";
    }

    /**
     * Apply a supported Samsung foldable state. "dual" keeps the main logical display
     * alive while enabling the Flex Window; "cover" requests the closed-cover state.
     */
    @Override public String setDeviceState(String mode) {
        if ("main".equals(mode) || "auto".equals(mode)) return resetDeviceState();
        if (!"dual".equals(mode) && !"inner".equals(mode) && !"cover".equals(mode)) {
            return "ERROR: 不支持的设备状态：" + mode;
        }
        synchronized (deviceStateLock) {
            String states = run("/system/bin/cmd", "device_state", "print-states");
            if (!states.startsWith("exit=0")) return "ERROR: 无法读取系统折叠状态：" + states;
            String targetId = DeviceStateSelectionPolicy.findTargetStateId(states, mode);
            if (targetId == null) {
                String requested = "dual".equals(mode) ? "CONCURRENT_INNER_DEFAULT"
                        : ("inner".equals(mode) ? "OPENED/OPEN/UNFOLDED" : "CLOSED/FOLDED");
                return "ERROR: 当前 One UI 未报告所需的 " + requested
                        + " 状态；未修改系统状态。\n" + states;
            }

            // Do not stop an existing dual-state keep-alive until the requested
            // target has been confirmed as a state this firmware actually exposes.
            String previousDualState = keepDualMode ? keepDualStateId : null;
            stopKeepDualMode();
            String changed = run("/system/bin/cmd", "device_state", "state", targetId);
            if (!changed.startsWith("exit=0")) {
                if (previousDualState != null) startKeepDualMode(previousDualState);
                return "ERROR: 系统拒绝切换设备状态：" + changed;
            }
            try { Thread.sleep(700L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "ERROR: 状态切换等待被中断";
            }
            String current = run("/system/bin/cmd", "device_state", "print-state");
            String currentValue = current.contains("\n")
                    ? current.substring(current.indexOf("\n") + 1).trim() : current.trim();
            if (!current.startsWith("exit=0") || !targetId.equals(currentValue)) {
                if (previousDualState != null && previousDualState.equals(currentValue)) {
                    startKeepDualMode(previousDualState);
                }
                return "ERROR: 已请求状态 " + targetId + "，但系统当前报告：" + current;
            }
            if ("dual".equals(mode)) startKeepDualMode(targetId);
            return "OK: 已切换到 " + targetId + "（" + mode + "）；系统已确认。"
                    + ("dual".equals(mode) ? "；已启用唤醒后自动恢复双屏状态。" : "");
        }
    }
    /** Clears both runtime and base-state overrides; reboot also clears these volatile overrides. */
    @Override public String resetDeviceState() {
        synchronized (deviceStateLock) {
            String previousDualState = keepDualMode ? keepDualStateId : null;
            stopKeepDualMode();
            String state = run("/system/bin/cmd", "device_state", "state", "reset");
            if (!state.startsWith("exit=0")) {
                if (previousDualState != null) startKeepDualMode(previousDualState);
                return "ERROR: 恢复系统自动折叠状态失败：" + state;
            }
            String baseState = run("/system/bin/cmd", "device_state", "base-state", "reset");
            if (!baseState.startsWith("exit=0")) {
                return "ERROR: 运行时状态已重置，但基础状态重置失败：" + baseState;
            }
            try { Thread.sleep(700L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return "ERROR: 恢复等待被中断"; }
            String restored = run("/system/bin/cmd", "device_state", "print-state");
            if (!restored.startsWith("exit=0")) {
                return "ERROR: 状态覆盖已清除，但无法读取系统当前状态进行确认：" + restored;
            }
            return "OK: 已清除 PhoneBridge 设备状态覆盖；系统当前状态：\n" + restored;
        }
    }

    @Override public String attachCoverSurface(SurfaceControl host, int hostWidth, int hostHeight, int sourceWidth, int sourceHeight) {
        synchronized (lock) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
                return "系统画面镜像需要 Android 10（API 29）或更高版本；未尝试附着。";
            }
            if (host == null || !isSurfaceControlValid(host)) return "外屏 Surface 无效";
            if (hostWidth <= 0 || hostHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) return "显示尺寸无效";
            String previousCleanup = detachLocked();
            if (activeMirror != null) return "旧镜像尚未完成清理，已停止本次附着：" + previousCleanup;
            Object mirror = null;
            boolean adopted = false;
            int presentationResult = -2;
            try {
                Class<?> sc = Class.forName("android.view.SurfaceControl");
                java.lang.reflect.Constructor<?> ctor = sc.getDeclaredConstructor();
                ctor.setAccessible(true);
                mirror = ctor.newInstance();
                Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
                Method getWms = wmg.getDeclaredMethod("getWindowManagerService");
                getWms.setAccessible(true);
                Object wms = getWms.invoke(null);
                Class<?> iwms = Class.forName("android.view.IWindowManager");
                Method mirrorDisplay = iwms.getMethod("mirrorDisplay", int.class, sc);
                boolean created = (Boolean) mirrorDisplay.invoke(wms, 0, mirror);
                if (!created) {
                    // Even when the compositor declines creation, release() can fail.
                    // Retain ownership in that case so a later detach/attach can retry
                    // instead of silently abandoning a live SurfaceControl handle.
                    activeMirror = mirror;
                    activeMirrorRemoved = true; // No compositor layer was created.
                    adopted = true;
                    String cleanup = detachLocked();
                    return "系统拒绝创建主屏镜像层；资源清理结果：" + cleanup;
                }
                activeMirror = mirror;
                activeMirrorRemoved = false;
                adopted = true;
                Class<?> txClass = Class.forName("android.view.SurfaceControl$Transaction");
                Object tx = txClass.getDeclaredConstructor().newInstance();
                boolean transactionClosed;
                try {
                    Method reparent = txClass.getMethod("reparent", sc, sc);
                    Method setLayer = txClass.getMethod("setLayer", sc, int.class);
                    Method setScale = txClass.getMethod("setScale", sc, float.class, float.class);
                    Method setPosition = txClass.getMethod("setPosition", sc, float.class, float.class);
                    Method show = txClass.getMethod("show", sc);
                    float scale = Math.min(hostWidth / (float) sourceWidth, hostHeight / (float) sourceHeight);
                    float x = (hostWidth - sourceWidth * scale) / 2f;
                    float y = (hostHeight - sourceHeight * scale) / 2f;
                    reparent.invoke(tx, mirror, host);
                    setLayer.invoke(tx, mirror, Integer.MAX_VALUE);
                    setScale.invoke(tx, mirror, scale, scale);
                    setPosition.invoke(tx, mirror, x, y);
                    show.invoke(tx, mirror);
                    // Wait for the platform's trusted-presentation signal where available;
                    // apply() alone only submits state and is not proof of visible output.
                    presentationResult = applyAndAwaitPresentation(txClass, tx, sc, mirror);
                } finally {
                    transactionClosed = closeTransaction(txClass, tx);
                }
                if (!transactionClosed) {
                    String cleanup = detachLocked();
                    return "镜像事务已提交，但事务资源未能可靠关闭；未确认附着，清理结果：" + cleanup;
                }
                // A successful apply without a trusted-presentation callback is not
                // sufficient to enable touch forwarding. Fail closed on older or
                // vendor-modified builds that do not expose the presentation signal.
                if (presentationResult <= 0) {
                    String cleanup = detachLocked();
                    return presentationResult < 0
                            ? "镜像事务已提交，但 2.5 秒内未收到可信呈现确认；未确认附着，清理结果：" + cleanup
                            : "镜像事务已提交，但当前系统未提供可信呈现回调；未确认附着，清理结果：" + cleanup;
                }
                // Transaction.apply() returning is not enough to publish a usable
                // attachment: SurfaceView can be torn down while the transaction is
                // being submitted. Recheck both native handles before reporting success.
                boolean mirrorStillValid = isSurfaceControlValid(mirror);
                boolean hostStillValid = isSurfaceControlValid(host);
                if (!mirrorStillValid || !hostStillValid) {
                    String cleanup = detachLocked();
                    return "镜像事务已提交，但镜像层或外屏 Surface 随后失效；未确认附着，清理结果：" + cleanup;
                }
                return "系统画面镜像已附着；系统可信呈现回调已确认镜像层达到可见阈值，原比例显示，留白区域可放快捷操作。";
            } catch (Throwable error) {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                Log.e(TAG, "attach mirror failed", cause);
                String cleanupStatus = null;
                if (adopted) {
                    cleanupStatus = detachLocked();
                } else if (mirror != null) {
                    try {
                        releaseMirror(Class.forName("android.view.SurfaceControl"), mirror);
                    } catch (Throwable releaseError) {
                        // mirrorDisplay() may have thrown after the framework began
                        // creating the compositor layer. If local release also fails,
                        // retain the handle and conservatively attempt compositor removal
                        // on the next detach/attach instead of abandoning the resource.
                        activeMirror = mirror;
                        activeMirrorRemoved = false;
                        adopted = true;
                        cleanupStatus = "本地镜像资源释放失败，已保留句柄供下次清理重试："
                                + releaseError.getClass().getSimpleName() + ": " + releaseError.getMessage();
                        Log.w(TAG, "Unable to release unadopted mirror; retaining handle for cleanup retry", releaseError);
                    }
                }
                String failure = "镜像附着失败：" + cause.getClass().getSimpleName() + ": " + cause.getMessage();
                return cleanupStatus == null ? failure : failure + "；资源清理状态：" + cleanupStatus;
            }
        }
    }

    @Override public String detachCoverSurface() { synchronized (lock) { return detachLocked(); } }
    private String detachLocked() {
        Object mirror = activeMirror;
        if (mirror == null) {
            activeMirrorRemoved = false;
            return "没有活动镜像";
        }
        Class<?> sc;
        if (!activeMirrorRemoved) {
            Throwable cleanupError = null;
            Object tx = null;
            Class<?> txClass = null;
            try {
                sc = Class.forName("android.view.SurfaceControl");
                txClass = Class.forName("android.view.SurfaceControl$Transaction");
                tx = txClass.getDeclaredConstructor().newInstance();
                clearTrustedPresentationCallback(txClass, tx, sc, mirror);
                txClass.getMethod("remove", sc).invoke(tx, mirror);
                txClass.getMethod("apply").invoke(tx);
                // Remember the compositor removal separately from Java resource release.
                // If release() fails, a later retry must not submit remove() a second time.
                activeMirrorRemoved = true;
            } catch (Throwable error) {
                cleanupError = error;
                Log.e(TAG, "detach mirror transaction failed; retaining mirror for retry", error);
            } finally {
                if (tx != null) closeTransaction(txClass, tx);
            }
            if (!activeMirrorRemoved) {
                activeMirror = mirror;
                return "镜像清理失败（保留镜像句柄以便重试）："
                        + cleanupError.getClass().getSimpleName() + ": " + cleanupError.getMessage();
            }
        }
        try {
            sc = Class.forName("android.view.SurfaceControl");
            releaseMirror(sc, mirror);
        } catch (Throwable releaseError) {
            // The layer is already removed from the compositor, but keep ownership so
            // the next detach/attach can retry release() without losing the handle.
            activeMirror = mirror;
            activeMirrorRemoved = true;
            Log.e(TAG, "detach mirror release failed; retaining handle for retry", releaseError);
            return "镜像已从外屏移除，但本地资源释放失败（保留句柄以便重试）："
                    + releaseError.getClass().getSimpleName() + ": " + releaseError.getMessage();
        }
        activeMirror = null;
        activeMirrorRemoved = false;
        return "镜像已停止";
    }
    /** SurfaceControl.isValid() is a public API from API 29; keep the minSdk 26
     * build lint-clean while using reflection consistently with the hidden mirror API. */
    private boolean isSurfaceControlValid(Object surfaceControl) {
        if (surfaceControl == null) return false;
        try {
            Class<?> surfaceControlClass = Class.forName("android.view.SurfaceControl");
            return (Boolean) surfaceControlClass.getMethod("isValid").invoke(surfaceControl);
        } catch (Throwable error) {
            // If validity cannot be established, fail closed and let the caller
            // report/clean up rather than treating an unknown handle as usable.
            Log.w(TAG, "Unable to verify SurfaceControl validity", error);
            return false;
        }
    }

    private void releaseMirror(Class<?> surfaceControlClass, Object mirror) throws Exception {
        surfaceControlClass.getMethod("release").invoke(mirror);
    }
    /**
     * Returns 1 when the mirror layer reaches the platform's trusted-presentation
     * threshold, 0 when the platform lacks the callback, and -1 on timeout.
     * API 35's transaction-completed callback is deliberately avoided because it
     * is feature-flagged on AOSP builds; the API 34 trusted-presentation callback
     * directly reports that this SurfaceControl is visibly presented.
     */
    private int applyAndAwaitPresentation(Class<?> transactionClass, Object transaction,
            Class<?> surfaceControlClass, Object mirror) throws Exception {
        Method apply = transactionClass.getMethod("apply");
        if (android.os.Build.VERSION.SDK_INT < 34) {
            apply.invoke(transaction);
            return 0;
        }
        java.util.concurrent.CountDownLatch firstPresented = new java.util.concurrent.CountDownLatch(1);
        // Serialize callback transitions with the final stability decision so a
        // false transition cannot slip between the timestamp read and acceptance.
        Object presentationLock = new Object();
        long[] trustedSince = {-1L};
        try {
            Class<?> thresholdsClass = Class.forName(
                    "android.view.SurfaceControl$TrustedPresentationThresholds");
            Object thresholds = thresholdsClass.getConstructor(float.class, float.class, int.class)
                    .newInstance(0.90f, 0.50f, 1);
            Method callback = transactionClass.getMethod("setTrustedPresentationCallback",
                    surfaceControlClass, thresholdsClass, java.util.concurrent.Executor.class,
                    java.util.function.Consumer.class);
            // The callback reports both entering and leaving the trusted state.
            // A one-shot latch alone would incorrectly accept a brief true followed
            // immediately by false while the mirror is still becoming visible.
            java.util.function.Consumer<Boolean> listener = isPresented -> {
                synchronized (presentationLock) {
                    if (Boolean.TRUE.equals(isPresented)) {
                        trustedSince[0] = android.os.SystemClock.elapsedRealtime();
                    } else {
                        // Reset immediately on the callback thread; do not rely on
                        // the waiting thread polling quickly enough to observe it.
                        trustedSince[0] = -1L;
                    }
                }
                if (Boolean.TRUE.equals(isPresented)) firstPresented.countDown();
            };
            callback.invoke(transaction, mirror, thresholds,
                    (java.util.concurrent.Executor) Runnable::run, listener);
        } catch (NoSuchMethodException | ClassNotFoundException unavailable) {
            Log.w(TAG, "Trusted presentation callback is unavailable on this platform", unavailable);
            apply.invoke(transaction);
            return 0;
        }
        // Use one deadline for both the first presentation signal and the
        // uninterrupted-stability window. Starting a fresh 2.5 s wait after the
        // first callback could otherwise double the documented timeout.
        final long deadline = android.os.SystemClock.elapsedRealtime() + 2500L;
        apply.invoke(transaction);
        long firstSignalWaitMs = Math.max(0L,
                deadline - android.os.SystemClock.elapsedRealtime());
        if (!firstPresented.await(firstSignalWaitMs,
                java.util.concurrent.TimeUnit.MILLISECONDS)) return -1;

        // Require 500 ms of uninterrupted trusted presentation before reporting
        // attachment. A false transition resets the stability window; this avoids
        // enabling touch on a layer that only flashed above the threshold briefly.
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            long now = android.os.SystemClock.elapsedRealtime();
            synchronized (presentationLock) {
                long stableSince = trustedSince[0];
                if (stableSince >= 0L && now - stableSince >= 500L) return 1;
            }
            Thread.sleep(25L);
        }
        return -1;
    }

    /**
     * The presentation listener belongs to the mirrored layer, not to the
     * Activity. Clear it before removing that layer when the platform supports
     * the API (Android 14+); failure to clear must never block compositor cleanup.
     */
    private void clearTrustedPresentationCallback(Class<?> txClass, Object transaction,
            Class<?> surfaceControlClass, Object mirror) {
        try {
            txClass.getMethod("clearTrustedPresentationCallback", surfaceControlClass)
                    .invoke(transaction, mirror);
        } catch (NoSuchMethodException unavailable) {
            // Older Android releases do not expose trusted-presentation callbacks.
        } catch (Throwable error) {
            Log.w(TAG, "Unable to clear trusted-presentation callback; continuing mirror cleanup", error);
        }
    }

    private boolean closeTransaction(Class<?> txClass, Object transaction) {
        try {
            txClass.getMethod("close").invoke(transaction);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "Unable to close SurfaceControl transaction", error);
            return false;
        }
    }

    @Override public String tap(int x, int y) { return run("/system/bin/input", "touchscreen", "-d", SOURCE_DISPLAY_ID, "tap", Integer.toString(x), Integer.toString(y)); }
    @Override public String longPress(int x, int y, int durationMs) {
        int duration = Math.max(500, Math.min(2000, durationMs));
        return run("/system/bin/input", "touchscreen", "-d", SOURCE_DISPLAY_ID, "swipe", Integer.toString(x), Integer.toString(y), Integer.toString(x), Integer.toString(y), Integer.toString(duration));
    }
    @Override public String swipe(int x1, int y1, int x2, int y2, int durationMs) {
        return run("/system/bin/input", "touchscreen", "-d", SOURCE_DISPLAY_ID, "swipe", Integer.toString(x1), Integer.toString(y1), Integer.toString(x2), Integer.toString(y2), Integer.toString(Math.max(80, Math.min(1500, durationMs))));
    }
    @Override public String keyEvent(int keyCode) { return run("/system/bin/input", "keyboard", "-d", SOURCE_DISPLAY_ID, "keyevent", Integer.toString(keyCode)); }

    /**
     * Samsung may drop the concurrent state on screen-off. Re-apply it after wake/unlock,
     * matching the documented flip-ctl behavior, and reopen the cover mirror host if needed.
     */
    private void startKeepDualMode(String stateId) {
        synchronized (lock) {
            keepDualMode = true;
            if (keepDualThread != null && keepDualThread.isAlive()
                    && stateId.equals(keepDualStateId)) return;
            if (keepDualThread != null && keepDualThread.isAlive()) keepDualThread.interrupt();
            keepDualStateId = stateId;
            keepDualThread = new Thread(() -> {
                while (keepDualMode && stateId.equals(keepDualStateId)
                        && !Thread.currentThread().isInterrupted()) {
                    try {
                        String policy = run("/system/bin/dumpsys", "window", "policy");
                        boolean awake = policy.contains("interactiveState=INTERACTIVE_STATE_AWAKE");
                        boolean locked = java.util.regex.Pattern.compile(
                                "(?m)^\\s*showing=true\\s*$").matcher(policy).find();
                        String activities = run("/system/bin/dumpsys", "activity", "activities");
                        boolean camera = activities.contains("com.sec.android.app.camera")
                                || activities.contains("com.samsung.android.camera");
                        if (awake && !locked && !camera) {
                            String currentId = null;
                            String reapplied = null;
                            synchronized (deviceStateLock) {
                                if (keepDualMode && stateId.equals(keepDualStateId)) {
                                    String current = run("/system/bin/cmd", "device_state", "print-state");
                                    currentId = current.contains("\n")
                                            ? current.substring(current.indexOf("\n") + 1).trim() : current.trim();
                                    if (!stateId.equals(currentId)
                                            && keepDualMode && stateId.equals(keepDualStateId)) {
                                        reapplied = run("/system/bin/cmd", "device_state", "state", stateId);
                                    }
                                }
                            }

                            // The fold state can survive while One UI removes the cover host.
                            // Reopen the host in either case: after a successful state reapply,
                            // or when the state was already correct but the Activity is absent.
                            boolean stateReady = stateId.equals(currentId);
                            if (reapplied != null && reapplied.startsWith("exit=0")) {
                                Thread.sleep(1000L);
                                String confirmed = run("/system/bin/cmd", "device_state", "print-state");
                                String confirmedId = confirmed.contains("\n")
                                        ? confirmed.substring(confirmed.indexOf("\n") + 1).trim() : confirmed.trim();
                                stateReady = stateId.equals(confirmedId);
                            }
                            boolean mirrorHostPresent = activities.contains(COMPONENT)
                                    || activities.contains("com.phonebridge.android.CoverMirrorActivity");
                            if (stateReady && lastCoverDisplayId > 0 && !mirrorHostPresent
                                    && keepDualMode && stateId.equals(keepDualStateId)) {
                                String reopened = run("/system/bin/am", "start", "--display",
                                        Integer.toString(lastCoverDisplayId), "-a",
                                        "com.phonebridge.android.action.SHOW_COVER_MIRROR",
                                        "-n", COMPONENT);
                                if (!reopened.startsWith("exit=0")) {
                                    Log.w(TAG, "Unable to reopen cover mirror host: " + reopened);
                                }
                            }
                        }
                        Thread.sleep(2000L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Throwable failure) {
                        Log.w(TAG, "Dual display keep-alive check failed", failure);
                        try { Thread.sleep(5000L); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }, "PhoneBridge-DualStateKeepAlive");
            keepDualThread.setDaemon(true);
            keepDualThread.start();
        }
    }

    private void stopKeepDualMode() {
        synchronized (lock) {
            keepDualMode = false;
            keepDualStateId = null;
            Thread thread = keepDualThread;
            keepDualThread = null;
            if (thread != null) thread.interrupt();
        }
    }

    private String run(String... command) {
        Process process = null;
        Thread outputReader = null;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            final Process activeProcess = process;
            outputReader = new Thread(() -> {
                try (java.io.InputStream input = activeProcess.getInputStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        synchronized (captured) {
                            int remaining = 65536 - captured.size();
                            if (remaining > 0) captured.write(buffer, 0, Math.min(count, remaining));
                        }
                        // Continue draining after the capture limit so the child cannot block on a full pipe.
                    }
                } catch (Exception ignored) { }
            }, "PhoneBridge-shell-output");
            outputReader.setDaemon(true);
            outputReader.start();

            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS);
                return "ERROR: 命令执行超时（5秒），已终止：" + String.join(" ", command) + outputSuffix(captured);
            }
            outputReader.join(250L);
            return "exit=" + process.exitValue() + outputSuffix(captured);
        } catch (InterruptedException interrupted) {
            if (process != null) process.destroyForcibly();
            Thread.currentThread().interrupt();
            return "ERROR: 命令执行被中断：" + String.join(" ", command);
        } catch (Exception error) {
            if (process != null) process.destroyForcibly();
            return "ERROR: " + error.getClass().getSimpleName() + ": " + error.getMessage();
        } finally {
            if (process != null) {
                try { process.getInputStream().close(); } catch (Exception ignored) { }
            }
            if (outputReader != null && outputReader.isAlive()) outputReader.interrupt();
        }
    }

    private String outputSuffix(java.io.ByteArrayOutputStream captured) {
        synchronized (captured) {
            if (captured.size() == 0) return "";
            return "\n" + new String(captured.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
        }
    }
}
