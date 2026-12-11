package com.phonebridge.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * Owns one user-approved MediaProjection session.
 *
 * The current stage validates and maintains capture safely. Encoded network
 * transport is intentionally a separate layer and is not claimed here.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: H264ScreenEncoder? = null
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile private var encodedFrameCount = 0L
    @Volatile private var encodedByteCount = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != android.app.Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
            projection = mediaProjection
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    releaseCapture(stopProjection = false)
                    stopSelf()
                }
            }
            projectionCallback = callback
            mediaProjection.registerCallback(callback, Handler(mainLooper))
            startCapture(mediaProjection)
            return START_NOT_STICKY
        } catch (_: SecurityException) {
            stopSelf()
            return START_NOT_STICKY
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun startCapture(mediaProjection: MediaProjection) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        // AVC encoders commonly require even dimensions.
        val width = (metrics.widthPixels.coerceAtLeast(2) / 2) * 2
        val height = (metrics.heightPixels.coerceAtLeast(2) / 2) * 2
        val density = metrics.densityDpi

        val h264 = H264ScreenEncoder(
            width = width,
            height = height,
            onEncodedFrame = { bytes, _, _ ->
                // Encoding is active and frames are drained. Secure network
                // packetization is the next integration stage.
                encodedFrameCount++
                encodedByteCount += bytes.size
            },
            onFailure = { message ->
                android.util.Log.e("PhoneBridgeCapture", "H.264 encoder failed: $message")
            }
        )
        h264.start()
        encoder = h264
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "PhoneBridge-Screen",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            h264.inputSurface,
            null,
            Handler(mainLooper)
        )
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("PhoneBridge 正在采集屏幕")
            .setContentText("屏幕采集已启动；停止共享可结束本次授权会话。")
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "屏幕共享",
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun releaseCapture(stopProjection: Boolean = true) {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.close() }
        encoder = null
        val activeProjection = projection
        projection = null
        projectionCallback?.let { callback ->
            runCatching { activeProjection?.unregisterCallback(callback) }
        }
        projectionCallback = null
        if (stopProjection) runCatching { activeProjection?.stop() }
    }

    override fun onDestroy() {
        releaseCapture(stopProjection = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.phonebridge.android.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"
        private const val CHANNEL_ID = "phonebridge_screen_capture"
        private const val NOTIFICATION_ID = 4103
    }
}
