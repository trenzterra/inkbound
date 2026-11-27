package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.PcmSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16 kHz audio from an array, handed out in pieces of at most [maxRead]. */
class ArraySource(private val a: FloatArray, private val startSample: Int = 0, private val maxRead: Int = 7_777) : PcmSource {
    private var pos = startSample
    var closed = false
    override val positionMs get() = pos * 1000L / 16_000
    override fun read(dst: FloatArray, off: Int, len: Int): Int {
        if (pos >= a.size) return -1
        val n = minOf(len, maxRead, a.size - pos)
        System.arraycopy(a, pos, dst, off, n); pos += n
        return n
    }
    override fun close() { closed = true }
}

object TestAudio {
    fun floats(f: File): FloatArray {
        val bb = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(bb.remaining()).also { bb.get(it) }
    }

    fun resource(name: String): FloatArray = floats(File(javaClass.classLoader!!.getResource(name).toURI()))

    /** A 16-bit PCM mono WAV file. */
    fun wav(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        while (p + 8 <= b.limit()) {
            val id = String(ByteArray(4) { b.get(p + it) }, Charsets.US_ASCII); val size = b.getInt(p + 4)
            if (id == "data") return FloatArray(size / 2) { b.getShort(p + 8 + it * 2) / 32768f }
            p += 8 + size
        }
        error("no data chunk")
    }
}
