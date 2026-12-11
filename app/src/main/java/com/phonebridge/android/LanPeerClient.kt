package com.phonebridge.android

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Client side of the explicit pairing handshake. The connected socket and
 * derived session key are retained for authenticated video and remote-control messages.
 */
class LanPeerClient {
    @Volatile private var socket: Socket? = null
    @Volatile private var session: SecurePeerSession? = null
    private val connecting = AtomicBoolean(false)

    fun connect(
        host: String,
        port: Int,
        pairingCode: String,
        onResult: (String) -> Unit
    ) {
        if (!connecting.compareAndSet(false, true)) return
        Thread({
            var candidate: Socket? = null
            try {
                candidate = Socket()
                candidate.connect(InetSocketAddress(host.trim(), port), 3_000)
                val key = SecurePairingProtocol.authenticateClient(candidate, pairingCode)
                if (key == null) {
                    candidate.close()
                    onResult("配对验证失败。请检查设备地址、端口和完整配对密钥。")
                } else {
                    candidate.soTimeout = 0
                    socket?.close()
                    session?.close()
                    socket = candidate
                    val channel = SecureSocketChannel(candidate, key, isServer = false)
                    key.fill(0)
                    session = SecurePeerSession(
                        channel = channel,
                        localRole = "CLIENT",
                        onStatus = onResult
                    ).also { it.start() }
                    onResult("加密身份验证成功，正在交换设备能力并监测连接状态。H.264 画面流和远程操作消息通道已就绪。")
                }
            } catch (e: Exception) {
                runCatching { candidate?.close() }
                onResult("连接失败：${e.localizedMessage ?: "网络错误"}")
            } finally {
                connecting.set(false)
            }
        }, "PhoneBridge-pair-client").start()
    }

    fun sendSessionMessage(message: JSONObject) {
        session?.send(message) ?: error("尚未建立配对会话")
    }

    fun close() {
        runCatching { session?.close() }
        session = null
        socket = null
    }
}
