package com.examtranslator.demo

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteOrder

/**
 * v0.8 — records the exam audio of one admin session while it is being translated.
 *
 * The capture thread passes every PCM block (16-bit mono, the same audio Vosk hears) to [write].
 * Audio is encoded to AAC (32 kbps, ~14 MB per hour) and cut into parts of [segmentSeconds]
 * (default 5 min). A finished part is renamed to  s<sessionId>_<startEpochMs>_<durationMs>.m4a
 * in [dir]; [SessionUploader] uploads it to the admin panel and deletes it after the server confirms.
 *
 * If the encoder fails, recording stops for this session but translation keeps running.
 * Not thread-safe: call everything from the capture thread.
 */
class SessionRecorder(
    private val dir: File,
    private val sessionId: Long,
    private val sampleRate: Int,
    private val segmentSeconds: Int = 300,
    /** v0.20: (start epoch ms, duration ms) of every part that was saved -> TranslatedTrack cuts at the same moments. */
    private val onPart: ((Long, Long) -> Unit)? = null,
    private val onPartReady: () -> Unit
) {
    private var writer: AacFileWriter? = null
    private var partFile: File? = null
    private var partStartMs = 0L
    private var partSamples = 0L

    @Volatile var failed = false
        private set

    fun write(pcm: ShortArray, n: Int) {
        if (failed || n <= 0) return
        try {
            if (writer == null) openPart()
            writer!!.write(pcm, n)
            partSamples += n
            if (partSamples >= segmentSeconds.toLong() * sampleRate) closePart()
        } catch (e: Exception) {
            Log.e(TAG, "recording failed", e)
            failed = true
            try { writer?.finish() } catch (_: Exception) { }
            writer = null
            partFile?.delete()
            partFile = null
        }
    }

    /** Call when the session stops: closes the last part so it can be uploaded. */
    fun finish() {
        try { closePart() } catch (e: Exception) { Log.e(TAG, "finish failed", e) }
    }

    private fun openPart() {
        dir.mkdirs()
        partStartMs = System.currentTimeMillis()
        val f = File(dir, "s${sessionId}_$partStartMs.m4a.rec")
        partFile = f
        partSamples = 0
        writer = AacFileWriter(f, sampleRate, BIT_RATE)
    }

    private fun closePart() {
        val w = writer ?: return
        val f = partFile ?: return
        writer = null
        partFile = null
        val durationMs = partSamples * 1000 / sampleRate
        if (w.finish() && f.length() > 0) {
            val done = File(dir, "s${sessionId}_${partStartMs}_$durationMs.m4a")
            if (f.renameTo(done)) {
                try { onPart?.invoke(partStartMs, durationMs) } catch (e: Exception) { Log.e(TAG, "onPart failed", e) }
                onPartReady()
            } else f.delete()
        } else {
            f.delete()
        }
    }

    companion object {
        private const val TAG = "SessionRecorder"
        private const val BIT_RATE = 32_000
    }
}

/** Encodes 16-bit mono PCM to AAC-LC inside an .m4a (MP4) file with MediaCodec + MediaMuxer. */
internal class AacFileWriter(private val file: File, private val sampleRate: Int, bitRate: Int) {

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private lateinit var muxer: MediaMuxer
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var muxing = false
    private var samplesIn = 0L

    init {
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private fun ptsUs() = samplesIn * 1_000_000L / sampleRate

    fun write(pcm: ShortArray, n: Int) {
        var off = 0
        var waits = 0
        while (off < n) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) {
                drain(false)
                if (++waits > 200) throw IllegalStateException("AAC encoder is not accepting input")
                continue
            }
            val buf = codec.getInputBuffer(idx) ?: throw IllegalStateException("No input buffer")
            buf.clear()
            val count = minOf(n - off, buf.capacity() / 2)
            buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, off, count)
            codec.queueInputBuffer(idx, 0, count * 2, ptsUs(), 0)
            samplesIn += count
            off += count
            drain(false)
        }
    }

    private fun drain(endOfStream: Boolean) {
        var waits = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++waits > 100) return
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxing) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxing = true
                    }
                }
                idx >= 0 -> {
                    val out = codec.getOutputBuffer(idx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && info.size > 0 && muxing && out != null) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        muxer.writeSampleData(track, out, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
                // other negative codes (e.g. deprecated OUTPUT_BUFFERS_CHANGED): just loop again
            }
        }
    }

    /** Flushes the encoder and closes the file. Returns true if the file contains audio. */
    fun finish(): Boolean {
        var ok = false
        try {
            val idx = codec.dequeueInputBuffer(50_000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, ptsUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } catch (_: Exception) { }
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
        try { if (muxing) { muxer.stop(); ok = true } } catch (_: Exception) { }
        try { muxer.release() } catch (_: Exception) { }
        if (!ok) file.delete()
        return ok
    }
}
