package com.phonebridge.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers PhoneBridge peers and verifies the TCP protocol banner before
 * showing them. NSD advertisements alone are not treated as a connection.
 */
class LanPeerDiscovery(context: Context, private val onUpdate: (List<Peer>) -> Unit) {
    data class Peer(val name: String, val host: String, val port: Int)

    companion object {
        const val SERVICE_TYPE = "_phonebridge._tcp."
        private const val EXPECTED_BANNER = "PHONEBRIDGE_DISCOVERY/1"
    }

    private val manager = context.applicationContext
        .getSystemService(Context.NSD_SERVICE) as NsdManager
    private val running = AtomicBoolean(false)
    private val peers = linkedMapOf<String, Peer>()
    // Bound concurrent banner probes and queued NSD resolutions; discovery is untrusted LAN input.
    private val ioExecutor = ThreadPoolExecutor(
        2, 4, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { runnable -> Thread(runnable, "PhoneBridge-peer-discovery").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!serviceInfo.serviceType.equals(SERVICE_TYPE, ignoreCase = true)) return
            manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                @Suppress("DEPRECATION")
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val address = if (Build.VERSION.SDK_INT >= 34) {
                        info.hostAddresses.firstOrNull()
                    } else {
                        info.host
                    } ?: return
                    val hostAddress = address.hostAddress ?: return
                    val name = info.serviceName
                    val port = info.port
                    if (!running.get()) return

                    // A service is listed only if it speaks our expected protocol.
                    try {
                        ioExecutor.execute {
                            if (!verifyPeer(hostAddress, port) || !running.get()) return@execute
                            synchronized(peers) {
                                if (!running.get()) return@synchronized
                                peers[name] = Peer(name, hostAddress, port)
                                onUpdate(peers.values.toList())
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        // Ignore excess or late NSD resolutions; the bounded queue protects the app.
                    }
                }
            })
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            if (!running.get()) return
            val snapshot = synchronized(peers) {
                peers.remove(serviceInfo.serviceName)
                peers.values.toList()
            }
            onUpdate(snapshot)
        }

        override fun onDiscoveryStopped(serviceType: String) {
            running.set(false)
            shutdownProbeWorkers()
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            running.set(false)
            shutdownProbeWorkers()
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            running.set(false)
            shutdownProbeWorkers()
        }
    }

    private fun verifyPeer(host: String, port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 1500)
                socket.soTimeout = 1500
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                reader.readLine() == EXPECTED_BANNER
            }
        } catch (_: Exception) {
            false
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        synchronized(peers) {
            peers.clear()
            onUpdate(emptyList())
        }
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            running.set(false)
            shutdownProbeWorkers()
            throw e
        }
    }

    private fun shutdownProbeWorkers() {
        ioExecutor.shutdownNow()
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            runCatching { manager.stopServiceDiscovery(discoveryListener) }
        }
        val wasNotEmpty = synchronized(peers) {
            val hadPeers = peers.isNotEmpty()
            peers.clear()
            hadPeers
        }
        if (wasNotEmpty) onUpdate(emptyList())
        // This discovery instance is replaced when the user starts a new scan.
        // Shut down probe workers so repeated scans do not leak background threads.
        shutdownProbeWorkers()
    }
}
