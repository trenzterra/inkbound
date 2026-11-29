package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.TranscriptLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkTest {
    private val sr = 16_000

    /** Noise with a quiet gap every 4 s; the engine returns one line per piece it gets. */
    private val audio = FloatArray(12 * 60 * sr) { i -> if ((i / sr) % 4 == 3) 0f else ((i * 7919 % 1000) / 1000f - 0.5f) * 0.2f }

    private fun job(upto: Long = 0, lines: List<TranscriptLine> = emptyList()) =
        Job("x", "Test", 0, "wav", audio.size * 1000L / sr, SpeechModel.FAST, SpeakerCount.OFF, lines = lines, uptoMs = upto)

    private val pieces = ArrayList<Pair<Long, Int>>()
    private val engine = SpeechEngine { s, off, _, _ -> pieces += off to s.size; listOf(TranscriptLine(off, off + s.size * 1000L / sr + 5000, "piece at $off")) }

    @Test fun transcribesInPiecesAndSavesEachOne() {
        val saves = ArrayList<Triple<Int, Long, Boolean>>()
        val ok = Work.transcribe(job(), engine, { ms -> ArraySource(audio, (ms * sr / 1000).toInt()) },
            { l, upto, done -> saves += Triple(l.size, upto, done) }, {}, { false })
        assertTrue(ok)
        assertEquals(3, pieces.size) // 12 minutes in pieces of up to 5
        assertTrue(pieces.all { it.second <= 300 * sr })
        assertEquals(audio.size * 1000L / sr, saves.last().second)
        assertTrue(saves.last().third)
        assertEquals(listOf(false, false, true), saves.map { it.third })
    }

    @Test fun continuesWhereItStopped() {
        val first = ArrayList<TranscriptLine>(); var upto = 0L
        var stop = false
        Work.transcribe(job(), { s, off, p, l -> engine.transcribe(s, off, p, l).also { stop = true } },
            { ms -> ArraySource(audio, (ms * sr / 1000).toInt()) },
            { l, u, _ -> first.clear(); first += l; upto = u }, {}, { stop })
        assertEquals(1, first.size)
        pieces.clear()
        var final = emptyList<TranscriptLine>()
        Work.transcribe(job(upto, first), engine, { ms -> ArraySource(audio, (ms * sr / 1000).toInt()) },
            { l, _, _ -> final = l }, {}, { false })
        assertEquals(upto, pieces.first().first)
        assertEquals(3, final.size)
        // Times never run past the piece they came from.
        assertTrue(final.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
    }

    @Test fun cancelling() {
        assertFalse(Work.transcribe(job(), engine, { ArraySource(audio) }, { _, _, _ -> }, {}, { true }))
    }
}
