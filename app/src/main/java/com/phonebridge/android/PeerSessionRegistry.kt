package com.phonebridge.android

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local bridge between the capture pipeline and authenticated peer sessions. */
object PeerSessionRegistry {
    private val sessions = CopyOnWriteArraySet<SecurePeerSession>()
    @Volatile var onIncomingVideoPacket: ((JSONObject) -> Unit)? = null

    fun add(session: SecurePeerSession) { sessions.add(session) }
    fun remove(session: SecurePeerSession) { sessions.remove(session) }
    fun broadcast(packet: JSONObject) {
        sessions.toList().forEach { it.send(packet) }
    }
    fun dispatch(packet: JSONObject) {
        if (packet.optString("type").startsWith("VIDEO_")) onIncomingVideoPacket?.invoke(packet)
    }
    fun activeSessionCount(): Int = sessions.size
}
