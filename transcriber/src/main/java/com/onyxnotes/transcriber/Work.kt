package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.Chunking
import com.onyxnotes.transcribe.PcmSource
import com.onyxnotes.transcribe.Transcript
import com.onyxnotes.transcribe.TranscriptLine
import com.onyxnotes.transcribe.Whisper

/** Something that turns 16 kHz audio into transcript lines (Whisper, or a stand-in in tests). */
fun interface SpeechEngine {
    /** Null if cancelled. */
    fun transcribe(samples: FloatArray, offsetMs: Long, prompt: String?, listener: Whisper.Listener): List<TranscriptLine>?
}

/** The steps of a job, kept apart from Android so they can be tested. */
object Work {
    /**
     * Transcribes [job]'s audio from where it got to, [Chunking.CHUNK_SECONDS] at a time (cut at
     * a quiet moment so words aren't split), handing each step to [save] so it can continue
     * later. Returns false if cancelled.
     */
    fun transcribe(
        job: Job, engine: SpeechEngine, open: (startMs: Long) -> PcmSource,
        save: (lines: List<TranscriptLine>, uptoMs: Long, done: Boolean) -> Unit,
        progress: (Int) -> Unit, cancelled: () -> Boolean,
    ): Boolean {
        val lines = ArrayList(job.lines)
        val start = job.uptoMs
        val rate = Whisper.SAMPLE_RATE
        val max = Chunking.CHUNK_SECONDS * rate
        val buf = FloatArray(max)
        open(start).use { src ->
            var len = 0
            var bufStartMs = start
            var ended = false
            while (true) {
                while (len < max && !ended) {
                    if (cancelled()) return false
                    val n = src.read(buf, len, max - len)
                    if (n < 0) ended = true else len += n
                }
                if (len == 0) { save(lines.toList(), bufStartMs, true); break }
                val cut = if (ended) len else Chunking.cutPoint(buf, len, rate)
                val pieceMs = cut * 1000L / rate
                if (!Chunking.isSilent(buf, cut)) {
                    val piece = if (cut == buf.size) buf else buf.copyOf(cut)
                    val total = job.durationMs.coerceAtLeast(bufStartMs + pieceMs)
                    val got = engine.transcribe(piece, bufStartMs, Transcript.tail(lines).ifEmpty { null }, object : Whisper.Listener {
                        override fun onProgress(percent: Int) = progress(((bufStartMs + pieceMs * percent / 100) * 100 / total).toInt().coerceIn(0, 99))
                        override fun isCancelled() = cancelled()
                    }) ?: return false
                    // Keep times inside this piece (the engine can run a little past the end).
                    lines += got.map { it.copy(endMs = it.endMs.coerceAtMost(bufStartMs + pieceMs).coerceAtLeast(it.startMs)) }
                }
                bufStartMs += pieceMs
                System.arraycopy(buf, cut, buf, 0, len - cut)
                len -= cut
                val finished = ended && len == 0
                save(lines.toList(), bufStartMs, finished)
                if (finished) break
                progress((bufStartMs * 100 / job.durationMs.coerceAtLeast(1)).toInt().coerceIn(0, 99))
            }
        }
        progress(100)
        return true
    }

    /** Works out who spoke when, numbered in the order they're first heard. Null if cancelled. */
    fun speakers(
        job: Job, diarizer: Diarizer, src: PcmSource, progress: (Int) -> Unit, cancelled: () -> Boolean,
    ): List<SpeakerTurn>? {
        val total = job.durationMs * Whisper.SAMPLE_RATE / 1000
        val n = if (job.speakers == SpeakerCount.AUTO) null else job.speakers
        val turns = src.use { diarizer.run(it, total, n, progress, cancelled) } ?: return null
        return Speakers.renumber(job.lines, turns)
    }
}
