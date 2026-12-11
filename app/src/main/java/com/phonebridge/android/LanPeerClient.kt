package com.phonebridge.android

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client side of the explicit pairing handshake. The connected socket and
 * derived session key are retained for the next encrypted transport stage.
 */
class LanPeerClient {
    @Volatile private var socket: Socket? = null
    @Volatile private var sessionKey: ByteArray? = null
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
                    sessionKey?.fill(0)
                    socket = candidate
                    sessionKey = key
                    onResult("加密身份验证成功。当前已建立配对会话，画面流和远程触控消息尚未接入。")
                }
            } catch (e: Exception) {
                runCatching { candidate?.close() }
                onResult("连接失败：${e.localizedMessage ?: "网络错误"}")
            } finally {
                connecting.set(false)
            }
        }, "PhoneBridge-pair-client").start()
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
        sessionKey?.fill(0)
        sessionKey = null
    }
}
