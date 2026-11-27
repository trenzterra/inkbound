package com.onyxnotes.transcribe

// Copied from OnyxNotes (app/src/main/java/com/onyxnotes/transcribe/Pcm.kt); keep the two in step.

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.io.File
import java.nio.ByteOrder

/**
 * Turns audio of any rate and channel count into the 16 kHz mono the speech engine expects.
 * A short averaging filter before resampling keeps higher frequencies from folding into speech.
 */
class Resampler(srcRate: Int, dstRate: Int = Whisper.SAMPLE_RATE) {
    private val step = srcRate.toDouble() / dstRate
    private val taps = if (srcRate > dstRate) Math.ceil(step).toInt() else 1
    private val history = FloatArray(taps)
    private var hPos = 0
    private var hSum = 0.0
    private var prev = 0f
    private var started = false
    /** Position of the next output sample, in input samples after `prev`. */
    private var pos = 0.0

    /** Feeds [n] mono samples and appends the resampled ones to [out]. */
    fun push(input: FloatArray, n: Int, out: FloatQueue) {
        for (i in 0 until n) {
            hSum += input[i] - history[hPos]
            history[hPos] = input[i]
            hPos = (hPos + 1) % taps
            val f = (hSum / taps).toFloat()
            if (!started) { started = true; prev = f; continue }
            while (pos < 1.0) { out.add(prev + (f - prev) * pos.toFloat()); pos += step }
            pos -= 1.0
            prev = f
        }
    }
}

/**
 * Decodes an audio file (AAC, MP3, M4A, WAV, OGG, FLAC… whatever the device can decode) to
 * 16 kHz mono, starting at [startMs]. Read it piece by piece with [read], so a long recording
 * never has to fit in memory at once.
 */
class PcmReader(file: File, private val startMs: Long = 0) : PcmSource {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private var inputDone = false
    private var outputDone = false
    private var resampler: Resampler? = null
    private var channels = 1
    private var floatPcm = false
    private val pending = FloatQueue()
    private var mono = FloatArray(4096)
    private var produced = 0L // 16 kHz samples handed out, counted from startMs
    private val info = MediaCodec.BufferInfo()

    /** Total length of the audio as reported by the file, or 0 if unknown. */
    val durationMs: Long

    init {
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IllegalArgumentException("No audio in this file")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0
        if (startMs > 0) extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
    }

    override val positionMs get() = startMs + produced * 1000 / Whisper.SAMPLE_RATE

    override fun read(dst: FloatArray, off: Int, len: Int): Int {
        while (pending.size < len && !outputDone) decodeSome()
        if (pending.size == 0) return -1
        val n = pending.take(dst, off, len)
        produced += n
        return n
    }

    private fun decodeSome() {
        if (!inputDone) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val buf = codec.getInputBuffer(i)!!
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                } else {
                    codec.queueInputBuffer(i, 0, size, extractor.sampleTime, 0); extractor.advance()
                }
            }
        }
        val o = codec.dequeueOutputBuffer(info, 10_000)
        when {
            o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> setFormat(codec.outputFormat)
            o >= 0 -> {
                if (resampler == null) setFormat(codec.outputFormat)
                val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                buf.position(info.offset); buf.limit(info.offset + info.size)
                val frames = info.size / (channels * if (floatPcm) 4 else 2)
                // Skip audio before the requested start (seeking lands on the frame before it).
                val skip = if (startMs > 0 && info.presentationTimeUs < startMs * 1000)
                    ((startMs * 1000 - info.presentationTimeUs) * sampleRate / 1_000_000).toInt().coerceAtMost(frames) else 0
                if (mono.size < frames) mono = FloatArray(frames)
                if (floatPcm) {
                    val fb = buf.asFloatBuffer()
                    for (f in 0 until frames) { var s = 0f; for (ch in 0 until channels) s += fb.get(); mono[f] = s / channels }
                } else {
                    val sb = buf.asShortBuffer()
                    for (f in 0 until frames) { var s = 0f; for (ch in 0 until channels) s += sb.get(); mono[f] = s / (channels * 32768f) }
                }
                if (frames > skip) {
                    System.arraycopy(mono, skip, mono, 0, frames - skip)
                    resampler!!.push(mono, frames - skip, pending)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
    }

    private var sampleRate = Whisper.SAMPLE_RATE
    private fun setFormat(f: MediaFormat) {
        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
        resampler = Resampler(sampleRate)
    }

    override fun close() {
        runCatching { codec.stop() }; runCatching { codec.release() }; runCatching { extractor.release() }
    }
}

/** 16 kHz mono audio, read piece by piece. */
interface PcmSource : Closeable {
    /** Where the next sample returned by [read] is in the clip, in ms. */
    val positionMs: Long
    /** Fills [dst] from [off] with up to [len] samples; returns how many, or -1 at the end. */
    fun read(dst: FloatArray, off: Int, len: Int): Int
}

/** A growable FIFO of floats. */
class FloatQueue {
    private var a = FloatArray(1 shl 16)
    private var head = 0
    var size = 0; private set

    fun add(v: Float) {
        if (head + size == a.size) {
            if (head > a.size / 2) { System.arraycopy(a, head, a, 0, size); head = 0 }
            else a = a.copyOf(a.size * 2)
        }
        a[head + size++] = v
    }

    fun take(dst: FloatArray, off: Int, len: Int): Int {
        val n = minOf(len, size)
        System.arraycopy(a, head, dst, off, n)
        head += n; size -= n
        if (size == 0) head = 0
        return n
    }
}

object Chunking {
    /** How much audio the speech engine gets at a time. */
    const val CHUNK_SECONDS = 300

    /**
     * Where to cut a piece of audio so a word isn't split: the quietest moment in its last
     * [searchSeconds] seconds. Returns a sample index (exclusive end of this piece).
     */
    fun cutPoint(buf: FloatArray, len: Int, rate: Int = Whisper.SAMPLE_RATE, searchSeconds: Int = 20): Int {
        val win = rate * 2 / 5 // 0.4 s
        val from = (len - searchSeconds * rate).coerceAtLeast(len / 2)
        if (len - from < win) return len
        var best = len; var bestE = Double.MAX_VALUE
        var i = from
        while (i + win <= len) {
            var e = 0.0
            for (k in i until i + win) e += buf[k] * buf[k]
            if (e < bestE) { bestE = e; best = i + win / 2 }
            i += win / 4
        }
        return best
    }

    /** True if a piece of audio is (almost) silent, so there's nothing to transcribe. */
    fun isSilent(buf: FloatArray, len: Int): Boolean {
        if (len == 0) return true
        var e = 0.0
        for (k in 0 until len) e += buf[k] * buf[k]
        return Math.sqrt(e / len) < 0.003
    }
}
