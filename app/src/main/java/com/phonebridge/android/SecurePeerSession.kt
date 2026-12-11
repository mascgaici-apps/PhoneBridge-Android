package com.phonebridge.android

import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Authenticated peer message loop for capabilities, keepalive and stream packets. */
class SecurePeerSession(
    private val channel: SecureSocketChannel,
    private val localRole: String,
    private val onStatus: (String) -> Unit = {},
    private val onMessage: (JSONObject) -> Unit = {},
    private val onClosed: () -> Unit = {}
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lastPongAt = AtomicLong(SystemClock.elapsedRealtime())
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    fun start(): Boolean {
        // Do not hold this session's monitor while entering PeerSessionRegistry:
        // registry broadcasts hold their own monitor while send() may call close().
        // Keeping start() outside the session monitor prevents a registry/session
        // lock inversion when a concurrent socket write fails.
        if (closed.get() || !started.compareAndSet(false, true)) return false
        if (!running.compareAndSet(false, true)) return false
        try {
            send(JSONObject().put("type", "CAPABILITIES").put("protocol", PROTOCOL_VERSION)
                .put("role", localRole).put("screenCapture", "USER_CONSENT_REQUIRED")
                .put("videoCodec", "H264").put("remoteInput", "ACCESSIBILITY_REQUIRED")
                .put("device", android.os.Build.MODEL))
            if (!running.get()) return false

            // Registration and cached-config replay are atomic with respect to stream broadcasts.
            PeerSessionRegistry.addWithLatestVideoConfig(this)
            // close() can win immediately before registration and remove nothing.
            // Re-check after registration so that race cannot leave a dead session
            // in the process-wide registry.
            if (!running.get() || closed.get()) {
                PeerSessionRegistry.remove(this)
                return false
            }

            // A failed reader-thread start must not leave a registered session without
            // a reader or heartbeat task. The catch below closes the channel and registry entry.
            Thread({ readLoop() }, "PhoneBridge-secure-reader").start()
            scheduler.scheduleAtFixedRate({
                if (!running.get()) return@scheduleAtFixedRate
                if (SystemClock.elapsedRealtime() - lastPongAt.get() > HEARTBEAT_TIMEOUT_MS) {
                    onStatus("对端心跳超时，安全会话已断开。")
                    close()
                } else {
                    send(JSONObject().put("type", "PING").put("at", SystemClock.elapsedRealtime()))
                }
            }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
            return running.get() && !closed.get()
        } catch (failure: Throwable) {
            // Includes thread creation failures and scheduler rejection. Do not leave a
            // half-started session in PeerSessionRegistry or in the owning client/host.
            runCatching { close() }
            runCatching {
                onStatus("安全会话启动失败：" + (failure.localizedMessage ?: "线程或调度器不可用"))
            }
            return false
        }
    }

    private fun readLoop() {
        try {
            while (running.get()) {
                val packet = JSONObject(String(channel.readMessage(), Charsets.UTF_8))
                when (packet.optString("type")) {
                    "PING" -> send(JSONObject().put("type", "PONG").put("at", packet.optLong("at"))
                        .put("receivedAt", SystemClock.elapsedRealtime()))
                    "PONG" -> lastPongAt.set(SystemClock.elapsedRealtime())
                    "CAPABILITIES" -> {
                        val version = packet.optInt("protocol", -1)
                        if (version != PROTOCOL_VERSION) {
                            onStatus("对端协议版本不兼容（" + version + "）。")
                            close()
                            return
                        }
                        onStatus("安全会话在线；对端：" + packet.optString("device", "Android") +
                            "，角色：" + packet.optString("role", "未知") +
                            "。H.264 视频通道已接入；远程触控需要被控端启用无障碍服务。")
                        onMessage(packet)
                    }
                    "CLOSE" -> {
                        onStatus("对端主动结束了安全会话。")
                        close()
                        return
                    }
                    else -> {
                        PeerSessionRegistry.dispatch(this, packet)
                        RemoteControlAccessibilityService.handle(packet)
                        onMessage(packet)
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) onStatus("安全会话已断开：" + (e.localizedMessage ?: "连接关闭"))
            close()
        }
    }

    fun send(packet: JSONObject) {
        if (closed.get() || (!running.get() && packet.optString("type") != "CAPABILITIES")) return
        runCatching { channel.sendMessage(packet.toString().toByteArray(Charsets.UTF_8)) }
            .onFailure {
                if (running.get()) onStatus("发送会话消息失败：" + (it.localizedMessage ?: "网络错误"))
                close()
            }
    }

    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        PeerSessionRegistry.remove(this)
        scheduler.shutdownNow()
        runCatching { channel.close() }
        onClosed()
    }

    companion object {
        private const val PROTOCOL_VERSION = 1
        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val HEARTBEAT_TIMEOUT_MS = 20_000L
    }
}
