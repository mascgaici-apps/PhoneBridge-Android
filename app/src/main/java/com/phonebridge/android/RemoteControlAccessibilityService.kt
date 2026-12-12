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
            "REMOTE_TEXT_INPUT" -> insertRemoteText(packet.optString("text"))
            "REMOTE_CLIPBOARD_SET" -> setRemoteClipboard(packet.optString("text"))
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
                    val path = if (stroke.has("points")) {
                        normalizedSampledPath(stroke.optJSONArray("points"), maxX, maxY)
                    } else {
                        normalizedPath(
                            stroke.optDouble("x0", Double.NaN).toFloat(),
                            stroke.optDouble("y0", Double.NaN).toFloat(),
                            stroke.optDouble("x1", Double.NaN).toFloat(),
                            stroke.optDouble("y1", Double.NaN).toFloat(),
                            maxX, maxY
                        )
                    } ?: return
                    builder.addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                }
                dispatchGesture(builder.build(), null, null)
            }
        }
    }

    /**
     * Receives a one-way clipboard payload only after an explicit controller action.
     * The target clipboard is set, never read or transmitted back by this service.
     */
    private fun setRemoteClipboard(text: String) {
        if (text.length > MAX_REMOTE_CLIPBOARD_CHARS ||
            text.toByteArray(Charsets.UTF_8).size > MAX_REMOTE_CLIPBOARD_BYTES) return
        runCatching {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("PhoneBridge", text))
        }
    }

    /**
     * Inserts text only into the currently focused, editable, non-password field.
     * This is an explicit controller-side send action; the service never reads or
     * exports the target device clipboard.
     */
    private fun insertRemoteText(text: String) {
        if (text.isEmpty() || text.length > MAX_REMOTE_TEXT_CHARS ||
            text.toByteArray(Charsets.UTF_8).size > MAX_REMOTE_TEXT_BYTES) return
        val root = rootInActiveWindow ?: return
        val target = runCatching {
            root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: return
        if (!target.isEditable || target.isPassword || !target.isEnabled) return
        val existing = target.text?.toString().orEmpty()
        if (existing.length > MAX_EXISTING_FIELD_CHARS) return
        val selectionStart = target.textSelectionStart
        val selectionEnd = target.textSelectionEnd
        val hasSelection = selectionStart in 0..existing.length && selectionEnd in 0..existing.length
        val start = if (hasSelection) minOf(selectionStart, selectionEnd) else existing.length
        val end = if (hasSelection) maxOf(selectionStart, selectionEnd) else start
        val updated = existing.substring(0, start) + text + existing.substring(end)
        if (updated.length > MAX_EXISTING_FIELD_CHARS) return
        val arguments = android.os.Bundle().apply {
            putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        runCatching {
            if (target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                val selection = android.os.Bundle().apply {
                    putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
                    putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
                }
                target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
            }
        }
    }

    /**
     * Replays a bounded sampled pointer path. Older peers may still send x0/y0/x1/y1,
     * so the receiver keeps the straight-line fallback above.
     */
    private fun normalizedSampledPath(points: org.json.JSONArray?, maxX: Float, maxY: Float): Path? {
        if (points == null || points.length() !in 1..32) return null
        val coordinates = ArrayList<Pair<Float, Float>>(points.length() + 1)
        for (index in 0 until points.length()) {
            val point = points.optJSONObject(index) ?: return null
            val rawX = point.optDouble("x", Double.NaN).toFloat()
            val rawY = point.optDouble("y", Double.NaN).toFloat()
            if (!rawX.isFinite() || !rawY.isFinite()) return null
            coordinates += (rawX.coerceIn(0f, 1f) * maxX) to (rawY.coerceIn(0f, 1f) * maxY)
        }
        val first = coordinates.first()
        val last = coordinates.last()
        if (first == last) {
            val nudgeX = if (last.first < maxX) last.first + 1f else (last.first - 1f).coerceAtLeast(0f)
            if (coordinates.size == 1) coordinates += nudgeX to last.second
            else coordinates[coordinates.lastIndex] = nudgeX to last.second
        }
        return Path().apply {
            moveTo(coordinates[0].first, coordinates[0].second)
            for (index in 1 until coordinates.size) {
                lineTo(coordinates[index].first, coordinates[index].second)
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
        private const val MAX_REMOTE_TEXT_CHARS = 2_048
        private const val MAX_REMOTE_TEXT_BYTES = 8_192
        private const val MAX_EXISTING_FIELD_CHARS = 16_384
        private const val MAX_REMOTE_CLIPBOARD_CHARS = 4_096
        private const val MAX_REMOTE_CLIPBOARD_BYTES = 16_384
        @Volatile private var instance: RemoteControlAccessibilityService? = null
        fun handle(packet: JSONObject) { instance?.handleRemoteCommand(packet) }
    }
}
