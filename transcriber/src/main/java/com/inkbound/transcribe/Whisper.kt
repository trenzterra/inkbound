package com.inkbound.transcribe

// Adapted from Inkbound (app/src/main/java/com/inkbound/transcribe/Whisper.kt). The package and
// class name must stay as they are: the native library (app/src/main/cpp/whisper_jni.cpp) binds to them.

import android.content.Context
import java.io.Closeable
import java.io.File

/**
 * On-device speech recognition with Whisper (whisper.cpp). Nothing leaves the phone: the only
 * network use is downloading the models the first time.
 */
class Whisper private constructor(private var handle: Long) : Closeable {

    /** Gets told how far the engine is (0–100) and asked whether to stop. */
    interface Listener {
        fun onProgress(percent: Int)
        fun isCancelled(): Boolean
    }

    /** Transcribes 16 kHz mono [samples]; times in the result start at [offsetMs]. Null if cancelled. */
    fun transcribe(samples: FloatArray, offsetMs: Long, prompt: String?, listener: Listener): List<TranscriptLine>? {
        check(handle != 0L)
        val raw = nativeTranscribe(handle, samples, threads(), prompt, listener) ?: return null
        return Transcript.parseEngineOutput(String(raw, Charsets.UTF_8), offsetMs)
    }

    override fun close() { if (handle != 0L) nativeFree(handle); handle = 0 }

    companion object {
        const val SAMPLE_RATE = 16_000

        @Volatile private var loaded = false

        /** Loads the engine, picking the build that suits this phone's processor. */
        private fun loadLibrary(c: Context) = synchronized(this) {
            if (loaded) return
            System.loadLibrary("inkboundwhisper")
            nativeLoadBackends(c.applicationInfo.nativeLibraryDir)
            loaded = true
        }

        fun open(c: Context, model: File): Whisper {
            loadLibrary(c)
            val h = nativeInit(model.path)
            if (h == 0L) {
                model.delete() // most likely a damaged download: fetch it again next time
                throw IllegalStateException("The speech model couldn't be loaded. It will be downloaded again.")
            }
            return Whisper(h)
        }

        /**
         * Threads to use: the number of fast cores (phones also have slow ones that would hold the
         * others back), between 2 and 4.
         */
        fun threads(): Int {
            val freqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
                runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
            }
            val fast = if (freqs.isEmpty()) Runtime.getRuntime().availableProcessors() / 2
                       else freqs.count { it >= freqs.max() * 0.7 }
            return fast.coerceIn(2, 4)
        }

        @JvmStatic private external fun nativeLoadBackends(dir: String)
        @JvmStatic private external fun nativeInit(path: String): Long
        @JvmStatic private external fun nativeFree(handle: Long)
        @JvmStatic private external fun nativeTranscribe(handle: Long, samples: FloatArray, threads: Int, prompt: String?, listener: Listener): ByteArray?
    }
}
