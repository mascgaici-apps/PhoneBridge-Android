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
                val path = normalizedPath(
                    packet.optDouble("x0", 0.5).toFloat(), packet.optDouble("y0", 0.5).toFloat(),
                    packet.optDouble("x1", 0.5).toFloat(), packet.optDouble("y1", 0.5).toFloat(),
                    maxX, maxY
                ) ?: return
                val duration = packet.optLong("durationMs", 120L).coerceIn(50L, 1_200L)
                dispatchGesture(GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                    .build(), null, null)
            }
            "REMOTE_MULTITOUCH" -> {
                if (Build.VERSION.SDK_INT < 24) return
                val strokes = packet.optJSONArray("strokes") ?: return
                if (strokes.length() !in 2..5) return
                val metrics = resources.displayMetrics
                val maxX = (metrics.widthPixels - 1).coerceAtLeast(1).toFloat()
                val maxY = (metrics.heightPixels - 1).coerceAtLeast(1).toFloat()
                val duration = packet.optLong("durationMs", 160L).coerceIn(50L, 1_200L)
                val builder = GestureDescription.Builder()
                for (index in 0 until strokes.length()) {
                    val stroke = strokes.optJSONObject(index) ?: return
                    val path = normalizedPath(
                        stroke.optDouble("x0", Double.NaN).toFloat(),
                        stroke.optDouble("y0", Double.NaN).toFloat(),
                        stroke.optDouble("x1", Double.NaN).toFloat(),
                        stroke.optDouble("y1", Double.NaN).toFloat(),
                        maxX, maxY
                    ) ?: return
                    builder.addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                }
                dispatchGesture(builder.build(), null, null)
            }
        }
    }

    private fun normalizedPath(
        rawX0: Float, rawY0: Float, rawX1: Float, rawY1: Float,
        maxX: Float, maxY: Float
    ): Path? {
        if (!rawX0.isFinite() || !rawY0.isFinite() || !rawX1.isFinite() || !rawY1.isFinite()) return null
        val x0 = rawX0.coerceIn(0f, 1f) * maxX
        val y0 = rawY0.coerceIn(0f, 1f) * maxY
        val x1 = rawX1.coerceIn(0f, 1f) * maxX
        val y1 = rawY1.coerceIn(0f, 1f) * maxY
        val endX = if (x0 == x1 && y0 == y1) {
            if (x1 < maxX) x1 + 1f else (x1 - 1f).coerceAtLeast(0f)
        } else x1
        val endY = y1
        return Path().apply {
            moveTo(x0, y0)
            lineTo(endX, endY)
        }
    }

    companion object {
        @Volatile private var instance: RemoteControlAccessibilityService? = null
        fun handle(packet: JSONObject) { instance?.handleRemoteCommand(packet) }
    }
}
