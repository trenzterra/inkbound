package com.onyxnotes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.onyxnotes.audio.AudioFiles
import com.onyxnotes.audio.AudioSegment
import com.onyxnotes.audio.Recording
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.transcribe.Chunking
import com.onyxnotes.transcribe.FloatQueue
import com.onyxnotes.transcribe.PcmSource
import com.onyxnotes.transcribe.Resampler
import com.onyxnotes.transcribe.SpeechEngine
import com.onyxnotes.transcribe.Transcriber
import com.onyxnotes.transcribe.Transcript
import com.onyxnotes.transcribe.TranscriptLine
import com.onyxnotes.transcribe.Whisper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class TranscriptionTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)
    private val rate = Whisper.SAMPLE_RATE

    @Before fun init() { WorkManagerTestInitHelper.initializeTestWorkManager(ctx) }
    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks"); AudioFiles.deleteOrphans(ctx, null) }

    // ------------------------------------------------------------------ transcript text

    @Test fun engineOutputIsParsedAndNoiseDropped() {
        val raw = "0\t2500\t Hello everyone.\n2500\t4000\t[BLANK_AUDIO]\n4000\t6000\t (music)\n6000\t9000\t Let's start\twith chapter two.\n\n"
        val lines = Transcript.parseEngineOutput(raw, offsetMs = 60_000)
        assertEquals(listOf(
            TranscriptLine(60_000, 62_500, "Hello everyone."),
            TranscriptLine(66_000, 69_000, "Let's start\twith chapter two."),
        ), lines)
        assertEquals(lines, Transcript.decode(Transcript.encode(lines)))
        assertTrue(Transcript.decode("not json").isEmpty())
        assertEquals("[1:00] Hello everyone.\n[1:06] Let's start\twith chapter two.", Transcript.plainText(lines, withTimes = true))
        assertEquals("Hello everyone.\n\nLet's start\twith chapter two.", Transcript.plainText(lines, withTimes = false))
        assertEquals(1, Transcript.lineAt(lines, 67_000))
        assertEquals(listOf(lines[1]), Transcript.matches(lines, "CHAPTER"))
        assertEquals("1:02:03", Transcript.time(3_723_000))
    }

    // ------------------------------------------------------------------ audio preparation

    @Test fun resamplingKeepsLengthAndPitch() {
        for (src in listOf(48_000, 44_100, 22_050, 16_000, 8_000)) {
            val seconds = 2
            val input = FloatArray(src * seconds) { i -> sin(2 * PI * 440 * i / src).toFloat() * 0.5f }
            val q = FloatQueue()
            val r = Resampler(src)
            // Fed in uneven pieces, like a decoder does.
            var i = 0; var step = 1000
            while (i < input.size) { val n = minOf(step, input.size - i); r.push(input.copyOfRange(i, i + n), n, q); i += n; step = step * 7 % 3001 + 100 }
            val out = FloatArray(q.size); q.take(out, 0, out.size)
            assertTrue("$src Hz → ${out.size} samples", abs(out.size - rate * seconds) <= 2)
            // 440 Hz → 880 zero crossings in 1 s, whatever the input rate.
            val crossings = (1 until rate).count { k -> (out[rate / 2 + k - 1] < 0) != (out[rate / 2 + k] < 0) }
            assertTrue("$src Hz: $crossings crossings", abs(crossings - 880) <= 4)
            assertTrue("$src Hz loudness kept", out.max() in 0.4f..0.55f)
        }
    }

    @Test fun piecesAreCutAtAQuietMoment() {
        val len = rate * 60
        val buf = FloatArray(len) { i -> sin(i * 0.1).toFloat() * 0.3f }
        // A pause 50.0–50.6 s in.
        for (i in rate * 50 until rate * 50 + rate * 6 / 10) buf[i] = 0f
        val cut = Chunking.cutPoint(buf, len, rate)
        assertTrue("cut at ${cut.toDouble() / rate} s", cut in rate * 50..rate * 50 + rate * 6 / 10)
        assertTrue(Chunking.isSilent(FloatArray(rate), rate))
        assertFalse(Chunking.isSilent(buf, len))
    }

    // ------------------------------------------------------------------ transcribing

    /** A clip of [seconds] of tone, with a pause every 7 s. */
    private class FakeAudio(val seconds: Int, val rate: Int, val startMs: Long) : PcmSource {
        var pos = (startMs * rate / 1000).toInt()
        override val positionMs get() = pos * 1000L / rate
        override fun read(dst: FloatArray, off: Int, len: Int): Int {
            val total = seconds * rate
            if (pos >= total) return -1
            val n = minOf(len, total - pos, 12_345)
            for (k in 0 until n) { val t = pos + k; dst[off + k] = if ((t / rate) % 7 == 6) 0f else sin(t * 0.05).toFloat() * 0.2f }
            pos += n
            return n
        }
        override fun close() {}
    }

    /** Says "words at <second>" once per 10 s of audio it's given. */
    private class FakeEngine : SpeechEngine {
        val calls = ArrayList<Pair<Long, Int>>()
        val prompts = ArrayList<String?>()
        var cancelOnCall = -1
        override fun transcribe(samples: FloatArray, offsetMs: Long, prompt: String?, listener: Whisper.Listener): List<TranscriptLine>? {
            calls += offsetMs to samples.size; prompts += prompt
            listener.onProgress(50)
            if (calls.size - 1 == cancelOnCall) return null
            val ms = samples.size * 1000L / Whisper.SAMPLE_RATE
            return (0 until ms step 10_000).map { t -> TranscriptLine(offsetMs + t, offsetMs + t + 4000, "words at ${(offsetMs + t) / 1000}") }
        }
    }

    private fun fakeClip(nb: Long, seconds: Int): Recording {
        val uuid = UUID.randomUUID().toString()
        AudioFiles.fileFor(ctx, uuid).writeBytes(ByteArray(10))
        val id = db.insertRecording(uuid, nb, null, "Lecture", 1_000, listOf(AudioSegment(1_000, -1, 0)))
        db.finishRecording(id, seconds * 1000L, listOf(AudioSegment(1_000, 1_000 + seconds * 1000L, 0)))
        return db.getRecording(id)!!
    }

    private fun run(rec: Recording, engine: FakeEngine, progress: MutableList<Int> = ArrayList(), cancel: () -> Boolean = { false }) =
        Transcriber.run(rec, engine, { start -> FakeAudio((rec.durationMs / 1000).toInt(), rate, start) },
            { lines, upto, done -> db.saveTranscript(rec.id, lines, upto, done) }, { progress += it }, cancel)

    @Test fun longClipsAreTranscribedInPiecesThatContinueAfterAnInterruption() {
        val nb = db.createNotebook("Class", PageTemplate.LINED)
        val rec = fakeClip(nb, 12 * 60) // 12 minutes → three pieces of up to 5 minutes
        val engine = FakeEngine().apply { cancelOnCall = 1 } // stopped during the second piece
        assertEquals(Transcriber.Outcome.CANCELLED, run(rec, engine))
        val partial = db.getRecording(rec.id)!!
        assertTrue(partial.transcriptPartial)
        val firstPieceMs = partial.transcriptUptoMs
        assertTrue("first piece ends near 5 min, at a pause: $firstPieceMs", firstPieceMs in 280_000..300_000)
        assertTrue(partial.transcript!!.all { it.endMs <= firstPieceMs })
        assertTrue(partial.transcriptPercent() in 38..42)

        // Continue: starts where it stopped, with the last words as context.
        val engine2 = FakeEngine()
        val progress = ArrayList<Int>()
        assertEquals(Transcriber.Outcome.DONE, run(partial, engine2, progress))
        assertEquals(firstPieceMs, engine2.calls.first().first)
        assertTrue(engine2.prompts.first()!!.contains("words at"))
        val done = db.getRecording(rec.id)!!
        assertTrue(done.transcriptDone); assertFalse(done.transcriptPartial)
        assertEquals(12 * 60_000L, done.transcriptUptoMs)
        val starts = done.transcript!!.map { it.startMs }
        assertEquals("in order, nothing repeated", starts.sorted(), starts); assertEquals(starts.toSet().size, starts.size)
        assertEquals(100, progress.last()); assertEquals(progress.sorted(), progress)
        // The audio given to the engine covers the whole clip exactly once.
        val given = (engine.calls.take(1) + engine2.calls).sumOf { it.second.toLong() }
        assertTrue(abs(given - 12 * 60 * rate) < rate)
    }

    @Test fun silentClipsNeedNoEngineWork() {
        val nb = db.createNotebook("N", PageTemplate.LINED)
        val rec = fakeClip(nb, 30)
        val engine = FakeEngine()
        val r = Transcriber.run(rec, engine, { object : PcmSource {
            var left = 30 * rate
            override val positionMs = 0L
            override fun read(dst: FloatArray, off: Int, len: Int): Int { if (left == 0) return -1; val n = minOf(len, left); java.util.Arrays.fill(dst, off, off + n, 0f); left -= n; return n }
            override fun close() {}
        } }, { l, u, d -> db.saveTranscript(rec.id, l, u, d) }, {}, { false })
        assertEquals(Transcriber.Outcome.DONE, r)
        assertTrue(engine.calls.isEmpty())
        val back = db.getRecording(rec.id)!!
        assertTrue(back.transcriptDone); assertTrue(back.transcript!!.isEmpty())
    }

    // ------------------------------------------------------------------ storage, search, backups

    @Test fun transcriptsAreSearchableBackedUpAndRestored() {
        val nb = db.createNotebook("History", PageTemplate.LINED)
        val rec = fakeClip(nb, 60)
        val other = fakeClip(nb, 60)
        db.saveTranscript(rec.id, listOf(TranscriptLine(0, 3000, "The treaty was signed in 1648."), TranscriptLine(5000, 8000, "100% sure_thing")), 60_000, true)
        db.saveTranscript(other.id, listOf(TranscriptLine(0, 3000, "Nothing to see")), 20_000, false)

        assertEquals(listOf(rec.uuid), db.searchTranscripts("treaty").map { it.uuid })
        assertEquals(listOf(rec.uuid), db.searchTranscripts("100%").map { it.uuid })
        assertTrue(db.searchTranscripts("sure thing").isEmpty()) // "_" isn't a wildcard
        assertTrue(Transcript.matches(db.searchTranscripts("1648").single().transcript!!, "1648").isNotEmpty())

        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(nb); AudioFiles.deleteOrphans(ctx, null)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        val back = db.allRecordings().associateBy { it.uuid }
        assertEquals("The treaty was signed in 1648.", back.getValue(rec.uuid).transcript!!.first().text)
        assertTrue(back.getValue(rec.uuid).transcriptDone)
        assertTrue(back.getValue(other.uuid).transcriptPartial)
        assertEquals(20_000L, back.getValue(other.uuid).transcriptUptoMs)

        // A clip that's already here takes a transcript from the backup only if it's further along.
        val again = back.getValue(other.uuid)
        db.deleteTranscript(again.id)
        assertNull(db.getRecording(again.id)!!.transcript)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(20_000L, db.getRecording(again.id)!!.transcriptUptoMs)
        db.saveTranscript(again.id, listOf(TranscriptLine(0, 1, "newer")), 60_000, true)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals("newer", db.getRecording(again.id)!!.transcript!!.single().text)
    }

    @Test fun modelFilesAreRecognised() {
        val f = java.io.File(ctx.cacheDir, "m.bin")
        f.writeBytes("lmgg".toByteArray() + ByteArray(100))
        assertTrue(Whisper.looksLikeModel(f))
        f.writeBytes("<html>error</html>".toByteArray())
        assertFalse(Whisper.looksLikeModel(f))
        assertTrue(Whisper.threads() in 2..4)
    }
}
