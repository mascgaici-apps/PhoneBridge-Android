package com.phonebridge.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/** Owns one user-approved capture session and streams encoded H.264 to paired peers. */
class ScreenCaptureService : Service() {
    @Volatile private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: H264ScreenEncoder? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val frameSequence = AtomicLong(0)
    // Prevent duplicate VIDEO_STOP broadcasts when MediaProjection.onStop and onDestroy both run.
    @Volatile private var captureSessionActive = false
    private val captureGeneration = AtomicLong(0L)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseCapture(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // A duplicate or malformed START must not tear down an already-running capture.
        // A MediaProjection instance is single-session; additional consent results are not reused.
        if (projection != null) return START_NOT_STICKY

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

        try {
            createNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
            projection = mediaProjection
            captureSessionActive = true
            val generation = captureGeneration.incrementAndGet()
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    releaseCapture(stopProjection = false)
                    stopSelf()
                }
            }
            projectionCallback = callback
            mediaProjection.registerCallback(callback, Handler(mainLooper))
            startCapture(mediaProjection, generation)
            return START_NOT_STICKY
        } catch (failure: Exception) {
            android.util.Log.e("PhoneBridgeCapture", "Unable to start screen capture", failure)
            // A partially-created projection/encoder must not survive a failed startup.
            releaseCapture(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun startCapture(mediaProjection: MediaProjection, generation: Long) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        // Cap stream size to keep key frames within the encrypted transport's message limit.
        val longEdge = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val shortEdge = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val scale = minOf(1f, 1280f / longEdge, 720f / shortEdge)
        val width = ((metrics.widthPixels * scale).toInt().coerceAtLeast(2) / 2) * 2
        val height = ((metrics.heightPixels * scale).toInt().coerceAtLeast(2) / 2) * 2
        val density = metrics.densityDpi

        val h264 = H264ScreenEncoder(
            width = width,
            height = height,
            bitRate = 1_800_000,
            frameRate = 20,
            onEncodedFrame = { bytes, pts, flags ->
                // A drain callback can finish after stop/restart. Only the projection
                // that owns this encoder may publish frames into the current session.
                if (projection === mediaProjection && captureSessionActive &&
                    captureGeneration.get() == generation && PeerSessionRegistry.activeSessionCount() > 0) {
                    // A single JSON packet must remain below SecureSocketChannel's 1 MiB cap.
                    val frameId = frameSequence.incrementAndGet()
                    val parts = (bytes.size + MAX_FRAME_PART_BYTES - 1) / MAX_FRAME_PART_BYTES
                    for (part in 0 until parts) {
                        val start = part * MAX_FRAME_PART_BYTES
                        val end = minOf(bytes.size, start + MAX_FRAME_PART_BYTES)
                        val chunk = bytes.copyOfRange(start, end)
                        PeerSessionRegistry.broadcast(JSONObject()
                            .put("type", "VIDEO_FRAME_PART")
                            .put("frameId", frameId)
                            .put("chunkIndex", part)
                            .put("chunkCount", parts)
                            .put("pts", pts)
                            .put("flags", flags)
                            .put("data", Base64.encodeToString(chunk, Base64.NO_WRAP)))
                    }
                }
            },
            onOutputFormat = { format ->
                // Ignore late INFO_OUTPUT_FORMAT_CHANGED callbacks from a retired encoder.
                publishCodecConfigIfCurrent(mediaProjection, generation, format, width, height)
            },
            onFailure = { message ->
                // Encoder callbacks run on the drain thread. Marshal teardown to the
                // service thread and verify this projection still owns the capture,
                // so a late failure cannot stop a newer user-approved session.
                Handler(mainLooper).post {
                    if (projection === mediaProjection && captureGeneration.get() == generation) {
                        android.util.Log.e("PhoneBridgeCapture", "H.264 encoder failed: $message")
                        releaseCapture(stopProjection = true)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        )
        // Publish ownership before start(): if codec startup fails part-way through,
        // releaseCapture() can still close the encoder and its input surface.
        encoder = h264
        h264.start()
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "PhoneBridge-Screen", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            h264.inputSurface, null, Handler(mainLooper)
        )
    }

    @Synchronized
    private fun publishCodecConfigIfCurrent(
        mediaProjection: MediaProjection,
        generation: Long,
        format: MediaFormat,
        width: Int,
        height: Int
    ) {
        // Serialize the ownership check and publication with releaseCapture(). A late
        // format callback must never repopulate the peer registry after VIDEO_STOP.
        if (projection !== mediaProjection || !captureSessionActive || captureGeneration.get() != generation) return
        fun bytes(key: String): ByteArray? {
            val source: ByteBuffer = format.getByteBuffer(key) ?: return null
            val buffer = source.duplicate()
            val result = ByteArray(buffer.remaining())
            buffer.get(result)
            return result
        }
        val packet = JSONObject()
            .put("type", "VIDEO_CONFIG")
            .put("width", width)
            .put("height", height)
        bytes("csd-0")?.let { packet.put("csd0", Base64.encodeToString(it, Base64.NO_WRAP)) }
        bytes("csd-1")?.let { packet.put("csd1", Base64.encodeToString(it, Base64.NO_WRAP)) }
        PeerSessionRegistry.publishVideoConfig(packet)
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("PhoneBridge 正在共享屏幕")
            .setContentText("H.264 画面正在通过已配对的加密连接发送。")
            .setOngoing(true).build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    @Synchronized
    private fun releaseCapture(stopProjection: Boolean = true) {
        val hadCaptureSession = captureSessionActive || projection != null
                || virtualDisplay != null || encoder != null || projectionCallback != null
        if (!hadCaptureSession) return
        // Flip the guard before stopping MediaProjection: its onStop callback may re-enter cleanup.
        captureSessionActive = false
        captureGeneration.incrementAndGet()
        PeerSessionRegistry.broadcast(JSONObject().put("type", "VIDEO_STOP"))
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.close() }
        encoder = null
        val activeProjection = projection
        projection = null
        projectionCallback?.let { callback -> runCatching { activeProjection?.unregisterCallback(callback) } }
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
        private const val MAX_FRAME_PART_BYTES = 400_000
    }
}
