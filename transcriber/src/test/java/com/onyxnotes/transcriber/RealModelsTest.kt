package com.onyxnotes.transcriber

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The real speaker models, run with desktop ONNX Runtime. Skipped unless TRANSCRIBER_TEST_MODELS
 * names a folder with speaker-segmentation.onnx, speaker-embedding.onnx (see [SpeakerModels])
 * and 2-two-speakers-en.wav (from the speaker-embedding-models repository on Hugging Face).
 * Set TRANSCRIBER_TEST_AUDIO to a raw 16 kHz float32 file to also print the turns for it.
 */
class RealModelsTest {
    private val dir = System.getenv("TRANSCRIBER_TEST_MODELS")?.let(::File)

    private fun models(): OnnxSpeakerModels {
        assumeTrue("TRANSCRIBER_TEST_MODELS not set", dir?.isDirectory == true)
        return OnnxSpeakerModels(File(dir, "speaker-segmentation.onnx"), File(dir, "speaker-embedding.onnx"), 4)
    }

    @Test fun twoSpeakerSample() {
        models().use { m ->
            val a = TestAudio.wav(File(dir, "2-two-speakers-en.wav"))
            val turns = Diarizer(m.segmentation, m.embedding).run(ArraySource(a), a.size.toLong(), null)!!
            assertEquals(setOf(0, 1), turns.map { it.speaker }.toSet())
            // Reference (from the Python version of this pipeline and from sherpa-onnx): who talks when.
            val ref = listOf(0.03 to 2.75, 2.76 to 7.8, 7.84 to 11.1, 11.28 to 13.9, 13.96 to 16.9, 18.4 to 21.1, 21.12 to 27.44)
            ref.forEachIndexed { i, (s, e) ->
                val mid = ((s + e) / 2 * 1000).toLong()
                val who = turns.filter { mid in it.startMs until it.endMs }.map { it.speaker }
                assertEquals("turn $i at ${mid}ms", listOf(i % 2), who)
            }
        }
    }

    @Test fun longRecording() {
        val f = System.getenv("TRANSCRIBER_TEST_AUDIO")?.let(::File)
        assumeTrue(f?.exists() == true)
        models().use { m ->
            val a = TestAudio.floats(f!!)
            val t0 = System.currentTimeMillis()
            val turns = Diarizer(m.segmentation, m.embedding).run(ArraySource(a), a.size.toLong(), null)!!
            val secs = turns.groupBy { it.speaker }.mapValues { (_, v) -> v.sumOf { it.endMs - it.startMs } / 1000 }
            println("${a.size / 16000}s of audio in ${(System.currentTimeMillis() - t0) / 1000}s; speaking time per speaker: $secs")
            File(f.path + ".turns.txt").writeText(turns.joinToString("\n") { "%.2f %.2f %d".format(it.startMs / 1000.0, it.endMs / 1000.0, it.speaker) })
            assertTrue(secs.size in 2..12)
        }
    }
}
