package com.phonebridge.android

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Surface-input H.264 encoder that exposes codec config and encoded access units. */
class H264ScreenEncoder(
    private val width: Int,
    private val height: Int,
    private val bitRate: Int = 2_500_000,
    private val frameRate: Int = 24,
    private val onEncodedFrame: (ByteArray, Long, Int) -> Unit,
    private val onOutputFormat: (MediaFormat) -> Unit = {},
    private val onFailure: (String) -> Unit = {}
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val releasedCodecs = Collections.newSetFromMap(WeakHashMap<MediaCodec, Boolean>())
    private val inputSurfaceReleased = AtomicBoolean(false)
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var outputThread: Thread? = null
    lateinit var inputSurface: Surface
        private set

    @Synchronized
    fun start() {
        check(!running.get()) { "Encoder already started" }
        check(outputThread?.isAlive != true) { "Previous encoder session is still stopping" }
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
        inputSurfaceReleased.set(false)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            running.set(true)
            outputThread = Thread({ drain(encoder) }, "PhoneBridge-H264-encoder").also { it.start() }
        } catch (failure: Exception) {
            running.set(false)
            releaseInputSurface()
            releaseCodec(encoder)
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
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onOutputFormat(encoder.outputFormat)
                    index >= 0 -> {
                        val buffer = encoder.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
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
        } finally {
            running.set(false)
            // The drain thread owns codec teardown. If close() times out while a
            // callback is still running, this prevents releasing MediaCodec
            // underneath that callback or a subsequent releaseOutputBuffer().
            releaseCodec(encoder)
            if (outputThread === Thread.currentThread()) outputThread = null
        }
    }

    @Synchronized
    override fun close() {
        running.set(false)
        releaseInputSurface()
        val worker = outputThread
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(500) }
        }
        // If the worker has exited, it has already released the codec in its
        // finally block. If it is still active, it will release it on exit.
        if (worker == null || !worker.isAlive) {
            codec?.let(::releaseCodec)
            outputThread = null
        }
    }

    private fun releaseInputSurface() {
        if (inputSurfaceReleased.compareAndSet(false, true) && this::inputSurface.isInitialized) {
            runCatching { inputSurface.release() }
        }
    }

    private fun releaseCodec(encoder: MediaCodec) {
        synchronized(releasedCodecs) {
            if (!releasedCodecs.add(encoder)) return
        }
        runCatching { encoder.stop() }
        runCatching { encoder.release() }
        if (codec === encoder) codec = null
    }

    private object MediaCodecInfoCompat {
        const val COLOR_FORMAT_SURFACE = 0x7F000789
        const val BITRATE_MODE_VBR = 1
    }
}
