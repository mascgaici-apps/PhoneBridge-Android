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
    @Volatile private var channel: SecureSocketChannel? = null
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
                    channel?.close()
                    socket = candidate
                    channel = SecureSocketChannel(candidate, key, isServer = false)
                    key.fill(0)
                    onResult("加密身份验证成功，AES-GCM 会话已建立。画面流和远程触控消息尚未接入。")
                }
            } catch (e: Exception) {
                runCatching { candidate?.close() }
                onResult("连接失败：${e.localizedMessage ?: "网络错误"}")
            } finally {
                connecting.set(false)
            }
        }, "PhoneBridge-pair-client").start()
    }

    fun sendEncryptedMessage(message: ByteArray) {
        channel?.sendMessage(message) ?: error("尚未建立配对会话")
    }

    fun readEncryptedMessage(): ByteArray =
        channel?.readMessage() ?: error("尚未建立配对会话")

    fun close() {
        runCatching { channel?.close() }
        channel = null
        socket = null
    }
}
