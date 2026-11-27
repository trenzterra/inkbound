package com.onyxnotes.transcriber

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * The diarizer with stand-in models: "speaker A" is a 300 Hz tone and "speaker B" a 2 kHz tone.
 * The stand-in segmentation tells them apart by counting zero crossings; the stand-in voiceprint
 * is a bump around the filterbank band that varies most (the features it gets have each band's
 * average removed).
 */
class DiarizerTest {
    private val sr = 16_000

    private val noise = java.util.Random(3)

    /** A tone that swells and fades three times a second, with a little noise. */
    private fun tone(hz: Double, seconds: Double, phase: Int = 0) = FloatArray((seconds * sr).toInt()) {
        val t = (it + phase).toDouble() / sr
        (0.3 * (0.6 + 0.4 * sin(2 * PI * 3 * t)) * sin(2 * PI * hz * t) + 0.002 * noise.nextGaussian()).toFloat()
    }

    private fun audio(parts: List<Pair<Char, Double>>): FloatArray {
        val out = ArrayList<Float>()
        for ((who, s) in parts) when (who) {
            'A' -> tone(300.0, s, out.size).forEach { out += it }
            'B' -> tone(2000.0, s, out.size).forEach { out += it }
            else -> repeat((s * sr).toInt()) { out += 0f }
        }
        return out.toFloatArray()
    }

    private val fakeSegmentation = SegmentationModel { w ->
        Array(Diarizer.FRAMES) { f ->
            val a = f * Diarizer.FRAME_STEP
            var crossings = 0; var energy = 0.0
            for (i in a + 1 until minOf(a + Diarizer.FRAME_STEP, w.size)) {
                if ((w[i - 1] < 0) != (w[i] < 0)) crossings++
                energy += w[i] * w[i]
            }
            val cls = when { energy < 1e-3 -> 0; crossings < 30 -> 1; else -> 2 }
            FloatArray(7) { if (it == cls) 0f else -10f }
        }
    }

    private val fakeEmbedding = EmbeddingModel { feats ->
        val v = FloatArray(Fbank.BANDS)
        for (r in feats) for (b in r.indices) v[b] += r[b] * r[b]
        val top = v.indices.maxBy { v[it] }
        // Smooth around that band, so nearby bands give similar voiceprints (as real voices do).
        FloatArray(Fbank.BANDS) { Math.exp(-((it - top) * (it - top)) / 18.0).toFloat() }
    }

    /** Fraction of time (10 ms steps) where the turns say the expected speaker. */
    private fun agreement(turns: List<SpeakerTurn>, parts: List<Pair<Char, Double>>, names: Map<Char, Int>): Double {
        var t = 0.0; var ok = 0; var n = 0
        for ((who, s) in parts) {
            var x = t + 0.5 // ignore edges
            while (x < t + s - 0.5) {
                val ms = (x * 1000).toLong()
                val heard = turns.filter { ms in it.startMs until it.endMs }.map { it.speaker }
                val expect = names[who]
                if (if (expect == null) heard.isEmpty() else heard == listOf(expect)) ok++
                n++; x += 0.01
            }
            t += s
        }
        return ok.toDouble() / n
    }

    private val parts = listOf('A' to 12.0, 'B' to 8.0, 'A' to 15.0, '-' to 3.0, 'B' to 22.5)

    @Test fun findsTwoSpeakersByItself() {
        val a = audio(parts)
        val turns = Diarizer(fakeSegmentation, fakeEmbedding).run(ArraySource(a), a.size.toLong(), null)!!
        assertEquals(setOf(0, 1), turns.map { it.speaker }.toSet())
        assertEquals(0, turns.first().speaker) // numbered in order of appearance
        val acc = agreement(turns, parts, mapOf('A' to 0, 'B' to 1))
        assertTrue("agreement $acc", acc > 0.97)
        assertTrue(turns.last().endMs <= a.size * 1000L / sr)
    }

    @Test fun withAGivenNumberOfSpeakers() {
        val a = audio(parts)
        val turns = Diarizer(fakeSegmentation, fakeEmbedding).run(ArraySource(a), a.size.toLong(), 2)!!
        val acc = agreement(turns, parts, mapOf('A' to 0, 'B' to 1))
        assertTrue("agreement $acc in $turns", acc > 0.97)
    }

    @Test fun shortAndExactLengths() {
        // Shorter than one window, and exactly one window long.
        for (secs in listOf(4.0, 10.0)) {
            val p = listOf('A' to secs)
            val a = audio(p)
            val turns = Diarizer(fakeSegmentation, fakeEmbedding).run(ArraySource(a), a.size.toLong(), null)!!
            assertEquals(setOf(0), turns.map { it.speaker }.toSet())
            assertTrue(agreement(turns, p, mapOf('A' to 0)) > 0.95)
        }
    }

    @Test fun silenceHasNoTurns() {
        val a = FloatArray(30 * sr)
        assertEquals(emptyList<SpeakerTurn>(), Diarizer(fakeSegmentation, fakeEmbedding).run(ArraySource(a), a.size.toLong(), null))
    }

    @Test fun canBeCancelled() {
        val a = audio(parts)
        var calls = 0
        assertNull(Diarizer(fakeSegmentation, fakeEmbedding).run(ArraySource(a), a.size.toLong(), null, cancelled = { ++calls > 3 }))
    }

    @Test fun reportsProgress() {
        val a = audio(parts)
        val seen = ArrayList<Int>()
        Diarizer(fakeSegmentation, fakeEmbedding).run(ArraySource(a), a.size.toLong(), null, progress = { seen += it })
        assertEquals(100, seen.last())
        assertTrue(seen.zipWithNext().all { (x, y) -> y >= x })
    }
}
