package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.TranscriptLine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class JobTest {
    @Test fun savesAndLoads() {
        val j = Job("id1", "Meeting", 123, "m4a", 60_000, SpeechModel.ACCURATE, 3, JobState.DONE, "", 100, null,
            listOf(TranscriptLine(0, 1000, "Hi \"there\"\n")), 60_000, true,
            listOf(SpeakerTurn(0, 900, 0)), mapOf(0 to "Dennis"))
        val back = Job.fromJson(JSONObject(j.toJson().toString()))
        assertEquals(j, back)
        assertEquals("Dennis", back.speakerName(0))
        assertEquals("Speaker 2", back.speakerName(1))
    }

    @Test fun plainText() {
        val j = Job("id", "Call", 0, "aac", 10_000, SpeechModel.FAST, SpeakerCount.AUTO,
            lines = listOf(TranscriptLine(0, 1000, "Hello."), TranscriptLine(1000, 2000, "Hi!"), TranscriptLine(65_000, 66_000, "Bye.")),
            turns = listOf(SpeakerTurn(0, 1000, 0), SpeakerTurn(1000, 2000, 1), SpeakerTurn(65_000, 66_000, 0)),
            names = mapOf(1 to "Ana"))
        assertEquals("Call\n\nSpeaker 1 (0:00)\nHello.\n\nAna (0:01)\nHi!\n\nSpeaker 1 (1:05)\nBye.\n", Speakers.plainText(j))
        val noSpeakers = j.copy(speakers = SpeakerCount.OFF, turns = null)
        assertEquals("Call\n\n[0:00] Hello. Hi!\n\n[1:05] Bye.\n", Speakers.plainText(noSpeakers))
    }
}
