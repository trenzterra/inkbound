package com.onyxnotes.transcriber

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A file the app downloads once and then uses offline. Every download is checked by SHA-256. */
data class ModelFile(val file: String, val url: String, val bytes: Long, val sha256: String) {
    val approxMb get() = ((bytes + 500_000) / 1_000_000).toInt()
}

/** The English speech models you can choose from (the same ones OnyxNotes offers). */
enum class SpeechModel(val label: String, val description: String, val model: ModelFile) {
    FAST("Fast", "Quickest, but makes the most mistakes.",
        whisper("ggml-tiny.en.bin", 77_704_715, "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f")),
    STANDARD("Standard", "Good accuracy at a reasonable speed.",
        whisper("ggml-base.en.bin", 147_964_211, "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002")),
    ACCURATE("Most accurate", "Fewest mistakes, best with accents and meetings, but about three times slower than Standard.",
        whisper("ggml-small.en-q5_1.bin", 190_098_681, "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30")),
    ;
}

private fun whisper(file: String, bytes: Long, sha: String) =
    ModelFile(file, "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$file", bytes, sha)

/** The two small models that tell speakers apart (about 36 MB together). */
object SpeakerModels {
    /** pyannote segmentation 3.0 (MIT licence): finds who is talking when, in 10-second windows. */
    val SEGMENTATION = ModelFile(
        "speaker-segmentation.onnx",
        "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/9403a6902bb58e3d5ae8c7e77c3422de279db2e0/model.onnx",
        5_992_913, "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079")

    /** 3D-Speaker CAM++ trained on VoxCeleb (English; Apache 2.0): a "voiceprint" for a stretch of speech. */
    val EMBEDDING = ModelFile(
        "speaker-embedding.onnx",
        "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/a8055d6daef723a6a4ecf4de233708575bf4994f/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx",
        29_596_979, "98daf9bcf1c8abf3db374fec4c27a5eda7c58705bb3f180d057b085a72a88bb5")

    val ALL = listOf(SEGMENTATION, EMBEDDING)
}

object Models {
    fun dir(c: Context) = File(c.filesDir, "models").apply { mkdirs() }
    fun file(c: Context, m: ModelFile) = File(dir(c), m.file)
    fun isInstalled(c: Context, m: ModelFile) = file(c, m).let { it.exists() && it.length() == m.bytes }

    /** Removes downloaded speech models other than [keep] (speaker models are kept). */
    fun deleteOtherSpeechModels(c: Context, keep: SpeechModel) {
        for (m in SpeechModel.entries) if (m != keep) {
            file(c, m.model).delete(); File(file(c, m.model).path + ".part").delete()
        }
    }

    fun installedBytes(c: Context): Long = dir(c).listFiles()?.sumOf { it.length() } ?: 0

    /**
     * Downloads [m] if it isn't there yet, continuing an interrupted download. [progress] gets
     * bytes so far and the total; [cancelled] is checked as it goes.
     */
    fun download(c: Context, m: ModelFile, progress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val dest = file(c, m)
        if (isInstalled(c, m)) return
        val part = File(dest.path + ".part")
        var url = URL(m.url)
        var have = part.length()
        var redirects = 0
        if (have == m.bytes) { // downloaded before but not yet checked
            if (sha256(part) == m.sha256 && part.renameTo(dest)) return
            part.delete(); have = 0
        }
        if (have > m.bytes) { part.delete(); have = 0 }
        while (true) {
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20_000; conn.readTimeout = 30_000
            if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
            try {
                val code = try { conn.responseCode } catch (e: IOException) { throw explain(e, url) }
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw IOException("The download was redirected nowhere")
                    url = URL(url, loc)
                    if (++redirects > 8) throw IOException("Too many redirects")
                    continue
                }
                if (code == 416) { have = 0; part.delete(); continue } // our partial file is bad: start over
                if (code != 200 && code != 206) throw IOException("A model couldn't be downloaded (the server said $code)")
                val append = code == 206
                if (!append) have = 0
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
                                if (have - last > 1_000_000) { progress(have, m.bytes); last = have }
                            }
                        }
                    }
                } catch (e: IOException) { throw explain(e, url) }
                if (have < m.bytes) throw IOException("The download was cut short; it will continue next time")
                // Check the fingerprint, so a damaged or wrong file is never used.
                if (have != m.bytes || sha256(part) != m.sha256) {
                    part.delete(); throw IOException("A downloaded model was damaged; please try again")
                }
                if (!part.renameTo(dest)) throw IOException("Couldn't save a downloaded model")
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

    /** Turns low-level network errors into something a person can act on. */
    private fun explain(e: IOException, url: URL): IOException = when (e) {
        is java.net.UnknownHostException -> IOException("Can't reach ${url.host}. The phone seems to be offline, or something " +
            "(Private DNS, an ad blocker, a VPN or a Wi-Fi login page) is blocking it.", e)
        is java.net.ConnectException -> IOException("Can't connect to ${url.host}. Check the internet connection and try again.", e)
        is java.net.SocketTimeoutException -> IOException("${url.host} took too long to answer; try again.", e)
        is javax.net.ssl.SSLException -> IOException("A secure connection to ${url.host} couldn't be made. If this Wi-Fi " +
            "needs a login page, open the browser and sign in first.", e)
        else -> e
    }
}
