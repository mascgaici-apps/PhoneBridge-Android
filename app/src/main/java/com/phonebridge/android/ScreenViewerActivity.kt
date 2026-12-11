package com.phonebridge.android

import android.app.Activity
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.TextView
import android.widget.LinearLayout
import android.graphics.Color
import android.util.Base64
import org.json.JSONObject
import java.util.concurrent.Executors

/** Full-screen receiver view for an authenticated remote H.264 stream. */
class ScreenViewerActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var status: TextView
    private lateinit var surfaceView: SurfaceView
    private var decoder: H264ScreenDecoder? = null
    private val worker = Executors.newSingleThreadExecutor()
    private var configured = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        status = TextView(this).apply { text = "等待已配对设备发送画面…"; setTextColor(Color.WHITE); textSize = 16f; setPadding(20, 18, 20, 18) }
        surfaceView = SurfaceView(this).apply { holder.addCallback(this@ScreenViewerActivity) }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        root.addView(surfaceView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        decoder = H264ScreenDecoder(holder.surface)
        PeerSessionRegistry.onIncomingVideoPacket = { packet -> worker.execute { handlePacket(packet) } }
        status.text = "接收窗口已就绪；等待视频流配置…"
    }

    private fun handlePacket(packet: JSONObject) {
        try {
            when (packet.optString("type")) {
                "VIDEO_CONFIG" -> {
                    val csd0 = packet.optString("csd0").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) }
                    val csd1 = packet.optString("csd1").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) }
                    decoder?.configure(packet.getInt("width"), packet.getInt("height"), csd0, csd1)
                    configured = true
                    runOnUiThread { status.text = "已连接视频流：${packet.optInt("width")} × ${packet.optInt("height")}" }
                }
                "VIDEO_FRAME" -> {
                    if (!configured) return
                    val bytes = Base64.decode(packet.getString("data"), Base64.NO_WRAP)
                    decoder?.queueAccessUnit(bytes, packet.optLong("pts"), packet.optInt("flags"))
                }
                "VIDEO_STOP" -> {
                    configured = false
                    decoder?.close()
                    runOnUiThread { status.text = "对端已停止屏幕共享。" }
                }
            }
        } catch (error: Exception) {
            runOnUiThread { status.text = "视频解码错误：${error.localizedMessage ?: "未知错误"}" }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        PeerSessionRegistry.onIncomingVideoPacket = null
        configured = false
        decoder?.close()
        decoder = null
    }

    override fun onDestroy() {
        PeerSessionRegistry.onIncomingVideoPacket = null
        worker.shutdownNow()
        decoder?.close()
        super.onDestroy()
    }
}
