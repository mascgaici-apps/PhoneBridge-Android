package com.phonebridge.android;

import android.view.SurfaceControl;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/** Shell-identity helper. All privileged operations are explicitly user-authorized through Shizuku. */
public final class CoverMirrorUserService extends ICoverMirrorService.Stub {
    private static final String TAG = "PhoneBridgeMirror";
    private static final String COMPONENT = "com.phonebridge.android/.CoverMirrorActivity";
    // The mirrored source is the logical default display, not the cover host display.
    private static final String SOURCE_DISPLAY_ID = "0";
    private final Object lock = new Object();
    private Object activeMirror;

    public CoverMirrorUserService() { }

    @Override public String startCoverMirror(int displayId) {
        if (displayId <= 0) return "未找到可用的外屏 Display ID";
        String enabled = run("/system/bin/cmd", "display", "enable-display", Integer.toString(displayId));
        if (!enabled.startsWith("exit=0")) return "外屏启用失败：" + enabled;
        try { Thread.sleep(250L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        String launched = run("/system/bin/am", "start", "--display", Integer.toString(displayId), "-a", "com.phonebridge.android.action.SHOW_COVER_MIRROR", "-n", COMPONENT);
        return "已请求在外屏启动系统画面镜像窗口。\n" + launched;
    }

    @Override public String attachCoverSurface(SurfaceControl host, int hostWidth, int hostHeight, int sourceWidth, int sourceHeight) {
        synchronized (lock) {
            if (host == null || !host.isValid()) return "外屏 Surface 无效";
            if (hostWidth <= 0 || hostHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) return "显示尺寸无效";
            String previousCleanup = detachLocked();
            if (previousCleanup.startsWith("镜像清理失败")) return "旧镜像未能完整清理，已停止本次附着：" + previousCleanup;
            Object mirror = null;
            boolean adopted = false;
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
                    releaseMirror(sc, mirror);
                    mirror = null;
                    return "系统拒绝创建主屏镜像层";
                }
                activeMirror = mirror;
                adopted = true;
                Class<?> txClass = Class.forName("android.view.SurfaceControl$Transaction");
                Object tx = txClass.getDeclaredConstructor().newInstance();
                try {
                    Method reparent = txClass.getMethod("reparent", sc, sc);
                    Method setLayer = txClass.getMethod("setLayer", sc, int.class);
                    Method setScale = txClass.getMethod("setScale", sc, float.class, float.class);
                    Method setPosition = txClass.getMethod("setPosition", sc, float.class, float.class);
                    Method show = txClass.getMethod("show", sc);
                    Method apply = txClass.getMethod("apply");
                    float scale = Math.min(hostWidth / (float) sourceWidth, hostHeight / (float) sourceHeight);
                    float x = (hostWidth - sourceWidth * scale) / 2f;
                    float y = (hostHeight - sourceHeight * scale) / 2f;
                    reparent.invoke(tx, mirror, host);
                    setLayer.invoke(tx, mirror, Integer.MAX_VALUE);
                    setScale.invoke(tx, mirror, scale, scale);
                    setPosition.invoke(tx, mirror, x, y);
                    show.invoke(tx, mirror);
                    apply.invoke(tx);
                } finally {
                    closeTransaction(txClass, tx);
                }
                return "系统画面镜像已附着；原比例显示，留白区域可放快捷操作。";
            } catch (Throwable error) {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                Log.e(TAG, "attach mirror failed", cause);
                if (adopted) detachLocked();
                else if (mirror != null) {
                    try { releaseMirror(Class.forName("android.view.SurfaceControl"), mirror); }
                    catch (Throwable releaseError) { Log.w(TAG, "Unable to release unadopted mirror", releaseError); }
                }
                return "镜像附着失败：" + cause.getClass().getSimpleName() + ": " + cause.getMessage();
            }
        }
    }

    @Override public String detachCoverSurface() { synchronized (lock) { return detachLocked(); } }
    private String detachLocked() {
        Object mirror = activeMirror;
        activeMirror = null;
        if (mirror == null) return "没有活动镜像";
        Throwable cleanupError = null;
        Class<?> sc = null;
        Object tx = null;
        Class<?> txClass = null;
        try {
            sc = Class.forName("android.view.SurfaceControl");
            txClass = Class.forName("android.view.SurfaceControl$Transaction");
            tx = txClass.getDeclaredConstructor().newInstance();
            txClass.getMethod("remove", sc).invoke(tx, mirror);
            txClass.getMethod("apply").invoke(tx);
        } catch (Throwable error) {
            cleanupError = error;
            Log.e(TAG, "detach mirror transaction failed", error);
        } finally {
            if (tx != null) closeTransaction(txClass, tx);
            try {
                if (sc == null) sc = Class.forName("android.view.SurfaceControl");
                releaseMirror(sc, mirror);
            } catch (Throwable releaseError) {
                if (cleanupError != null) cleanupError.addSuppressed(releaseError);
                else cleanupError = releaseError;
                Log.e(TAG, "detach mirror release failed", releaseError);
            }
        }
        return cleanupError == null
                ? "镜像已停止"
                : "镜像清理失败（已尝试释放资源）："
                    + cleanupError.getClass().getSimpleName() + ": " + cleanupError.getMessage();
    }
    private void releaseMirror(Class<?> surfaceControlClass, Object mirror) throws Exception {
        surfaceControlClass.getMethod("release").invoke(mirror);
    }
    private void closeTransaction(Class<?> txClass, Object transaction) {
        try { txClass.getMethod("close").invoke(transaction); }
        catch (Throwable error) { Log.w(TAG, "Unable to close SurfaceControl transaction", error); }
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

    private String run(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line; while ((line = reader.readLine()) != null) out.append(line).append('\n');
            }
            int code = process.waitFor();
            return "exit=" + code + (out.length() == 0 ? "" : "\n" + out.toString().trim());
        } catch (Exception error) { return "ERROR: " + error.getClass().getSimpleName() + ": " + error.getMessage(); }
    }
}
