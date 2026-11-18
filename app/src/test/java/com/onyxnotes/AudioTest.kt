package com.onyxnotes

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.onyxnotes.audio.AudioFiles
import com.onyxnotes.audio.AudioSegment
import com.onyxnotes.audio.AudioTimeline
import com.onyxnotes.audio.RecordingService
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class AudioTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @Before fun init() { WorkManagerTestInitHelper.initializeTestWorkManager(ctx) }
    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks"); AudioFiles.deleteOrphans(ctx, null) }

    // ------------------------------------------------------------------ handwriting ↔ audio

    @Test fun writingMapsToTheMomentInTheAudioPausesIncluded() {
        // Recorded 10:00:00–10:00:10, paused until 10:00:30, recorded again until 10:00:40.
        val t0 = 1_000_000L
        val segs = listOf(AudioSegment(t0, t0 + 10_000, 0), AudioSegment(t0 + 30_000, t0 + 40_000, 10_000))
        assertEquals(4_000L, AudioTimeline.offsetAt(segs, t0 + 4_000))
        assertEquals("written during the pause → where the audio resumes", 10_000L, AudioTimeline.offsetAt(segs, t0 + 20_000))
        assertEquals(15_000L, AudioTimeline.offsetAt(segs, t0 + 35_000))
        assertNull("before the recording", AudioTimeline.offsetAt(segs, t0 - 1))
        assertNull("after it ended", AudioTimeline.offsetAt(segs, t0 + 41_000))
        assertEquals(20_000L, AudioTimeline.duration(segs))
    }

    @Test fun recordingInProgressAndRepair() {
        val segs = listOf(AudioSegment(1_000, -1, 0))
        assertEquals(500L, AudioTimeline.offsetAt(segs, 1_500, now = 2_000))
        assertNull(AudioTimeline.offsetAt(segs, 2_500, now = 2_000))
        assertEquals(1_000L, AudioTimeline.duration(segs, now = 2_000))
        // Cut short by the app being killed: close it at the length that was actually saved.
        assertEquals(listOf(AudioSegment(1_000, 8_000, 0)), AudioTimeline.closeAt(segs, 7_000))
        assertEquals(segs.map { it.copy() }, AudioTimeline.decode(AudioTimeline.encode(segs)))
    }

    // ------------------------------------------------------------------ storage

    private fun fakeRecording(notebook: Long, title: String = "Lecture", finished: Boolean = true): String {
        val uuid = UUID.randomUUID().toString()
        AudioFiles.fileFor(ctx, uuid).writeBytes(Random(uuid.hashCode()).nextBytes(50_000))
        val id = db.insertRecording(uuid, notebook, db.listPages(notebook).first().uuid, title, 5_000, listOf(AudioSegment(5_000, -1, 0)))
        if (finished) db.finishRecording(id, 60_000, listOf(AudioSegment(5_000, 65_000, 0)))
        return uuid
    }

    @Test fun recordingsBelongToTheirNotebook() {
        val a = db.createNotebook("A", PageTemplate.LINED)
        val b = db.createNotebook("B", PageTemplate.LINED)
        val u1 = fakeRecording(a, "First"); fakeRecording(a, "Second"); fakeRecording(b)
        assertEquals(listOf("First", "Second"), db.listRecordings(a).map { it.title })
        val r = db.listRecordings(a).first()
        assertTrue(r.finished); assertEquals(60_000L, r.durationMs)
        assertEquals(db.listPages(a).first().uuid, r.pageUuid)
        db.renameRecording(r.id, "Week 1")
        assertEquals("Week 1", db.getRecording(r.id)!!.title)

        // Deleting the notebook removes its recordings and (after clean-up) their audio files.
        db.deleteNotebook(a)
        AudioFiles.deleteOrphans(ctx, null)
        assertTrue(db.listRecordings(a).isEmpty())
        assertFalse(AudioFiles.fileFor(ctx, u1).exists())
        assertEquals(1, db.allRecordings().size)
    }

    // ------------------------------------------------------------------ backups

    @Test fun recordingsAreBackedUpCheckedAndRestored() {
        val nb = db.createNotebook("Lectures", PageTemplate.LINED)
        val uuid = fakeRecording(nb)
        val audio = AudioFiles.fileFor(ctx, uuid).readBytes()
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()

        val check = BackupManager.check(ctx, ByteArrayInputStream(bytes))
        assertTrue(check.problems.toString(), check.ok)
        assertEquals(1, check.audio.size); assertTrue(check.audio.single().third)
        assertTrue(check.summary().contains("Audio recordings: 1"))

        // Like a new device: notebook, recording and audio file all gone.
        db.deleteNotebook(nb); AudioFiles.deleteOrphans(ctx, null)
        assertFalse(AudioFiles.fileFor(ctx, uuid).exists())
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        val restored = db.listNotebooks().single()
        val rec = db.listRecordings(restored.id).single()
        assertEquals(uuid, rec.uuid); assertEquals(60_000L, rec.durationMs)
        assertEquals(db.listPages(restored.id).first().uuid, rec.pageUuid)
        assertArrayEquals(audio, AudioFiles.fileFor(ctx, uuid).readBytes())

        // Restoring again doesn't duplicate it.
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(1, db.allRecordings().size)
    }

    @Test fun importedClipsKeepTheirTypeAndAreBackedUpAndRestored() {
        val nb = db.createNotebook("Music", PageTemplate.BLANK)
        val src = java.io.File(ctx.cacheDir, "Band practice.mp3").apply { writeBytes(Random(7).nextBytes(30_000)) }
        val clip = AudioFiles.importFile(ctx, android.net.Uri.fromFile(src), nb, null)
        assertEquals("Band practice", clip.title)
        assertEquals("mp3", clip.ext)
        assertTrue(clip.finished); assertFalse(clip.linkedToWriting)
        assertTrue(AudioFiles.fileFor(ctx, clip).name.endsWith(".mp3"))
        assertEquals("audio/mpeg", AudioFiles.mimeFor(clip.ext))
        // Several clips per notebook: a recorded one and the imported one.
        fakeRecording(nb, "Lecture")
        assertEquals(2, db.listRecordings(nb).size)

        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        val names = ZipInputStream(ByteArrayInputStream(bytes)).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertTrue(names.toString(), "audio/${clip.uuid}.mp3" in names)
        val check = BackupManager.check(ctx, ByteArrayInputStream(bytes))
        assertTrue(check.problems.toString(), check.ok)
        assertEquals(2, check.audio.size)

        db.deleteNotebook(nb); AudioFiles.deleteOrphans(ctx, null)
        assertFalse(AudioFiles.fileFor(ctx, clip).exists())
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        val back = db.allRecordings().single { it.uuid == clip.uuid }
        assertEquals("mp3", back.ext)
        assertArrayEquals(src.readBytes(), AudioFiles.fileFor(ctx, back).readBytes())
    }

    @Test fun nonAudioFilesAreRefused() {
        val nb = db.createNotebook("N", PageTemplate.BLANK)
        val src = java.io.File(ctx.cacheDir, "notes.txt").apply { writeText("hello") }
        assertTrue(runCatching { AudioFiles.importFile(ctx, android.net.Uri.fromFile(src), nb, null) }.isFailure)
        assertTrue(db.listRecordings(nb).isEmpty())
    }

    @Test fun damagedAudioIsDetectedAndNotRestored() {
        val nb = db.createNotebook("N", PageTemplate.LINED)
        fakeRecording(nb)
        val good = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        val bad = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                ZipInputStream(ByteArrayInputStream(good)).use { src ->
                    while (true) {
                        val e = src.nextEntry ?: break
                        val data = src.readBytes().let { d -> if (e.name.startsWith("audio/")) d.copyOf().also { it[100] = (it[100] + 1).toByte() } else d }
                        z.putNextEntry(ZipEntry(e.name)); z.write(data); z.closeEntry()
                    }
                }
            }
        }.toByteArray()
        assertFalse(BackupManager.check(ctx, ByteArrayInputStream(bad)).ok)
        db.deleteNotebook(nb)
        assertTrue(runCatching { BackupManager.restore(ctx, ByteArrayInputStream(bad)) }.isFailure)
        assertTrue(db.listNotebooks().isEmpty())
    }

    @Test fun interruptedRecordingsAreRepaired() {
        val nb = db.createNotebook("N", PageTemplate.LINED)
        fakeRecording(nb, finished = false)
        AudioFiles.repairInterrupted(ctx, activeUuid = null)
        val r = db.listRecordings(nb).single()
        assertTrue(r.finished)
        assertFalse(r.segments.last().isOpen)
    }

    // ------------------------------------------------------------------ the recording service

    @Test fun serviceRecordsPausesAndStops() {
        val nb = db.createNotebook("Live", PageTemplate.LINED)
        val page = db.listPages(nb).first().uuid
        val controller = Robolectric.buildService(RecordingService::class.java,
            Intent(ctx, RecordingService::class.java).setAction("start").putExtra("notebook", nb).putExtra("page", page)).create()
        controller.startCommand(0, 1)
        val st = RecordingService.state.value
        assertTrue(st.active); assertEquals(nb, st.notebookId)
        val rec = db.listRecordings(nb).single()
        assertFalse(rec.finished); assertEquals(page, rec.pageUuid)

        controller.withIntent(Intent(ctx, RecordingService::class.java).setAction("pause")).startCommand(0, 2)
        assertTrue(RecordingService.state.value.paused)
        controller.withIntent(Intent(ctx, RecordingService::class.java).setAction("resume")).startCommand(0, 3)
        assertEquals(2, RecordingService.state.value.segments.size)
        controller.withIntent(Intent(ctx, RecordingService::class.java).setAction("stop")).startCommand(0, 4)
        assertFalse(RecordingService.state.value.active)
        runBlocking { DbWriter.read { } } // let the final save land
        val done = db.listRecordings(nb).single()
        assertTrue(done.finished)
        assertEquals(2, done.segments.size)
        assertTrue(done.segments.none { it.isOpen })
    }
}
