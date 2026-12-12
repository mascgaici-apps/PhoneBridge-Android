package com.phonebridge.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SecurePairingProtocolTest {
    @Test fun pairingCodeHas256BitsOfRandomMaterial() {
        val first = SecurePairingProtocol.newPairingCode()
        val second = SecurePairingProtocol.newPairingCode()

        assertEquals(43, first.length)
        assertEquals(43, second.length)
        assertFalse(first == second)
    }

    @Test fun clientAndServerDeriveTheSameSessionKey() {
        val code = SecurePairingProtocol.newPairingCode()
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverResult = executor.submit<ByteArray?> {
                server.accept().use { socket ->
                    SecurePairingProtocol.authenticateServer(socket, code)
                }
            }
            Socket("127.0.0.1", server.localPort).use { client ->
                val clientKey = SecurePairingProtocol.authenticateClient(client, code)
                val serverKey = serverResult.get(10, TimeUnit.SECONDS)
                assertNotNull(clientKey)
                assertNotNull(serverKey)
                assertArrayEquals(serverKey, clientKey)
                assertEquals(32, clientKey!!.size)
            }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun incorrectPairingCodeIsRejectedByBothPeers() {
        val serverCode = SecurePairingProtocol.newPairingCode()
        val wrongClientCode = SecurePairingProtocol.newPairingCode()
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverResult = executor.submit<ByteArray?> {
                server.accept().use { socket ->
                    SecurePairingProtocol.authenticateServer(socket, serverCode)
                }
            }
            Socket("127.0.0.1", server.localPort).use { client ->
                assertNull(SecurePairingProtocol.authenticateClient(client, wrongClientCode))
                assertNull(serverResult.get(10, TimeUnit.SECONDS))
            }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun rejectedPairingAttemptDoesNotProceedToReadPeerKey() {
        val code = SecurePairingProtocol.newPairingCode()
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverResult = executor.submit<ByteArray?> {
                server.accept().use { socket ->
                    SecurePairingProtocol.authenticateServer(socket, code) { false }
                }
            }
            Socket("127.0.0.1", server.localPort).use { client ->
                assertNull(SecurePairingProtocol.authenticateClient(client, code))
                assertNull(serverResult.get(10, TimeUnit.SECONDS))
            }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }
}
