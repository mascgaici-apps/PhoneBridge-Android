package com.phonebridge.android

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Surface-input H.264 encoder. Encoded access units are delivered to a callback;
 * network framing/transport is deliberately owned by the peer-session layer.
 */
class H264ScreenEncoder(
    private val width: Int,
    private val height: Int,
    private val bitRate: Int = 2_500_000,
    private val frameRate: Int = 24,
    private val onEncodedFrame: (ByteArray, Long, Int) -> Unit,
    private val onFailure: (String) -> Unit = {}
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    lateinit var inputSurface: Surface
        private set

    fun start() {
        check(!running.get()) { "Encoder already started" }
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfoCompat.COLOR_FORMAT_SURFACE)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfoCompat.BITRATE_MODE_VBR)
            }
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            running.set(true)
            outputThread = Thread({ drain(encoder) }, "PhoneBridge-H264-encoder").also { it.start() }
        } catch (failure: Exception) {
            runCatching { encoder.stop() }
            encoder.release()
            throw failure
        }
    }

    private fun drain(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val index = encoder.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // Codec-specific data is available from outputFormat and
                        // will be included by the transport handshake in the next stage.
                    }
                    index >= 0 -> {
                        val buffer = encoder.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buffer.get(bytes)
                            onEncodedFrame(bytes, info.presentationTimeUs, info.flags)
                        }
                        encoder.releaseOutputBuffer(index, false)
                    }
                }
            }
        } catch (failure: Exception) {
            if (running.get()) onFailure(failure.localizedMessage ?: "H.264 encoder stopped")
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { outputThread?.join(500) }
        outputThread = null
        runCatching { inputSurface.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    private object MediaCodecInfoCompat {
        const val COLOR_FORMAT_SURFACE = 0x7F000789
        const val BITRATE_MODE_VBR = 1
    }
}
