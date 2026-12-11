package com.phonebridge.android

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * Client side of the explicit pairing handshake. The connected socket and
 * derived session key are retained for authenticated video and remote-control messages.
 */
class LanPeerClient {
    @Volatile private var socket: Socket? = null
    @Volatile private var session: SecurePeerSession? = null
    @Volatile private var pendingSocket: Socket? = null
    private val connecting = AtomicBoolean(false)
    private val connectionGeneration = AtomicLong(0)
    private val stateLock = Any()

    fun connect(
        host: String,
        port: Int,
        pairingCode: String,
        onResult: (String) -> Unit
    ) {
        if (!connecting.compareAndSet(false, true)) return
        val attemptGeneration = connectionGeneration.incrementAndGet()
        val worker = Thread({
            var candidate: Socket? = null
            try {
                candidate = Socket()
                pendingSocket = candidate
                if (attemptGeneration != connectionGeneration.get()) {
                    candidate.close()
                    return@Thread
                }
                candidate.connect(InetSocketAddress(host.trim(), port), 3_000)
                val key = SecurePairingProtocol.authenticateClient(candidate, pairingCode)
                if (key == null) {
                    candidate.close()
                    onResult("配对验证失败。请检查设备地址、端口和完整配对密钥。")
                } else {
                    candidate.soTimeout = 0
                    if (attemptGeneration != connectionGeneration.get()) {
                        key.fill(0)
                        candidate.close()
                        return@Thread
                    }
                    val channel = SecureSocketChannel(candidate, key, isServer = false)
                    key.fill(0)
                    lateinit var newSession: SecurePeerSession
                    newSession = SecurePeerSession(
                        channel = channel,
                        localRole = "CLIENT",
                        onStatus = onResult,
                        onClosed = {
                            synchronized(stateLock) {
                                if (session === newSession) {
                                    session = null
                                    socket = null
                                }
                            }
                        }
                    )
                    var oldSession: SecurePeerSession? = null
                    var oldSocket: Socket? = null
                    val accepted = synchronized(stateLock) {
                        if (attemptGeneration != connectionGeneration.get()) {
                            false
                        } else {
                            oldSession = session
                            oldSocket = socket
                            session = newSession
                            socket = candidate
                            true
                        }
                    }
                    if (!accepted) {
                        newSession.close()
                        candidate.close()
                        return@Thread
                    }
                    oldSession?.close()
                    runCatching { oldSocket?.close() }
                    if (newSession.start()) {
                        onResult("加密身份验证成功，正在交换设备能力并监测连接状态。H.264 画面流和远程操作消息通道已就绪。")
                    } else {
                        newSession.close()
                        runCatching { candidate.close() }
                        onResult("身份验证已通过，但安全会话启动失败；请重新发起配对。")
                    }
                }
            } catch (e: Exception) {
                runCatching { candidate?.close() }
                onResult("连接失败：${e.localizedMessage ?: "网络错误"}")
            } finally {
                if (pendingSocket === candidate) pendingSocket = null
                connecting.set(false)
            }
        }, "PhoneBridge-pair-client")
        try {
            worker.start()
        } catch (failure: Throwable) {
            // Thread creation can fail before the worker's finally block exists.
            // Release the connection gate here so the user can retry pairing.
            pendingSocket?.let { runCatching { it.close() } }
            pendingSocket = null
            connecting.set(false)
            onResult("无法启动配对线程：" + (failure.localizedMessage ?: "系统资源暂不可用"))
        }
    }

    fun sendSessionMessage(message: JSONObject) {
        session?.send(message) ?: error("尚未建立配对会话")
    }

    fun close() {
        // Invalidate any in-flight handshake before detaching the current session.
        connectionGeneration.incrementAndGet()
        val oldSession: SecurePeerSession?
        val oldSocket: Socket?
        val pending = pendingSocket
        pendingSocket = null
        synchronized(stateLock) {
            oldSession = session
            oldSocket = socket
            session = null
            socket = null
        }
        runCatching { oldSession?.close() }
        runCatching { oldSocket?.close() }
        if (pending !== oldSocket) runCatching { pending?.close() }
    }
}
