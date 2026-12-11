package com.phonebridge.android

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local bridge between capture, decoder UI and authenticated peer sessions. */
object PeerSessionRegistry {
    private val sessions = CopyOnWriteArraySet<SecurePeerSession>()
    @Volatile private var videoConfig: JSONObject? = null
    @Volatile private var incomingVideoConfig: JSONObject? = null
    @Volatile private var incomingVideoHandler: ((JSONObject) -> Unit)? = null
    @Volatile private var incomingVideoHandlerToken = 0L

    @Synchronized fun registerIncomingVideoPacketHandler(handler: (JSONObject) -> Unit): Long {
        incomingVideoHandlerToken += 1L
        incomingVideoHandler = handler
        return incomingVideoHandlerToken
    }

    @Synchronized fun unregisterIncomingVideoPacketHandler(token: Long) {
        if (incomingVideoHandlerToken == token) incomingVideoHandler = null
    }

    @Synchronized fun addWithLatestVideoConfig(session: SecurePeerSession) {
        sessions.add(session)
        // Keep registration and config replay ordered with VIDEO_CONFIG / VIDEO_STOP broadcasts.
        videoConfig?.let { session.send(JSONObject(it.toString())) }
    }
    // CopyOnWriteArraySet is thread-safe; do not acquire the registry monitor here.
    // send() may close a session while a synchronized broadcast is in progress, and
    // close() calls remove(). Keeping remove lock-free avoids registry/session lock inversion.
    fun remove(session: SecurePeerSession) { sessions.remove(session) }
    @Synchronized fun publishVideoConfig(packet: JSONObject) {
        videoConfig = JSONObject(packet.toString())
        sessions.toList().forEach { it.send(packet) }
    }
    @Synchronized fun latestVideoConfig(): JSONObject? = videoConfig?.let { JSONObject(it.toString()) }
    @Synchronized fun latestIncomingVideoConfig(): JSONObject? = incomingVideoConfig?.let { JSONObject(it.toString()) }
    @Synchronized fun broadcast(packet: JSONObject) {
        if (packet.optString("type") == "VIDEO_STOP") videoConfig = null
        sessions.toList().forEach { it.send(packet) }
    }
    fun dispatch(packet: JSONObject) {
        when (packet.optString("type")) {
            "VIDEO_CONFIG" -> incomingVideoConfig = JSONObject(packet.toString())
            "VIDEO_STOP" -> incomingVideoConfig = null
        }
        if (packet.optString("type").startsWith("VIDEO_")) incomingVideoHandler?.invoke(packet)
    }
    fun activeSessionCount(): Int = sessions.size
}
