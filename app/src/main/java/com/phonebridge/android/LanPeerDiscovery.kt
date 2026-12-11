package com.phonebridge.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers PhoneBridge peers advertised on the same local network.
 * Discovery does not itself establish trust or enable remote input.
 */
class LanPeerDiscovery(context: Context, private val onUpdate: (List<Peer>) -> Unit) {
    data class Peer(val name: String, val host: String, val port: Int)

    companion object {
        const val SERVICE_TYPE = "_phonebridge._tcp."
    }

    private val manager = context.applicationContext
        .getSystemService(Context.NSD_SERVICE) as NsdManager
    private val running = AtomicBoolean(false)
    private val peers = linkedMapOf<String, Peer>()

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!serviceInfo.serviceType.trimEnd('.').endsWith("_tcp")) return
            manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                @Suppress("DEPRECATION")
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val address = if (Build.VERSION.SDK_INT >= 34) {
                        info.hostAddresses.firstOrNull()?.hostAddress
                    } else {
                        info.host?.hostAddress
                    } ?: return
                    synchronized(peers) {
                        peers[info.serviceName] = Peer(info.serviceName, address, info.port)
                        onUpdate(peers.values.toList())
                    }
                }
            })
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            synchronized(peers) {
                peers.remove(serviceInfo.serviceName)
                onUpdate(peers.values.toList())
            }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            running.set(false)
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            running.set(false)
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            running.set(false)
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
            throw e
        }
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            runCatching { manager.stopServiceDiscovery(discoveryListener) }
        }
    }
}
