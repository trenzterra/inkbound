package com.onyxnotes.transcriber

import org.junit.Assert.assertEquals
import org.junit.Test

class FbankTest {
    @Test fun matchesKaldi() {
        // Reference values from kaldi-native-fbank (dither 0, 80 bins, snip edges), as used in training.
        val x = TestAudio.resource("fbank_input.f32")
        val expected = TestAudio.resource("fbank_expected.f32")
        val got = Fbank.compute(x)
        assertEquals(expected.size / 80, got.size)
        var worst = 0f
        for (i in got.indices) for (b in 0 until 80) worst = maxOf(worst, Math.abs(got[i][b] - expected[i * 80 + b]))
        assertEquals(0f, worst, 2e-3f)
    }

    @Test fun frameCount() {
        assertEquals(0, Fbank.frames(399))
        assertEquals(1, Fbank.frames(400))
        assertEquals(98, Fbank.frames(16_000))
    }

    @Test fun meanSubtraction() {
        val f = arrayOf(FloatArray(80) { 1f }, FloatArray(80) { 3f })
        Fbank.subtractMean(f)
        assertEquals(-1f, f[0][5], 1e-6f); assertEquals(1f, f[1][79], 1e-6f)
    }
}
