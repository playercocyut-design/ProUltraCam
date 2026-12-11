package com.livecam.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Encoder H.264 yang berjalan terus-menerus dari Surface kamera dan menyimpan
 * ~4,8 detik terakhir (ring buffer). Saat shutter, klip 3 detik dipotong dari
 * buffer: sekitar 1,5 detik SEBELUM dan 1,5 detik SESUDAH shutter.
 */
class LiveEncoder(
    private val width: Int,
    private val height: Int,
    private val rotationHint: Int
) {
    private class Sample(val pts: Long, val flags: Int, val data: ByteArray)

    companion object {
        private const val TAG = "LiveEncoder"
        private const val RETAIN_US = 4_800_000L
        const val CLIP_US = 3_000_000L
        const val POST_US = 2_200_000L          // tunggu data sampai shutter + 2,2 dtk
        private const val PRE_TARGET_US = 1_500_000L
        private const val PRE_MIN_US = 500_000L
        private const val PRE_MAX_US = 1_750_000L
    }

    private val lock = Any()
    private val samples = ArrayList<Sample>()
    private var codec: MediaCodec? = null
    private var worker: Thread? = null

    lateinit var inputSurface: Surface
        private set

    @Volatile
    private var outFormat: MediaFormat? = null

    @Volatile
    private var running = false

    @Volatile
    var latestPts = 0L
        private set

    fun start() {
        val c = try {
            createCodec(0.5f)
        } catch (e: Exception) {
            Log.w(TAG, "I-frame 0,5 dtk ditolak, pakai 1 dtk", e)
            createCodec(1f)
        }
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
        running = true
        worker = Thread({ drain(c) }, "livecam-encoder").also { it.start() }
    }

    private fun createCodec(intervalSec: Float): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        if (intervalSec >= 1f) {
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, intervalSec.toInt())
        } else {
            format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, intervalSec)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val idx = c.dequeueOutputBuffer(info, 20_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFormat = c.outputFormat
                } else if (idx >= 0) {
                    val buf = c.getOutputBuffer(idx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (buf != null && info.size > 0 && !isConfig) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        synchronized(lock) {
                            samples.add(Sample(info.presentationTimeUs, info.flags, data))
                            latestPts = info.presentationTimeUs
                            val minPts = latestPts - RETAIN_US
                            while (samples.size > 1 && samples[0].pts < minPts) {
                                samples.removeAt(0)
                            }
                        }
                    }
                    c.releaseOutputBuffer(idx, false)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Drain berhenti", e)
        }
    }

    /**
     * Memotong klip 3 detik di sekitar [shutterPts] dan menulisnya ke [out] (MP4).
     * Mengembalikan posisi frame foto di dalam klip (mikrodetik), atau null bila gagal.
     */
    fun buildClip(shutterPts: Long, out: File): Long? {
        val snapshot: List<Sample>
        synchronized(lock) { snapshot = ArrayList(samples) }
        val fmt = outFormat ?: return null

        val keyIdx = snapshot.indices.filter {
            (snapshot[it].flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        }
        if (keyIdx.isEmpty()) return null

        val target = shutterPts - PRE_TARGET_US
        val preferred = keyIdx.filter {
            snapshot[it].pts >= shutterPts - PRE_MAX_US && snapshot[it].pts <= shutterPts - PRE_MIN_US
        }
        val pool = if (preferred.isNotEmpty()) preferred else keyIdx
        val startIdx = pool.minByOrNull { abs(snapshot[it].pts - target) } ?: return null

        val startPts = snapshot[startIdx].pts
        val endPts = startPts + CLIP_US

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            muxer.setOrientationHint(rotationHint)
            val track = muxer.addTrack(fmt)
            muxer.start()
            started = true
            val bi = MediaCodec.BufferInfo()
            for (i in startIdx until snapshot.size) {
                val s = snapshot[i]
                if (s.pts >= endPts) break
                bi.set(0, s.data.size, s.pts - startPts, s.flags)
                muxer.writeSampleData(track, ByteBuffer.wrap(s.data), bi)
            }
        } finally {
            try {
                if (started) muxer.stop()
            } catch (e: Exception) {
                Log.e(TAG, "muxer.stop gagal", e)
            }
            muxer.release()
        }
        return (shutterPts - startPts).coerceAtLeast(0L)
    }

    fun stop() {
        running = false
        try { worker?.join(500) } catch (e: Exception) { }
        try { codec?.stop() } catch (e: Exception) { }
        try { codec?.release() } catch (e: Exception) { }
        try { inputSurface.release() } catch (e: Exception) { }
        codec = null
        worker = null
        synchronized(lock) { samples.clear() }
    }
}
