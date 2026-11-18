package com.onyxnotes

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.PointCodec
import com.onyxnotes.data.Stroke
import com.onyxnotes.export.PdfExporter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class SubNotebookTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks") }

    private fun addStroke(notebookId: Long) {
        val page = db.listPages(notebookId).first()
        db.insertStrokes(notebookId, listOf(Stroke(IdGen.next(), page.id, PenType.BALLPOINT, Color.BLACK, 3f, floatArrayOf(1f, 2f, .5f, 3f, 4f, .5f))))
    }

    private fun strokeCount(notebookId: Long) = db.listPages(notebookId).sumOf { db.loadStrokes(it.id).size }

    @Test fun subNotebooksAreListedInOrderAndNotInLibrary() {
        val physics = db.createNotebook("Physics", PageTemplate.LINED)
        val mech = db.createNotebook("Mechanics", PageTemplate.GRID, physics)
        val optics = db.createNotebook("Optics", PageTemplate.GRID, physics)
        val waves = db.createNotebook("Waves", PageTemplate.GRID, physics)

        assertEquals(listOf("Physics"), db.listNotebooks().map { it.title })
        assertEquals(listOf(mech, optics, waves), db.listChildren(physics).map { it.id })
        assertEquals(3, db.getNotebook(physics)!!.childCount)
        assertEquals(1, db.getNotebook(mech)!!.pageCount) // each sub-notebook gets its own first page

        db.moveNotebook(db.getNotebook(waves)!!, -1)
        assertEquals(listOf("Mechanics", "Waves", "Optics"), db.listChildren(physics).map { it.title })
        db.moveNotebook(db.getNotebook(mech)!!, -1) // already first: no-op
        assertEquals("Mechanics", db.listChildren(physics).first().title)
    }

    @Test fun nestingAncestryAndSubtree() {
        val a = db.createNotebook("A", PageTemplate.BLANK)
        val b = db.createNotebook("B", PageTemplate.BLANK, a)
        val c = db.createNotebook("C", PageTemplate.BLANK, b)
        val d = db.createNotebook("D", PageTemplate.BLANK, a)
        assertEquals(listOf("A", "B", "C"), db.ancestry(c).map { it.title })
        assertEquals(listOf("A", "B", "C", "D"), db.subtree(db.getNotebook(a)!!).map { it.title })
        assertNull(db.getNotebook(a)!!.parentId)
        assertEquals(b, db.getNotebook(c)!!.parentId)
        assertEquals(a, db.getNotebook(d)!!.parentId)
    }

    @Test fun deletingNotebookDeletesAllSubNotebooksAndInk() {
        val a = db.createNotebook("A", PageTemplate.BLANK)
        val b = db.createNotebook("B", PageTemplate.BLANK, a)
        val c = db.createNotebook("C", PageTemplate.BLANK, b)
        addStroke(c); addStroke(b)
        val other = db.createNotebook("Other", PageTemplate.BLANK); addStroke(other)
        db.deleteNotebook(a)
        val (nbs, pages, strokes) = db.totals()
        assertEquals(1, nbs); assertEquals(1, pages); assertEquals(1, strokes)
    }

    @Test fun writingInSubNotebookMarksParentsUpdated() {
        val a = db.createNotebook("A", PageTemplate.BLANK)
        val b = db.createNotebook("B", PageTemplate.BLANK, a)
        val c = db.createNotebook("C", PageTemplate.BLANK, b)
        db.writableDatabase.execSQL("UPDATE notebooks SET updated_at = 1")
        addStroke(c)
        assertTrue(db.getNotebook(a)!!.updatedAt > 1)
        assertTrue(db.getNotebook(b)!!.updatedAt > 1)
    }

    /** Creates a database exactly as version 1 of the app did. */
    private fun createV1Database(file: java.io.File) {
        file.parentFile?.mkdirs(); file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { v1 ->
            v1.execSQL("CREATE TABLE notebooks (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL UNIQUE, title TEXT NOT NULL, template INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            v1.execSQL("CREATE TABLE pages (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL UNIQUE, notebook_id INTEGER NOT NULL REFERENCES notebooks(id) ON DELETE CASCADE, position INTEGER NOT NULL, template INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            v1.execSQL("CREATE INDEX idx_pages_notebook ON pages(notebook_id, position)")
            v1.execSQL("CREATE TABLE strokes (id INTEGER PRIMARY KEY, page_id INTEGER NOT NULL REFERENCES pages(id) ON DELETE CASCADE, pen INTEGER NOT NULL, color INTEGER NOT NULL, width REAL NOT NULL, points BLOB NOT NULL, created_at INTEGER NOT NULL)")
            v1.execSQL("CREATE INDEX idx_strokes_page ON strokes(page_id)")
            v1.execSQL("INSERT INTO notebooks VALUES (1, 'uuid-old', 'Old notes', 1, 100, 200)")
            v1.execSQL("INSERT INTO pages VALUES (1, 'page-old', 1, 0, 1, 100, 200)")
            v1.insertOrThrow("strokes", null, ContentValues().apply {
                put("id", 42L); put("page_id", 1L); put("pen", 1); put("color", Color.RED); put("width", 4.0)
                put("points", PointCodec.encode(floatArrayOf(10f, 10f, 1f, 20f, 20f, 1f))); put("created_at", 150L)
            })
            v1.version = 1
        }
    }

    @Test fun upgradingFromVersion1KeepsAllNotes() {
        createV1Database(ctx.getDatabasePath("legacy.db"))
        val upgraded = NotesDatabase(ctx, "legacy.db")
        try {
            val nb = upgraded.listNotebooks().single()
            assertEquals("Old notes", nb.title)
            assertNull(nb.parentId)
            assertEquals(1, upgraded.loadStrokes(upgraded.listPages(nb.id).single().id).size)
            assertEquals(nb.createdAt, nb.datedAt)               // v3: date starts as creation date
            assertNull(upgraded.listPages(nb.id).single().docId) // v3: ordinary page
            assertEquals(1872f, upgraded.listPages(nb.id).single().height) // v4: old pages stay 3:4
            assertEquals(com.onyxnotes.data.BackgroundStyle(), upgraded.listPages(nb.id).single().style) // v5: same look
            assertTrue(upgraded.listRecordings(nb.id).isEmpty()) // v6: recordings table exists
            val child = upgraded.createNotebook("New topic", PageTemplate.LINED, nb.id)
            assertEquals(listOf(child), upgraded.listChildren(nb.id).map { it.id })
            upgraded.deleteNotebook(nb.id)
            assertEquals(0, upgraded.totals().first)
        } finally {
            upgraded.close()
        }
    }

    @Test fun backupAndRestoreKeepTheTree() {
        val a = db.createNotebook("Physics", PageTemplate.LINED)
        val b = db.createNotebook("Mechanics", PageTemplate.GRID, a)
        val c = db.createNotebook("Optics", PageTemplate.GRID, a)
        val d = db.createNotebook("Lenses", PageTemplate.DOTS, c)
        db.moveNotebook(db.getNotebook(c)!!, -1) // Optics before Mechanics
        addStroke(d); addStroke(b)

        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(a)
        assertEquals(0, db.totals().first)

        val r = BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(4, r.added)
        val physics = db.listNotebooks().single()
        assertEquals(listOf("Optics", "Mechanics"), db.listChildren(physics.id).map { it.title })
        val optics = db.listChildren(physics.id).first()
        val lenses = db.listChildren(optics.id).single()
        assertEquals("Lenses", lenses.title)
        assertEquals(1, strokeCount(lenses.id))
        assertEquals(1, strokeCount(db.listChildren(physics.id)[1].id))
    }

    @Test fun restoringNewerParentKeepsLocalOnlySubNotebooks() {
        val a = db.createNotebook("Topic", PageTemplate.BLANK)
        addStroke(a)
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()

        // Locally: a new sub-notebook with work in it, and the parent looks older than the backup.
        val local = db.createNotebook("Local only", PageTemplate.BLANK, a)
        addStroke(local)
        db.writableDatabase.execSQL("UPDATE notebooks SET updated_at = 1 WHERE id = $a")

        val r = BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(1, r.updated)
        assertEquals(listOf("Local only"), db.listChildren(a).map { it.title })
        assertEquals(1, strokeCount(local))
        assertEquals(1, strokeCount(a))
    }

    @Test fun oldVersion1BackupsStillRestore() {
        val file = java.io.File(ctx.cacheDir, "v1-backup.db")
        createV1Database(file)
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("onyxnotes.db")); z.write(file.readBytes()); z.closeEntry()
            }
        }.toByteArray()
        val r = BackupManager.restore(ctx, ByteArrayInputStream(zip))
        assertEquals(1, r.added)
        val nb = db.listNotebooks().single()
        assertEquals("Old notes", nb.title)
        assertEquals(1, strokeCount(nb.id))
    }

    @Test fun pdfZipMirrorsTheTree() {
        db.createNotebook("physics", PageTemplate.LINED) // older notebook with a clashing name
        Thread.sleep(5)
        val a = db.createNotebook("Physics", PageTemplate.LINED)
        db.createNotebook("Mechanics", PageTemplate.GRID, a)
        val c = db.createNotebook("Optics", PageTemplate.GRID, a)
        db.createNotebook("Lenses", PageTemplate.DOTS, c)
        val bytes = ByteArrayOutputStream().also { PdfExporter.writeAllAsZip(ctx, it) { nb, o -> o.write(nb.title.toByteArray()) } }.toByteArray()
        val names = ZipInputStream(ByteArrayInputStream(bytes)).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertEquals(
            setOf("Physics.pdf", "Physics/Mechanics.pdf", "Physics/Optics.pdf", "Physics/Optics/Lenses.pdf", "physics (2).pdf"),
            names.toSet()
        )
    }
}
