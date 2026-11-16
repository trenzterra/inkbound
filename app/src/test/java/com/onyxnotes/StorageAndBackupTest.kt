package com.onyxnotes

import android.content.Context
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class StorageAndBackupTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() {
        db.writableDatabase.execSQL("DELETE FROM notebooks")
    }

    private fun stroke(pageId: Long, n: Int = 50, pen: PenType = PenType.FOUNTAIN) = Stroke(
        IdGen.next(), pageId, pen, Color.BLUE, 4f,
        FloatArray(n * 3) { i -> when (i % 3) { 0 -> 100f + i; 1 -> 200f + i / 2f; else -> 0.5f } }
    )

    @Test fun pointCodecRoundTrip() {
        val pts = floatArrayOf(1f, 2f, 0.1f, 1404f, 1872f, 1f, -0.5f, 3.25f, 0f)
        assertArrayEquals(pts, PointCodec.decode(PointCodec.encode(pts)), 0f)
    }

    @Test fun idsAreUniqueAndIncreasing() {
        val ids = List(10_000) { IdGen.next() }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids, ids.sorted())
    }

    @Test fun manyNotebooksAndPagesWithStrokes() {
        repeat(20) { n ->
            val id = db.createNotebook("NB $n", PageTemplate.GRID)
            repeat(30) { p -> db.insertPage(id, p + 1, PageTemplate.LINED) }
        }
        val list = db.listNotebooks()
        assertEquals(20, list.size)
        assertTrue(list.all { it.pageCount == 31 })

        val nb = list.first()
        val page = db.listPages(nb.id)[5]
        val strokes = List(100) { stroke(page.id) }
        db.insertStrokes(nb.id, strokes)
        val loaded = db.loadStrokes(page.id)
        assertEquals(100, loaded.size)
        assertArrayEquals(strokes[42].points, loaded[42].points, 0f)
        assertEquals(Color.BLUE, loaded[0].color)

        db.deleteStrokes(nb.id, strokes.take(10).map { it.id })
        assertEquals(90, db.loadStrokes(page.id).size)
    }

    @Test fun pageInsertAndDeleteKeepOrder() {
        val id = db.createNotebook("Order", PageTemplate.BLANK)
        val p2 = db.insertPage(id, 1, PageTemplate.BLANK)
        val p1b = db.insertPage(id, 1, PageTemplate.DOTS) // inserted between
        val pages = db.listPages(id)
        assertEquals(listOf(0, 1, 2), pages.map { it.position })
        assertEquals(p1b, pages[1].id)
        assertEquals(p2, pages[2].id)
        db.deletePage(pages[1])
        val after = db.listPages(id)
        assertEquals(listOf(0, 1), after.map { it.position })
        assertEquals(p2, after[1].id)
    }

    @Test fun deletingNotebookCascades() {
        val id = db.createNotebook("Gone", PageTemplate.BLANK)
        val page = db.listPages(id).first()
        db.insertStrokes(id, listOf(stroke(page.id)))
        db.deleteNotebook(id)
        assertEquals(0, db.totals().third)
        assertEquals(0, db.totals().second)
    }

    @Test fun backupContainsManifestAndRestoresIntoEmptyLibrary() {
        val id = db.createNotebook("Lecture", PageTemplate.LINED)
        db.insertPage(id, 1, PageTemplate.GRID)
        val pages = db.listPages(id)
        db.insertStrokes(id, List(25) { stroke(pages[0].id) } + List(5) { stroke(pages[1].id, pen = PenType.MARKER) })

        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        val entries = ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            generateSequence { z.nextEntry?.name }.toList()
        }
        assertTrue(entries.containsAll(listOf("manifest.json", "onyxnotes.db")))

        // Wipe and restore.
        db.deleteNotebook(id)
        assertEquals(0, db.totals().first)
        val r = BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(1, r.added)
        val restored = db.listNotebooks().single()
        assertEquals("Lecture", restored.title)
        val rPages = db.listPages(restored.id)
        assertEquals(2, rPages.size)
        assertEquals(PageTemplate.GRID, rPages[1].template)
        assertEquals(25, db.loadStrokes(rPages[0].id).size)
        assertEquals(PenType.MARKER, db.loadStrokes(rPages[1].id).first().pen)
    }

    @Test fun restoreMergesWithoutLosingLocalWork() {
        val keep = db.createNotebook("Only local", PageTemplate.BLANK)
        val shared = db.createNotebook("Shared", PageTemplate.BLANK)
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()

        // Edit "Shared" locally after the backup (local is now newer).
        Thread.sleep(5)
        val page = db.listPages(shared).first()
        db.insertStrokes(shared, listOf(stroke(page.id)))

        val r = BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(0, r.added)
        assertEquals(0, r.updated)
        assertEquals(2, r.skipped)
        assertEquals(1, db.loadStrokes(page.id).size) // newer local work kept
        assertTrue(db.listNotebooks().any { it.id == keep })
    }

    @Test fun restoreRejectsNonBackupFiles() {
        val r = runCatching { BackupManager.restore(ctx, ByteArrayInputStream("hello".toByteArray())) }
        assertTrue(r.isFailure)
    }

    @Test fun pdfFileNamesAreSafeAndUnique() {
        val used = HashSet<String>()
        val nb = db.listNotebooks().firstOrNull() ?: db.getNotebook(db.createNotebook("a/b:c?", PageTemplate.BLANK))!!
        val name = PdfExporter.fileNameFor(nb)
        assertTrue(!name.contains('/') && !name.contains(':') && name.endsWith(".pdf"))
        assertEquals("x", PdfExporter.uniqueName("", "x", used))
        assertEquals("X (2)", PdfExporter.uniqueName("", "X", used)) // case-insensitive clash
        assertEquals("x", PdfExporter.uniqueName("Physics/", "x", used)) // different folder
    }
}
