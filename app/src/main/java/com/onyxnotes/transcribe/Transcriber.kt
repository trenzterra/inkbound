package com.onyxnotes.transcribe

import com.onyxnotes.audio.Recording

/** Something that turns 16 kHz audio into transcript lines (Whisper, or a stand-in in tests). */
fun interface SpeechEngine {
    /** Null if cancelled. */
    fun transcribe(samples: FloatArray, offsetMs: Long, prompt: String?, listener: Whisper.Listener): List<TranscriptLine>?
}

/**
 * Transcribes a clip piece by piece ([Chunking.CHUNK_SECONDS] at a time, cut at a quiet moment
 * so words aren't split), saving after every piece so it can continue where it stopped.
 */
object Transcriber {

    /** What a transcription run ended with. */
    enum class Outcome { DONE, CANCELLED }

    /**
     * @param open opens the clip's audio at a position (ms).
     * @param save stores the lines so far, how far it got, and whether it's finished.
     * @param progress overall percentage (0–100) of the clip.
     */
    fun run(
        rec: Recording,
        engine: SpeechEngine,
        open: (startMs: Long) -> PcmSource,
        save: (lines: List<TranscriptLine>, uptoMs: Long, done: Boolean) -> Unit,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
    ): Outcome {
        val lines = ArrayList(if (rec.transcriptPartial) rec.transcript!! else emptyList())
        val start = if (rec.transcriptPartial) rec.transcriptUptoMs else 0L
        val rate = Whisper.SAMPLE_RATE
        val max = Chunking.CHUNK_SECONDS * rate
        val buf = FloatArray(max)
        open(start).use { src ->
            var len = 0
            var bufStartMs = start
            var ended = false
            while (true) {
                // Fill the buffer.
                while (len < max && !ended) {
                    if (cancelled()) return Outcome.CANCELLED
                    val n = src.read(buf, len, max - len)
                    if (n < 0) ended = true else len += n
                }
                if (len == 0) { save(lines.toList(), bufStartMs, true); break } // nothing (more) to hear
                val cut = if (ended) len else Chunking.cutPoint(buf, len, rate)
                val pieceMs = cut * 1000L / rate
                if (!Chunking.isSilent(buf, cut)) {
                    val piece = if (cut == buf.size) buf else buf.copyOf(cut)
                    val total = rec.durationMs.coerceAtLeast(bufStartMs + pieceMs)
                    val got = engine.transcribe(piece, bufStartMs, Transcript.tail(lines).ifEmpty { null }, object : Whisper.Listener {
                        override fun onProgress(percent: Int) = progress(((bufStartMs + pieceMs * percent / 100) * 100 / total).toInt().coerceIn(0, 99))
                        override fun isCancelled() = cancelled()
                    }) ?: return Outcome.CANCELLED
                    // Keep times inside this piece (the engine can run a little past the end).
                    lines += got.map { it.copy(endMs = it.endMs.coerceAtMost(bufStartMs + pieceMs).coerceAtLeast(it.startMs)) }
                }
                bufStartMs += pieceMs
                // Keep what's after the cut for the next piece.
                System.arraycopy(buf, cut, buf, 0, len - cut)
                len -= cut
                val finished = ended && len == 0
                save(lines.toList(), bufStartMs, finished)
                if (!finished) progress((bufStartMs * 100 / rec.durationMs.coerceAtLeast(1)).toInt().coerceIn(0, 99))
                if (finished) break
            }
        }
        progress(100)
        return Outcome.DONE
    }
}
