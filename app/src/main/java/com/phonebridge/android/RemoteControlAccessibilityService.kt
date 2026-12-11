package com.phonebridge.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

/**
 * Receives explicit remote gestures only after the device owner enables this
 * Accessibility service in Android Settings.
 */
class RemoteControlAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun handleRemoteCommand(packet: JSONObject) {
        when (packet.optString("type")) {
            "REMOTE_GLOBAL_ACTION" -> {
                val action = when (packet.optString("action")) {
                    "BACK" -> GLOBAL_ACTION_BACK
                    "HOME" -> GLOBAL_ACTION_HOME
                    "RECENTS" -> GLOBAL_ACTION_RECENTS
                    else -> return
                }
                performGlobalAction(action)
            }
            "REMOTE_GESTURE" -> {
                if (Build.VERSION.SDK_INT < 24) return
                val metrics = resources.displayMetrics
                val maxX = (metrics.widthPixels - 1).coerceAtLeast(1).toFloat()
                val maxY = (metrics.heightPixels - 1).coerceAtLeast(1).toFloat()
                val x0 = packet.optDouble("x0", 0.5).toFloat().coerceIn(0f, 1f) * maxX
                val y0 = packet.optDouble("y0", 0.5).toFloat().coerceIn(0f, 1f) * maxY
                val x1 = packet.optDouble("x1", 0.5).toFloat().coerceIn(0f, 1f) * maxX
                val y1 = packet.optDouble("y1", 0.5).toFloat().coerceIn(0f, 1f) * maxY
                val duration = packet.optLong("durationMs", 120L).coerceIn(50L, 1_200L)
                val path = Path().apply {
                    moveTo(x0, y0)
                    lineTo(if (x0 == x1 && y0 == y1) (x1 + 1f).coerceAtMost(maxX) else x1, y1)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                    .build()
                dispatchGesture(gesture, null, null)
            }
        }
    }

    companion object {
        @Volatile private var instance: RemoteControlAccessibilityService? = null
        fun handle(packet: JSONObject) { instance?.handleRemoteCommand(packet) }
    }
}
