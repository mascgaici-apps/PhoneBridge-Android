package com.phonebridge.android

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/** Decodes H.264 access units received from an authenticated PhoneBridge peer. */
class H264ScreenDecoder(private val surface: Surface) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0

    private companion object {
        const val MAX_DECODE_PIXELS = 16_777_216L
        const val MAX_CODEC_CONFIG_BYTES = 512 * 1024
        const val MAX_ACCESS_UNIT_BYTES = 8 * 1024 * 1024
    }

    @Synchronized
    fun configure(videoWidth: Int, videoHeight: Int, csd0: ByteArray?, csd1: ByteArray?) {
        require(videoWidth in 2..4096 && videoHeight in 2..4096 &&
            videoWidth.toLong() * videoHeight.toLong() <= MAX_DECODE_PIXELS) {
            "Unsupported or unsafe H.264 frame dimensions"
        }
        require(csd0 == null || csd0.size <= MAX_CODEC_CONFIG_BYTES)
        require(csd1 == null || csd1.size <= MAX_CODEC_CONFIG_BYTES)
        stopCodec()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight)
        if (csd0 != null) format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd0))
        if (csd1 != null) format.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(csd1))
        val candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            candidate.configure(format, surface, null, 0)
            candidate.start()
            codec = candidate
            width = videoWidth
            height = videoHeight
            running.set(true)
        } catch (failure: Throwable) {
            // Keep a partially configured codec from leaking when configure/start fails.
            runCatching { candidate.stop() }
            runCatching { candidate.release() }
            codec = null
            width = 0
            height = 0
            running.set(false)
            throw failure
        }
    }

    @Synchronized
    fun queueAccessUnit(data: ByteArray, presentationTimeUs: Long, flags: Int) {
        val activeCodec = codec ?: return
        if (!running.get()) return
        require(data.isNotEmpty() && data.size <= MAX_ACCESS_UNIT_BYTES) {
            "Unsupported or oversized H.264 access unit"
        }
        try {
            val inputIndex = activeCodec.dequeueInputBuffer(10_000)
            if (inputIndex < 0) return
            val input = activeCodec.getInputBuffer(inputIndex)
            if (input == null) {
                runCatching { activeCodec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0) }
                return
            }
            input.clear()
            if (data.size > input.remaining()) {
                // Return the dequeued slot even when an access unit is oversized.
                activeCodec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0)
                return
            }
            input.put(data)
            activeCodec.queueInputBuffer(inputIndex, 0, data.size, presentationTimeUs, flags)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outputIndex = activeCodec.dequeueOutputBuffer(info, 0)
                if (outputIndex < 0) break
                activeCodec.releaseOutputBuffer(outputIndex, true)
            }
        } catch (failure: Exception) {
            // A codec that throws during buffer I/O is no longer safe to reuse.
            stopCodec()
            throw failure
        }
    }

    @Synchronized
    private fun stopCodec() {
        running.set(false)
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    override fun close() = stopCodec()
}
