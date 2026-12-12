package com.phonebridge.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
                server.accept().use { SecurePairingProtocol.authenticateServer(it, code) }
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

    @Test fun incorrectPairingCodeIsRejectedByBothPeersWithoutTimeout() {
        val serverCode = SecurePairingProtocol.newPairingCode()
        val wrongClientCode = SecurePairingProtocol.newPairingCode()
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverResult = executor.submit<ByteArray?> {
                server.accept().use { SecurePairingProtocol.authenticateServer(it, serverCode) }
            }
            Socket("127.0.0.1", server.localPort).use { client ->
                assertNull(SecurePairingProtocol.authenticateClient(client, wrongClientCode))
                assertNull(serverResult.get(3, TimeUnit.SECONDS))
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
                server.accept().use { SecurePairingProtocol.authenticateServer(it, code) { false } }
            }
            Socket("127.0.0.1", server.localPort).use { client ->
                val reader = client.getInputStream().bufferedReader()
                assertEquals("PHONEBRIDGE_DISCOVERY/1", reader.readLine())
                client.getOutputStream().apply {
                    write("PHONEBRIDGE_PAIR/1\n".toByteArray(Charsets.UTF_8))
                    flush()
                }
                assertNull(serverResult.get(3, TimeUnit.SECONDS))
            }
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun discoveryProbeDoesNotConsumePairingAttemptBudget() {
        val code = SecurePairingProtocol.newPairingCode()
        val attempts = AtomicInteger()
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverResult = executor.submit<ByteArray?> {
                server.accept().use {
                    SecurePairingProtocol.authenticateServer(it, code) {
                        attempts.incrementAndGet()
                        true
                    }
                }
            }
            Socket("127.0.0.1", server.localPort).use {
                assertEquals("PHONEBRIDGE_DISCOVERY/1", it.getInputStream().bufferedReader().readLine())
            }
            assertNull(serverResult.get(3, TimeUnit.SECONDS))
            assertEquals(0, attempts.get())
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }
}

class SecureSocketChannelTest {
    @Test fun encryptedMessagesRoundTripInBothDirections() {
        val key = ByteArray(32) { it.toByte() }
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit {
                server.accept().use { socket ->
                    SecureSocketChannel(socket, key, true).use { channel ->
                        assertArrayEquals("client→server".toByteArray(), channel.readMessage())
                        channel.sendMessage("server→client".toByteArray())
                    }
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, key, false).use { channel ->
                    channel.sendMessage("client→server".toByteArray())
                    assertArrayEquals("server→client".toByteArray(), channel.readMessage())
                }
            }
            serverTask.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun mismatchedSessionKeyFailsAuthentication() {
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit<Boolean> {
                server.accept().use { socket ->
                    SecureSocketChannel(socket, ByteArray(32) { 1 }, true).use { channel ->
                        try { channel.readMessage(); false } catch (_: SecurityException) { true }
                    }
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, ByteArray(32) { 2 }, false).use {
                    it.sendMessage("must not decrypt".toByteArray())
                }
            }
            assertEquals(true, serverTask.get(5, TimeUnit.SECONDS))
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun tamperedFrameFailsAuthenticationAndClosesChannel() {
        val key = ByteArray(32) { 7 }
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit<Boolean> {
                server.accept().use { socket ->
                    java.io.DataOutputStream(socket.getOutputStream()).apply {
                        writeInt(16)
                        writeLong(0L)
                        write(ByteArray(16))
                        flush()
                    }
                    true
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, key, false).use { channel ->
                    try { channel.readMessage(); throw AssertionError("Tampered frame was accepted") }
                    catch (_: SecurityException) { assertEquals(true, socket.isClosed) }
                }
            }
            assertEquals(true, serverTask.get(5, TimeUnit.SECONDS))
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun invalidFrameLengthClosesChannel() {
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit {
                server.accept().use { socket ->
                    java.io.DataOutputStream(socket.getOutputStream()).apply {
                        writeInt(0)
                        flush()
                    }
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, ByteArray(32) { 4 }, false).use { channel ->
                    try { channel.readMessage(); throw AssertionError("Invalid frame length was accepted") }
                    catch (_: SecurityException) { assertEquals(true, socket.isClosed) }
                }
            }
            serverTask.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun truncatedFrameHeaderClosesChannel() {
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit {
                server.accept().use { socket ->
                    socket.getOutputStream().write(byteArrayOf(0, 0))
                    socket.getOutputStream().flush()
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, ByteArray(32) { 5 }, false).use { channel ->
                    try { channel.readMessage(); throw AssertionError("Truncated header was accepted") }
                    catch (_: java.io.EOFException) { assertEquals(true, socket.isClosed) }
                }
            }
            serverTask.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun truncatedFrameBodyClosesChannel() {
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit {
                server.accept().use { socket ->
                    java.io.DataOutputStream(socket.getOutputStream()).apply {
                        writeInt(32)
                        writeLong(0L)
                        write(ByteArray(8))
                        flush()
                    }
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, ByteArray(32) { 6 }, false).use { channel ->
                    try { channel.readMessage(); throw AssertionError("Truncated body was accepted") }
                    catch (_: java.io.EOFException) { assertEquals(true, socket.isClosed) }
                }
            }
            serverTask.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun replayedFrameIsRejected() {
        val key = ByteArray(32) { 9 }
        val message = "one-time frame".toByteArray()
        // A client-side channel receives server-to-client frames (direction 1).
        val nonce = ByteBuffer.allocate(12).putInt(1).putLong(0L).array()
        val aad = nonce.copyOf()
        val encrypted = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").run {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(message)
        }
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverTask = executor.submit {
                server.accept().use { socket ->
                    val out = java.io.DataOutputStream(socket.getOutputStream())
                    repeat(2) {
                        out.writeInt(encrypted.size)
                        out.writeLong(0L)
                        out.write(encrypted)
                        out.flush()
                    }
                }
            }
            Socket("127.0.0.1", server.localPort).use { socket ->
                SecureSocketChannel(socket, key, false).use { channel ->
                    assertArrayEquals(message, channel.readMessage())
                    try { channel.readMessage(); throw AssertionError("Replay was accepted") }
                    catch (_: SecurityException) { }
                }
            }
            serverTask.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }
}
