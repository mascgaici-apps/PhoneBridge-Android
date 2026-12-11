package com.phonebridge.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Advertises this installation for discovery and accepts only the explicit
 * authenticated pairing handshake. It does not yet accept remote input commands.
 */
class LanPeerHost(context: Context) {
    private val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val executor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    val pairingCode: String = SecurePairingProtocol.newPairingCode()
    private val authenticatedSessions = ConcurrentHashMap<Socket, SecureSocketChannel>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var registrationListener: NsdManager.RegistrationListener? = null

    fun start(onStatus: (String) -> Unit = {}) {
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                val socket = ServerSocket(0)
                server = socket
                if (!running.get()) {
                    socket.close()
                    server = null
                    return@execute
                }
                val service = NsdServiceInfo().apply {
                    serviceName = "PhoneBridge-${Build.MODEL.take(18)}"
                    serviceType = LanPeerDiscovery.SERVICE_TYPE
                    port = socket.localPort
                }
                val listener = object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(info: NsdServiceInfo) {
                        onStatus("本机已在局域网广播，可被另一台 PhoneBridge 发现。")
                    }
                    override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                        onStatus("设备广播失败（错误码 $errorCode）。")
                        stop()
                    }
                    override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                    override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                        onStatus("停止广播时出现错误（错误码 $errorCode）。")
                    }
                }
                registrationListener = listener
                manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
                while (running.get()) {
                    val client = socket.accept()
                    Thread({ handleClient(client, onStatus) }, "PhoneBridge-peer-session").start()
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("本机广播未能启动：${e.localizedMessage ?: "网络错误"}")
                stop()
            }
        }
    }

    private fun handleClient(client: Socket, onStatus: (String) -> Unit) {
        try {
            val key = SecurePairingProtocol.authenticateServer(client, pairingCode)
            if (key != null && running.get()) {
                client.soTimeout = 0
                val channel = SecureSocketChannel(client, key, isServer = true)
                key.fill(0)
                authenticatedSessions[client] = channel
                onStatus("已建立经过身份验证的 AES-GCM 加密会话。屏幕视频和远程触控指令尚未接入。")
            } else {
                client.close()
            }
        } catch (_: Exception) {
            runCatching { client.close() }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        registrationListener?.let { listener ->
            runCatching { manager.unregisterService(listener) }
        }
        registrationListener = null
        authenticatedSessions.values.toList().forEach { channel -> runCatching { channel.close() } }
        authenticatedSessions.clear()
        runCatching { server?.close() }
        server = null
    }
}
