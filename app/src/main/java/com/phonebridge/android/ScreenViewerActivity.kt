package com.phonebridge.android

import android.app.Activity
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.MotionEvent
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.Button
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.EditText
import android.text.InputType
import android.content.ClipboardManager
import android.graphics.Color
import android.util.Base64
import org.json.JSONObject
import org.json.JSONArray
import java.io.ByteArrayOutputStream

/** Full-screen receiver view for an authenticated remote H.264 stream. */
class ScreenViewerActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var status: TextView
    private lateinit var surfaceView: SurfaceView
    private lateinit var videoContainer: FrameLayout
    private var videoWidth = 0
    private var videoHeight = 0
    private var decoder: H264ScreenDecoder? = null
    private var incomingVideoHandlerToken: Long? = null
    // Prevent a callback captured just before unregister from queuing work after teardown.
    private val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val surfaceGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    // Bound queued video work so a slow decoder cannot grow memory without limit.
    private val worker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(128),
        { runnable -> Thread(runnable, "PhoneBridge-video-decoder").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private var configured = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownAt = 0L
    private var touchGestureInvalid = false
    private data class PointerTrack(
        val x0: Float,
        val y0: Float,
        var x1: Float,
        var y1: Float,
        val samples: MutableList<Pair<Float, Float>> = mutableListOf(x0 to y0)
    )
    private val pointerTracks = LinkedHashMap<Int, PointerTrack>()
    private var pendingFrameId = -1L
    private var lastCompletedFrameId = -1L
    private var pendingChunkCount = 0
    private var receivedChunks = 0
    private var pendingPts = 0L
    private var pendingFlags = 0
    private var pendingFrame = ByteArrayOutputStream()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        status = TextView(this).apply { text = "等待已配对设备发送画面…"; setTextColor(Color.WHITE); textSize = 16f; setPadding(20, 18, 20, 18) }
        surfaceView = SurfaceView(this).apply { holder.addCallback(this@ScreenViewerActivity) }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("BACK", "HOME", "RECENTS").forEach { action ->
            controls.addView(Button(this).apply {
                text = action
                isAllCaps = false
                setOnClickListener {
                    PeerSessionRegistry.broadcast(JSONObject().put("type", "REMOTE_GLOBAL_ACTION").put("action", action))
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(controls, LinearLayout.LayoutParams(-1, -2))
        val remoteText = EditText(this).apply {
            hint = "输入文字，插入到被控手机当前光标位置"
            setTextColor(Color.WHITE)
            setHintTextColor(0xFFB0B0B0.toInt())
            setSingleLine(false)
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(16, 8, 16, 8)
        }
        root.addView(remoteText, LinearLayout.LayoutParams(-1, -2))
        root.addView(Button(this).apply {
            text = "发送本机剪贴板到被控手机"
            isAllCaps = false
            setOnClickListener {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip
                val value = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
                if (value != null && value.length <= 4_096 &&
                    value.toByteArray(Charsets.UTF_8).size <= 16_384) {
                    PeerSessionRegistry.broadcast(JSONObject()
                        .put("type", "REMOTE_CLIPBOARD_SET")
                        .put("text", value))
                    status.text = "已发送剪贴板文本；被控手机剪贴板已请求更新，可在目标端手动粘贴。"
                } else {
                    status.text = "剪贴板为空、非纯文本，或超过 4096 个字符。"
                }
            }
        }, LinearLayout.LayoutParams(-1, -2))
        root.addView(Button(this).apply {
            text = "发送文字到被控手机"
            isAllCaps = false
            setOnClickListener {
                val value = remoteText.text?.toString().orEmpty()
                if (value.isNotBlank() && value.length <= 2_048 &&
                    value.toByteArray(Charsets.UTF_8).size <= 8_192) {
                    PeerSessionRegistry.broadcast(JSONObject()
                        .put("type", "REMOTE_TEXT_INPUT")
                        .put("text", value))
                    status.text = "已发送文字输入命令；目标端仅在当前焦点为可编辑、非密码输入框时插入，并尽量保留光标/选区。"
                    remoteText.text?.clear()
                } else {
                    status.text = "请输入文字（最多 2048 个字符），不能发送空内容。"
                }
            }
        }, LinearLayout.LayoutParams(-1, -2))
        surfaceView.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchGestureInvalid = false
                    pointerTracks.clear()
                    touchDownX = (event.x / view.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    touchDownY = (event.y / view.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    touchDownAt = android.os.SystemClock.elapsedRealtime()
                    updatePointerTracks(event, view)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> {
                    if (event.pointerCount > 1) touchGestureInvalid = true
                    updatePointerTracks(event, view)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    updatePointerTracks(event, view)
                    val duration = (android.os.SystemClock.elapsedRealtime() - touchDownAt).coerceIn(60L, 900L)
                    if (pointerTracks.size > 1) {
                        val strokes = JSONArray()
                        pointerTracks.values.forEach { track ->
                            val points = JSONArray()
                            track.samples.forEach { (x, y) ->
                                points.put(JSONObject().put("x", x).put("y", y))
                            }
                            // Include the final coordinate even when motion was below
                            // the sampling threshold.
                            if (track.samples.lastOrNull() != (track.x1 to track.y1)) {
                                points.put(JSONObject().put("x", track.x1).put("y", track.y1))
                            }
                            strokes.put(JSONObject().put("points", points))
                        }
                        PeerSessionRegistry.broadcast(JSONObject()
                            .put("type", "REMOTE_MULTITOUCH")
                            .put("strokes", strokes)
                            .put("durationMs", duration))
                    } else if (!touchGestureInvalid) {
                        val x1 = (event.x / view.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val y1 = (event.y / view.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        PeerSessionRegistry.broadcast(JSONObject()
                            .put("type", "REMOTE_GESTURE")
                            .put("x0", touchDownX).put("y0", touchDownY)
                            .put("x1", x1).put("y1", y1)
                            .put("durationMs", duration))
                    }
                    pointerTracks.clear()
                    touchGestureInvalid = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    pointerTracks.clear()
                    touchGestureInvalid = true
                    true
                }
                else -> true
            }
        }
        videoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(videoContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun updatePointerTracks(event: MotionEvent, view: android.view.View) {
        val width = view.width.coerceAtLeast(1).toFloat()
        val height = view.height.coerceAtLeast(1).toFloat()
        for (index in 0 until event.pointerCount) {
            val pointerId = event.getPointerId(index)
            val existing = pointerTracks[pointerId]
            // Keep historical samples as well as the current point so curved gestures
            // survive the trip over the encrypted peer connection.
            for (historyIndex in 0 until event.historySize) {
                val hx = (event.getHistoricalX(index, historyIndex) / width).coerceIn(0f, 1f)
                val hy = (event.getHistoricalY(index, historyIndex) / height).coerceIn(0f, 1f)
                if (existing != null) appendPointerSample(existing, hx, hy)
            }
            val x = (event.getX(index) / width).coerceIn(0f, 1f)
            val y = (event.getY(index) / height).coerceIn(0f, 1f)
            if (existing == null) {
                if (pointerTracks.size < 5) pointerTracks[pointerId] = PointerTrack(x, y, x, y)
            } else {
                existing.x1 = x
                existing.y1 = y
                appendPointerSample(existing, x, y)
            }
        }
    }

    private fun appendPointerSample(track: PointerTrack, x: Float, y: Float) {
        val previous = track.samples.lastOrNull()
        if (previous != null && kotlin.math.abs(previous.first - x) < 0.0015f &&
            kotlin.math.abs(previous.second - y) < 0.0015f) return
        // Preserve the first point and recent motion while strictly bounding each stroke.
        if (track.samples.size >= MAX_POINTER_SAMPLES) {
            for (index in 1 until track.samples.lastIndex step 2) {
                track.samples.removeAt(index)
            }
        }
        if (track.samples.size < MAX_POINTER_SAMPLES) track.samples += x to y
    }

    private fun enqueueWorker(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Preserve already queued packets; a dropped frame fragment is resynchronized
            // when the next frame's chunk zero arrives.
        }
    }

    private fun enqueueCriticalWorker(task: () -> Unit) {
        try {
            worker.execute(task)
            return
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Fall through and wait for bounded queue capacity without evicting codec setup
            // or earlier ordered work.
        }
        while (!worker.isShutdown) {
            try {
                if (worker.queue.offer(task, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (worker.isShutdown) worker.remove(task)
                    return
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun enqueueVideoPacket(packet: JSONObject) {
        if (destroyed.get()) return
        val critical = packet.optString("type") == "VIDEO_CONFIG" ||
            packet.optString("type") == "VIDEO_STOP"
        if (critical) enqueueCriticalWorker { handlePacket(packet) }
        else enqueueWorker { handlePacket(packet) }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (destroyed.get()) return
        // Queue decoder creation before publishing the callback. Otherwise a concurrent
        // VIDEO_CONFIG can enter the worker first and be consumed before decoder exists.
        enqueueCriticalWorker {
            if (holder.surface.isValid && !destroyed.get()) decoder = H264ScreenDecoder(holder.surface)
        }
        val generation = surfaceGeneration.incrementAndGet()
        val pendingGate = Any()
        val pendingPackets = ArrayList<JSONObject>()
        var registrationReady = false
        val registration = PeerSessionRegistry.registerIncomingVideoPacketHandlerWithLatestConfig { packet ->
            if (!destroyed.get() && surfaceGeneration.get() == generation) {
                synchronized(pendingGate) {
                    // Recheck after acquiring the gate: surfaceDestroyed() may have
                    // invalidated this callback while it was waiting for registration.
                    if (destroyed.get() || surfaceGeneration.get() != generation) return@synchronized
                    if (registrationReady) enqueueVideoPacket(packet)
                    else pendingPackets.add(JSONObject(packet.toString()))
                }
            }
        }
        incomingVideoHandlerToken = registration.first
        // Queue the snapshot before packets that arrived while registration was
        // being installed. This prevents a stale cached config from following a
        // newer live config and resetting the decoder mid-stream.
        registration.second?.let { config -> enqueueCriticalWorker { handlePacket(config) } }
        synchronized(pendingGate) {
            pendingPackets.forEach(::enqueueVideoPacket)
            pendingPackets.clear()
            registrationReady = true
        }
        status.text = "接收窗口已就绪。远程触控需在被控手机启用 PhoneBridge 无障碍服务。"
    }

    private fun handlePacket(packet: JSONObject) {
        try {
            when (packet.optString("type")) {
                "VIDEO_CONFIG" -> {
                    val csd0 = packet.optString("csd0").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) }
                    val csd1 = packet.optString("csd1").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) }
                    videoWidth = packet.getInt("width")
                    videoHeight = packet.getInt("height")
                    decoder?.configure(videoWidth, videoHeight, csd0, csd1)
                    configured = true
                    clearPendingFrame()
                    lastCompletedFrameId = -1L
                    runOnUiThread {
                        fitVideoSurface()
                        status.text = "已连接视频流：${videoWidth} × ${videoHeight}"
                    }
                }
                "VIDEO_FRAME_PART" -> {
                    if (!configured) return
                    val frameId = packet.optLong("frameId", -1L)
                    val index = packet.optInt("chunkIndex", -1)
                    val count = packet.optInt("chunkCount", 0)
                    // Ordered TCP transport: only chunk zero may open a frame.
                    // Late fragments must never replace the frame being assembled.
                    if (frameId < 0 || frameId <= lastCompletedFrameId ||
                        count !in 1..MAX_FRAME_PARTS || index !in 0 until count) return
                    if (index == 0) {
                        if (frameId <= pendingFrameId) return
                        pendingFrameId = frameId
                        pendingChunkCount = count
                        receivedChunks = 0
                        pendingPts = packet.optLong("pts")
                        pendingFlags = packet.optInt("flags")
                        pendingFrame = ByteArrayOutputStream()
                    }
                    if (frameId != pendingFrameId || count != pendingChunkCount ||
                        index != receivedChunks || packet.optLong("pts") != pendingPts ||
                        packet.optInt("flags") != pendingFlags) return
                    val part = Base64.decode(packet.getString("data"), Base64.NO_WRAP)
                    if (part.isEmpty() || part.size > MAX_FRAME_PART_BYTES ||
                        pendingFrame.size() + part.size > MAX_FRAME_BYTES) {
                        clearPendingFrame()
                        return
                    }
                    pendingFrame.write(part)
                    receivedChunks++
                    if (receivedChunks == pendingChunkCount) {
                        decoder?.queueAccessUnit(pendingFrame.toByteArray(), pendingPts, pendingFlags)
                        lastCompletedFrameId = pendingFrameId
                        clearPendingFrame()
                    }
                }
                "VIDEO_STOP" -> {
                    configured = false
                    clearPendingFrame()
                    lastCompletedFrameId = -1L
                    decoder?.close()
                    runOnUiThread { status.text = "对端已停止屏幕共享。" }
                }
            }
        } catch (error: Exception) {
            runOnUiThread { status.text = "视频解码错误：${error.localizedMessage ?: "未知错误"}" }
        }
    }

    private fun clearPendingFrame() {
        pendingFrame.reset()
        pendingFrameId = -1L
        pendingChunkCount = 0
        receivedChunks = 0
        pendingPts = 0L
        pendingFlags = 0
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (videoWidth > 0 && videoHeight > 0) fitVideoSurface()
    }

    private fun fitVideoSurface() {
        if (!::videoContainer.isInitialized || videoWidth <= 0 || videoHeight <= 0) return
        videoContainer.post {
            val availableWidth = videoContainer.width
            val availableHeight = videoContainer.height
            if (availableWidth <= 0 || availableHeight <= 0) return@post
            val scale = minOf(
                availableWidth.toFloat() / videoWidth,
                availableHeight.toFloat() / videoHeight
            )
            val fittedWidth = (videoWidth * scale).toInt().coerceAtLeast(1)
            val fittedHeight = (videoHeight * scale).toInt().coerceAtLeast(1)
            val current = surfaceView.layoutParams as? FrameLayout.LayoutParams
            if (current?.width == fittedWidth && current.height == fittedHeight && current.gravity == Gravity.CENTER) return@post
            surfaceView.layoutParams = FrameLayout.LayoutParams(fittedWidth, fittedHeight, Gravity.CENTER)
        }
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Invalidate callbacks that dispatch() captured before unregistration.
        surfaceGeneration.incrementAndGet()
        incomingVideoHandlerToken?.let(PeerSessionRegistry::unregisterIncomingVideoPacketHandler)
        incomingVideoHandlerToken = null
        enqueueCriticalWorker {
            configured = false
            decoder?.close()
            decoder = null
            clearPendingFrame()
        }
    }

    override fun onDestroy() {
        // Close the admission gate before unregistering: dispatch() may already have
        // captured the old callback and invoke it after unregister returns.
        destroyed.set(true)
        surfaceGeneration.incrementAndGet()
        incomingVideoHandlerToken?.let(PeerSessionRegistry::unregisterIncomingVideoPacketHandler)
        incomingVideoHandlerToken = null
        // Serialize decoder teardown after any already-accepted packet work.
        enqueueCriticalWorker {
            configured = false
            decoder?.close()
            decoder = null
            clearPendingFrame()
        }
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val MAX_FRAME_BYTES = 8 * 1024 * 1024
        private const val MAX_POINTER_SAMPLES = 32
        private const val MAX_FRAME_PART_BYTES = 400_000
        private const val MAX_FRAME_PARTS = (MAX_FRAME_BYTES + MAX_FRAME_PART_BYTES - 1) / MAX_FRAME_PART_BYTES
    }
}
