package com.phonebridge.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Advertises this installation for discovery and accepts only the explicit
 * authenticated pairing handshake. Session messages are handled by SecurePeerSession.
 */
class LanPeerHost(context: Context) {
    companion object {
        private const val PAIRING_CODE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_PAIRING_ATTEMPTS = 5
    }
    private val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val executor = Executors.newSingleThreadExecutor()
    // Bound concurrent handshakes and queued sockets from LAN peers.
    private val clientExecutor = ThreadPoolExecutor(1, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(8), ThreadPoolExecutor.AbortPolicy())
    private val running = AtomicBoolean(false)
    val pairingCode: String = SecurePairingProtocol.newPairingCode()
    private val authenticatedSessions = ConcurrentHashMap<Socket, SecurePeerSession>()
    private val acceptedClients = ConcurrentHashMap.newKeySet<Socket>()
    private val pairingCreatedAt = SystemClock.elapsedRealtime()
    private val pairingAttempts = AtomicInteger(0)
    private val pairingInProgress = AtomicBoolean(false)
    private val pairingCompleted = AtomicBoolean(false)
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
                    acceptedClients.add(client)
                    try {
                        clientExecutor.execute { handleClient(client, onStatus) }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        acceptedClients.remove(client)
                        runCatching { client.close() }
                        onStatus("连接请求过多，已拒绝新的配对连接。")
                    }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("本机广播未能启动：${e.localizedMessage ?: "网络错误"}")
                stop()
            }
        }
    }

    private fun handleClient(client: Socket, onStatus: (String) -> Unit) {
        try {
            if (!running.get() || pairingCompleted.get() ||
                SystemClock.elapsedRealtime() - pairingCreatedAt > PAIRING_CODE_TTL_MS ||
                !pairingInProgress.compareAndSet(false, true)
            ) {
                runCatching { client.close() }
                return
            }
            var completed = false
            var pendingSession: SecurePeerSession? = null
            try {
                val key = SecurePairingProtocol.authenticateServer(client, pairingCode) {
                    pairingAttempts.incrementAndGet() <= MAX_PAIRING_ATTEMPTS
                }
                if (key != null && running.get()) {
                    client.soTimeout = 0
                    val channel = SecureSocketChannel(client, key, isServer = true)
                    key.fill(0)
                    val session = SecurePeerSession(
                        channel = channel,
                        localRole = "HOST",
                        onStatus = onStatus,
                        onClosed = {
                            authenticatedSessions.remove(client)
                            pairingInProgress.set(false)
                            // Allow a fresh authenticated reconnect while the short-lived
                            // pairing code is still valid and the attempt budget remains.
                            pairingCompleted.set(false)
                        }
                    )
                    pendingSession = session
                    authenticatedSessions[client] = session
                    // Publish the completed state before starting the reader thread.
                    // The peer may disconnect immediately; onClosed must be able to
                    // clear this flag without a later write re-locking pairing.
                    pairingCompleted.set(true)
                    if (session.start()) {
                        completed = true
                        onStatus("已建立 AES-GCM 加密会话，正在交换设备能力；H.264 视频与远程操作消息通道已就绪。")
                    } else {
                        runCatching { session.close() }
                        runCatching { client.close() }
                    }
                } else {
                    client.close()
                }
            } catch (_: Exception) {
                pendingSession?.let { session ->
                    authenticatedSessions.remove(client, session)
                    runCatching { session.close() }
                }
                runCatching { client.close() }
            } finally {
                if (!completed) {
                    pairingInProgress.set(false)
                    pairingCompleted.set(false)
                }
            }
        } finally {
            acceptedClients.remove(client)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        registrationListener?.let { listener ->
            runCatching { manager.unregisterService(listener) }
        }
        registrationListener = null
        executor.shutdownNow()
        clientExecutor.shutdownNow()
        acceptedClients.toList().forEach { client -> runCatching { client.close() } }
        acceptedClients.clear()
        authenticatedSessions.values.toList().forEach { session -> runCatching { session.close() } }
        authenticatedSessions.clear()
        runCatching { server?.close() }
        server = null
    }
}
