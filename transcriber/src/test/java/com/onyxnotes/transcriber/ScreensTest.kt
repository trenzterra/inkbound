package com.onyxnotes.transcriber

import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.transcribe.TranscriptLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Both screens open and show a transcript (catches layout and theme problems). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreensTest {
    private fun job(): Job {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        JobStore.init(c)
        val j = Job("screens", "Weekly call", 1_700_000_000_000, "m4a", 90_000, SpeechModel.STANDARD, SpeakerCount.AUTO,
            state = JobState.DONE, transcriptDone = true,
            lines = listOf(TranscriptLine(0, 3000, "Shall we start?"), TranscriptLine(3200, 6000, "Yes, go ahead."),
                TranscriptLine(6100, 9000, "Great.")),
            turns = listOf(SpeakerTurn(0, 3100, 0), SpeakerTurn(3150, 6050, 1), SpeakerTurn(6080, 9000, 0)),
            names = mapOf(1 to "Ana"))
        JobStore.save(j)
        return j
    }

    private fun RecyclerView.layOut() { measure(0, 0); layout(0, 0, 1080, 2000) }

    @Test fun list() {
        job()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val list = a.findViewById<RecyclerView>(R.id.list)
        list.layOut()
        assertEquals(1, list.adapter!!.itemCount)
        val name = list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.name)
        assertEquals("Weekly call", name.text.toString())
    }

    @Test fun transcript() {
        val j = job()
        val a = Robolectric.buildActivity(TranscriptActivity::class.java,
            TranscriptActivity.intent(ApplicationProvider.getApplicationContext(), j.id)).setup().get()
        val list = a.findViewById<RecyclerView>(R.id.list)
        list.layOut()
        assertEquals(3, list.adapter!!.itemCount)
        val speakers = (0 until 3).map { list.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.speaker).text.toString() }
        assertEquals(listOf("Speaker 1", "Ana", "Speaker 1"), speakers)
        assertTrue(a.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).subtitle.toString().contains("2 speakers"))
    }
}
