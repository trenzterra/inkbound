package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.TranscriptLine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakersTest {
    private val lines = listOf(
        TranscriptLine(0, 2000, "Hello."),
        TranscriptLine(2000, 4000, "How are you?"),
        TranscriptLine(4500, 6000, "Fine, thanks."),
        TranscriptLine(6000, 7000, "And you?"),
        TranscriptLine(15_000, 16_000, "Later."),
        TranscriptLine(30_000, 31_000, "Nobody?"),
    )
    private val turns = listOf(
        SpeakerTurn(0, 4100, 1), SpeakerTurn(4200, 7200, 0), SpeakerTurn(6800, 7000, 1), SpeakerTurn(14_000, 16_500, 1),
    )

    @Test fun eachLineGetsWhoeverWasHeardMost() {
        assertArrayEquals(intArrayOf(1, 1, 0, 0, 1, -1), Speakers.assign(lines, turns))
    }

    @Test fun nearbySpeakerForLinesBetweenTurns() {
        val l = listOf(TranscriptLine(17_000, 17_400, "Mm."))
        assertArrayEquals(intArrayOf(1), Speakers.assign(l, turns))
    }

    @Test fun blocksBreakOnSpeakerChangeAndPauses() {
        val b = Speakers.blocks(lines, Speakers.assign(lines, turns))
        assertEquals(listOf("Hello. How are you?", "Fine, thanks. And you?", "Later.", "Nobody?"), b.map { it.text })
        assertEquals(listOf(1, 0, 1, -1), b.map { it.speaker })
        assertEquals(listOf(0, 2, 4, 5), b.map { it.firstLine })
        assertEquals(4500L, b[1].startMs); assertEquals(7000L, b[1].endMs)
        // Same speaker, but a long pause: two blocks.
        val same = Speakers.blocks(lines.take(5), IntArray(5) { 0 })
        assertEquals(2, same.size)
    }

    @Test fun renumberedInOrderOfFirstLine() {
        val r = Speakers.renumber(lines, turns)
        assertArrayEquals(intArrayOf(0, 0, 1, 1, 0, -1), Speakers.assign(lines, r))
        // A speaker with no lines comes last.
        val extra = turns + SpeakerTurn(40_000, 41_000, 7)
        assertEquals(2, Speakers.renumber(lines, extra).last().speaker)
    }
}
