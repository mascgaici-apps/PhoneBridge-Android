package com.phonebridge.android;

import android.view.SurfaceControl;

interface ICoverMirrorService {
    String startCoverMirror(int displayId);
    String reportHostDisplay(int launchToken, int actualDisplayId);
    String getDeviceStateStatus();
    String setDeviceState(String mode);
    String resetDeviceState();
    String attachCoverSurface(in SurfaceControl hostSurface, int hostWidth, int hostHeight, int sourceWidth, int sourceHeight);
    String detachCoverSurface();
    String tap(int x, int y);
    String longPress(int x, int y, int durationMs);
    String swipe(int x1, int y1, int x2, int y2, int durationMs);
    String keyEvent(int keyCode);
    void destroy() = 16777114;
}
