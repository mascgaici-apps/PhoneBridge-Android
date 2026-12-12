package com.phonebridge.android

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.net.Socket
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.Base64

/**
 * Ephemeral ECDH + transcript-authentication handshake.
 *
 * Pairing codes are 256-bit random secrets, not short PINs. A successful
 * handshake yields a fresh 256-bit session key. No command is trusted merely
 * because a peer was discovered on the LAN.
 */
object SecurePairingProtocol {
    private const val BANNER = "PHONEBRIDGE_DISCOVERY/1"
    private const val MAX_PUBLIC_KEY_BYTES = 1024
    private val random = SecureRandom()

    fun newPairingCode(): String {
        val secret = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
    }

    fun authenticateServer(
        socket: Socket,
        pairingCode: String,
        onPairingAttempt: () -> Boolean = { true }
    ): ByteArray? {
        socket.soTimeout = 8_000
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        output.write("$BANNER\n".toByteArray(Charsets.UTF_8))
        output.flush()

        val command = readUtfLine(input) ?: return null
        if (command != "PHONEBRIDGE_PAIR/1") return null
        // Discovery probes never submit a pairing command and do not consume attempts.
        if (!onPairingAttempt()) return null
        val clientPublic = readSized(input) ?: return null
        val clientNonce = ByteArray(32)
        if (!readFully(input, clientNonce)) return null

        val hostKeys = newEcKeyPair()
        val hostPublic = hostKeys.public.encoded
        val hostNonce = ByteArray(32).also(random::nextBytes)
        val transcript = transcript(clientPublic, hostPublic, clientNonce, hostNonce)
        val token = decodeCode(pairingCode) ?: return null
        try {
            val hostProof = hmac(token, "host".toByteArray() + transcript)
            writeSized(output, hostPublic)
            output.write(hostNonce)
            output.write(hostProof)
            output.flush()

            val clientProof = ByteArray(32)
            if (!readFully(input, clientProof)) return null
            if (!MessageDigest.isEqual(clientProof, hmac(token, "client".toByteArray() + transcript))) {
                output.write(0)
                output.flush()
                return null
            }
            val key = deriveSessionKey(hostKeys, clientPublic, transcript, token)
            output.write(1)
            output.flush()
            return key
        } finally {
            token.fill(0)
        }
    }

    fun authenticateClient(socket: Socket, pairingCode: String): ByteArray? {
        socket.soTimeout = 8_000
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        if (readUtfLine(input) != BANNER) return null

        val token = decodeCode(pairingCode) ?: return null
        try {
            val clientKeys = newEcKeyPair()
            val clientPublic = clientKeys.public.encoded
            val clientNonce = ByteArray(32).also(random::nextBytes)
            writeLine(output, "PHONEBRIDGE_PAIR/1")
            writeSized(output, clientPublic)
            output.write(clientNonce)
            output.flush()

            val hostPublic = readSized(input) ?: return null
            val hostNonce = ByteArray(32)
            val hostProof = ByteArray(32)
            if (!readFully(input, hostNonce) || !readFully(input, hostProof)) return null
            val transcript = transcript(clientPublic, hostPublic, clientNonce, hostNonce)
            if (!MessageDigest.isEqual(hostProof, hmac(token, "host".toByteArray() + transcript))) {
                // Send an explicit invalid proof so the server can reject promptly
                // instead of waiting for its socket timeout after a bad pairing code.
                output.write(ByteArray(32))
                output.flush()
                input.read()
                return null
            }

            val clientProof = hmac(token, "client".toByteArray() + transcript)
            output.write(clientProof)
            output.flush()
            if (input.read() != 1) return null
            return deriveSessionKey(clientKeys, hostPublic, transcript, token)
        } finally {
            token.fill(0)
        }
    }

    private fun newEcKeyPair() = KeyPairGenerator.getInstance("EC").run {
        initialize(java.security.spec.ECGenParameterSpec("secp256r1"), random)
        generateKeyPair()
    }

    private fun deriveSessionKey(
        localKeys: java.security.KeyPair,
        remotePublicBytes: ByteArray,
        transcript: ByteArray,
        token: ByteArray
    ): ByteArray {
        val remotePublic = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(remotePublicBytes))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(localKeys.private)
        agreement.doPhase(remotePublic, true)
        val shared = agreement.generateSecret()
        val salt = MessageDigest.getInstance("SHA-256").digest(transcript + token)
        val prk = hmac(salt, shared)
        return try {
            hmac(prk, "PhoneBridge session key v1".toByteArray() + byteArrayOf(1))
        } finally {
            shared.fill(0)
            salt.fill(0)
            prk.fill(0)
        }
    }

    private fun transcript(cp: ByteArray, hp: ByteArray, cn: ByteArray, hn: ByteArray) =
        cp + hp + cn + hn

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    private fun decodeCode(value: String): ByteArray? = try {
        Base64.getUrlDecoder().decode(value.trim()).takeIf { it.size == 32 }
    } catch (_: Exception) { null }

    private fun readUtfLine(input: java.io.InputStream): String? {
        val line = StringBuilder()
        while (line.length <= 128) {
            val next = input.read()
            if (next < 0) return null
            if (next == 10) return line.toString().trimEnd('\r')
            line.append(next.toChar())
        }
        return null
    }

    private fun readSized(input: java.io.InputStream): ByteArray? {
        val header = ByteArray(2)
        if (!readFully(input, header)) return null
        val size = ((header[0].toInt() and 0xff) shl 8) or (header[1].toInt() and 0xff)
        if (size !in 1..MAX_PUBLIC_KEY_BYTES) return null
        return ByteArray(size).takeIf { readFully(input, it) }
    }

    private fun writeSized(output: java.io.OutputStream, value: ByteArray) {
        require(value.size in 1..MAX_PUBLIC_KEY_BYTES)
        output.write(byteArrayOf((value.size ushr 8).toByte(), value.size.toByte()))
        output.write(value)
    }

    private fun readFully(input: java.io.InputStream, value: ByteArray): Boolean {
        var offset = 0
        while (offset < value.size) {
            val count = input.read(value, offset, value.size - offset)
            if (count <= 0) return false
            offset += count
        }
        return true
    }

    private fun writeLine(output: java.io.OutputStream, value: String) {
        output.write((value + "\n").toByteArray(Charsets.UTF_8))
    }
}
