package com.phonebridge.android

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local bridge between capture, decoder UI and authenticated peer sessions. */
object PeerSessionRegistry {
    private val sessions = CopyOnWriteArraySet<SecurePeerSession>()
    // Session.close() may hold a session monitor while removing itself. Run the
    // synchronized empty-registry check asynchronously so it never waits for the
    // registry monitor from inside that close path.
    private val incomingCleanup = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "PhoneBridge-video-cleanup").apply { isDaemon = true }
    }
    @Volatile private var videoConfig: JSONObject? = null
    @Volatile private var incomingVideoConfig: JSONObject? = null
    @Volatile private var incomingVideoHandler: ((JSONObject) -> Unit)? = null
    @Volatile private var incomingVideoHandlerToken = 0L

    @Synchronized fun registerIncomingVideoPacketHandler(handler: (JSONObject) -> Unit): Long {
        incomingVideoHandlerToken += 1L
        incomingVideoHandler = handler
        return incomingVideoHandlerToken
    }

    @Synchronized fun registerIncomingVideoPacketHandlerWithLatestConfig(
        handler: (JSONObject) -> Unit
    ): Pair<Long, JSONObject?> {
        incomingVideoHandlerToken += 1L
        incomingVideoHandler = handler
        // Capture the cache under the same monitor used by dispatch(). A packet
        // arriving before registration is represented here; one arriving after
        // registration is delivered to the newly-installed handler.
        return incomingVideoHandlerToken to incomingVideoConfig?.let { JSONObject(it.toString()) }
    }

    @Synchronized fun unregisterIncomingVideoPacketHandler(token: Long) {
        if (incomingVideoHandlerToken == token) incomingVideoHandler = null
    }

    @Synchronized fun addWithLatestVideoConfig(session: SecurePeerSession) {
        sessions.add(session)
        // Keep registration and config replay ordered with VIDEO_CONFIG / VIDEO_STOP broadcasts.
        videoConfig?.let { session.send(JSONObject(it.toString())) }
    }
    // CopyOnWriteArraySet is thread-safe; remove without acquiring the registry monitor.
    // A send() can fail while a synchronized broadcast is in progress, and close() calls
    // remove(). Keeping the removal itself lock-free avoids registry/session lock inversion.
    // The follow-up check is synchronized with addWithLatestVideoConfig so a newly-added
    // session cannot be followed by a stale synthetic VIDEO_STOP from the previous session.
    fun remove(session: SecurePeerSession) {
        if (sessions.remove(session)) {
            incomingCleanup.execute { clearIncomingStreamIfNoSessions() }
        }
    }

    @Synchronized private fun clearIncomingStreamIfNoSessions() {
        if (sessions.isNotEmpty() || incomingVideoConfig == null) return
        incomingVideoConfig = null
        incomingVideoHandler?.invoke(JSONObject().put("type", "VIDEO_STOP"))
    }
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
    fun dispatch(session: SecurePeerSession, packet: JSONObject) {
        val handler = synchronized(this) {
            // A reader may have decoded a packet just as close() removed its session.
            // Do not let that late packet repopulate the cache after disconnect cleanup.
            if (!sessions.contains(session)) return
            when (packet.optString("type")) {
                "VIDEO_CONFIG" -> incomingVideoConfig = JSONObject(packet.toString())
                "VIDEO_STOP" -> incomingVideoConfig = null
            }
            if (packet.optString("type").startsWith("VIDEO_")) incomingVideoHandler else null
        }
        handler?.invoke(packet)
    }
    fun activeSessionCount(): Int = sessions.size
}
