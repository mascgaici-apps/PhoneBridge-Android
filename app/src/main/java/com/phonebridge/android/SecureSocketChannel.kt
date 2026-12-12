package com.phonebridge.android

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Length-framed AES-256-GCM transport with strict per-direction sequence
 * numbers. A fresh ECDH session key is required for every socket session.
 */
class SecureSocketChannel(
    private val socket: Socket,
    sessionKey: ByteArray,
    private val isServer: Boolean
) : AutoCloseable {
    private val key = sessionKey.also {
        require(it.size == 32) { "PhoneBridge requires a 256-bit session key" }
    }.copyOf()
    private val keyLock = Any()
    private var keyCleared = false
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())
    private val sendDirection = if (isServer) SERVER_TO_CLIENT else CLIENT_TO_SERVER
    private val receiveDirection = if (isServer) CLIENT_TO_SERVER else SERVER_TO_CLIENT
    private var sendCounter = 0L
    private var receiveCounter = 0L
    private val sendLock = Any()

    @Synchronized
    fun readMessage(): ByteArray {
        try {
            val frameLength = input.readInt()
            if (frameLength !in TAG_BYTES..(MAX_MESSAGE_BYTES + TAG_BYTES)) {
                throw SecurityException("Invalid encrypted frame length")
            }
            val counter = input.readLong()
            if (counter != receiveCounter) {
                throw SecurityException("Out-of-order or replayed PhoneBridge frame")
            }
            val encrypted = ByteArray(frameLength)
            input.readFully(encrypted)
            val nonce = nonce(receiveDirection, counter)
            val aad = aad(receiveDirection, counter)
            val plain = try {
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, nonce))
                    updateAAD(aad)
                    doFinal(encrypted)
                }
            } catch (e: Exception) {
                throw SecurityException("PhoneBridge frame authentication failed", e)
            }
            receiveCounter++
            return plain
        } catch (failure: Throwable) {
            // EOF, truncated headers/bodies, malformed frames and authentication failures
            // all terminate this session; never leave its key alive after a broken stream.
            close()
            throw failure
        }
    }

    fun sendMessage(message: ByteArray) {
        require(message.size <= MAX_MESSAGE_BYTES) { "PhoneBridge message is too large" }
        synchronized(sendLock) {
            try {
                check(!socket.isClosed) { "PhoneBridge channel is closed" }
                val counter = sendCounter
                val encrypted = Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, secretKey(), GCMParameterSpec(128, nonce(sendDirection, counter)))
                    updateAAD(aad(sendDirection, counter))
                    doFinal(message)
                }
                output.writeInt(encrypted.size)
                output.writeLong(counter)
                output.write(encrypted)
                output.flush()
                sendCounter++
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }
    }

    private fun secretKey(): SecretKeySpec = synchronized(keyLock) {
        check(!keyCleared) { "PhoneBridge channel key has been cleared" }
        // SecretKeySpec copies its input; erase our temporary heap copy immediately.
        val temporary = key.copyOf()
        try {
            SecretKeySpec(temporary, "AES")
        } finally {
            temporary.fill(0)
        }
    }

    private fun nonce(direction: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(direction).putLong(counter).array()

    private fun aad(direction: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(direction).putLong(counter).array()

    override fun close() {
        synchronized(keyLock) {
            if (!keyCleared) {
                key.fill(0)
                keyCleared = true
            }
        }
        // Close outside keyLock so a blocked reader can always be interrupted.
        runCatching { socket.close() }
    }

    companion object {
        private const val SERVER_TO_CLIENT = 1
        private const val CLIENT_TO_SERVER = 2
        private const val TAG_BYTES = 16
        private const val MAX_MESSAGE_BYTES = 1_048_576
    }
}
