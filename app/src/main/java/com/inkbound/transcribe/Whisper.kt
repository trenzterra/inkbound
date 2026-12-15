package com.inkbound.transcribe

import android.content.Context
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** The English speech models you can choose from. They're downloaded once, then used offline. */
enum class SpeechModel(val label: String, val file: String, val bytes: Long, val sha256: String, val description: String) {
    STANDARD("Standard", "ggml-base.en.bin", 147_964_211, "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002",
        "Good accuracy at a reasonable speed. Recommended."),
    FAST("Fast", "ggml-tiny.en.bin", 77_704_715, "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f",
        "About twice as fast as Standard, but makes more mistakes."),
    ACCURATE("Most accurate", "ggml-small.en-q5_1.bin", 190_098_681, "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30",
        "Fewest mistakes, but roughly three times slower than Standard."),
    ;

    val approxMb get() = ((bytes + 500_000) / 1_000_000).toInt()

    val url get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$file"
}

/**
 * On-device speech recognition with Whisper (whisper.cpp). Nothing leaves the device: the only
 * network use is downloading the speech model the first time.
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
        private const val PREFS = "transcription"

        @Volatile private var loaded = false

        /** Loads the engine, picking the build that suits this device's processor. */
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

        fun systemInfo(c: Context): String = runCatching { loadLibrary(c); nativeSystemInfo() }.getOrElse { it.message ?: "?" }

        /**
         * Threads to use: the number of fast cores (big.LITTLE chips also have slow ones that
         * would hold the others back), between 2 and 4.
         */
        fun threads(): Int {
            val freqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
                runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
            }
            val fast = if (freqs.isEmpty()) Runtime.getRuntime().availableProcessors() / 2
                       else freqs.count { it >= freqs.max() * 0.7 }
            return fast.coerceIn(2, 4)
        }

        // ---------------------------------------------------------------- models

        fun modelDir(c: Context) = File(c.filesDir, "speech").apply { mkdirs() }
        fun modelFile(c: Context, m: SpeechModel) = File(modelDir(c), m.file)
        fun isInstalled(c: Context, m: SpeechModel) = modelFile(c, m).let { it.exists() && it.length() == m.bytes }

        private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        /** The chosen model, or null if you haven't chosen one yet. */
        fun chosenModel(c: Context): SpeechModel? = prefs(c).getString("model", null)?.let { n -> SpeechModel.entries.firstOrNull { it.name == n } }
        fun setChosenModel(c: Context, m: SpeechModel) = prefs(c).edit().putString("model", m.name).apply()

        /** Removes downloaded models other than [keep] (to free space). */
        fun deleteOtherModels(c: Context, keep: SpeechModel?) {
            modelDir(c).listFiles()?.forEach { f -> if (keep == null || (f.name != keep.file && f.name != keep.file + ".part")) f.delete() }
        }

        fun installedBytes(c: Context): Long = modelDir(c).listFiles()?.sumOf { it.length() } ?: 0

        /**
         * Downloads [m] (resuming a download that was interrupted). [progress] gets bytes so far
         * and the total; [cancelled] is checked as it goes.
         */
        fun download(c: Context, m: SpeechModel, progress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
            val dest = modelFile(c, m)
            if (isInstalled(c, m)) return
            val part = File(dest.path + ".part")
            var url = URL(m.url)
            var have = part.length()
            var redirects = 0
            if (have == m.bytes) { // downloaded before but not yet checked
                if (looksLikeModel(part) && sha256(part) == m.sha256 && part.renameTo(dest)) return
                part.delete(); have = 0
            }
            while (true) {
                val conn = url.openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000; conn.readTimeout = 30_000
                if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
                try {
                    val code = try { conn.responseCode } catch (e: java.io.IOException) { throw com.inkbound.cloud.Http.explain(e, url.toString()) }
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location") ?: throw java.io.IOException("Download redirected nowhere")
                        url = URL(url, loc)
                        if (++redirects > 8) throw java.io.IOException("Too many redirects")
                        continue
                    }
                    if (code == 416) { have = 0; part.delete(); continue } // our partial file is bad: start over
                    if (code != 200 && code != 206) throw java.io.IOException("The speech model couldn't be downloaded (server said $code)")
                    val append = code == 206
                    if (!append) have = 0
                    val total = m.bytes
                    try {
                        conn.inputStream.use { input ->
                            java.io.FileOutputStream(part, append).use { out ->
                                val buf = ByteArray(256 * 1024)
                                var last = 0L
                                while (true) {
                                    if (cancelled()) throw InterruptedException("cancelled")
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n); have += n
                                    if (have - last > 1_000_000) { progress(have, total); last = have }
                                }
                            }
                        }
                    } catch (e: java.io.IOException) { throw com.inkbound.cloud.Http.explain(e, url.toString()) }
                    if (have < total) throw java.io.IOException("The download was cut short; it will continue next time")
                    // Check the fingerprint, so a damaged or wrong file is never used.
                    if (have != total || !looksLikeModel(part) || sha256(part) != m.sha256) {
                        part.delete(); throw java.io.IOException("The downloaded speech model was damaged; please try again")
                    }
                    if (!part.renameTo(dest)) throw java.io.IOException("Couldn't save the speech model")
                    return
                } finally {
                    conn.disconnect()
                }
            }
        }

        fun sha256(f: File): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            f.inputStream().use { val b = ByteArray(1 shl 20); while (true) { val n = it.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** whisper.cpp model files start with the bytes "lmgg" (the "ggml" magic number). */
        fun looksLikeModel(f: File): Boolean = runCatching {
            f.inputStream().use { val b = ByteArray(4); it.read(b) == 4 && String(b, Charsets.US_ASCII) == "lmgg" }
        }.getOrDefault(false)

        @JvmStatic private external fun nativeLoadBackends(dir: String)
        @JvmStatic private external fun nativeSystemInfo(): String
        @JvmStatic private external fun nativeInit(path: String): Long
        @JvmStatic private external fun nativeFree(handle: Long)
        @JvmStatic private external fun nativeTranscribe(handle: Long, samples: FloatArray, threads: Int, prompt: String?, listener: Listener): ByteArray?
    }
}
