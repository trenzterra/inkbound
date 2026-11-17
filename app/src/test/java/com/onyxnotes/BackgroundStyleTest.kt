package com.onyxnotes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.BackgroundStyle
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.ink.PageRenderer
import com.onyxnotes.pdf.PdfStore
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundStyleTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks"); PdfStore.deleteOrphans(ctx) }

    private fun render(t: PageTemplate, s: BackgroundStyle): Bitmap =
        Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).also { PageRenderer.drawBackground(Canvas(it), t, 400f, 400f, s) }

    private fun grey(b: Bitmap, x: Int, y: Int) = Color.red(b.getPixel(x, y))
    private fun assertNear(expected: Int, actual: Int, tolerance: Int) =
        assertTrue("expected $expected ± $tolerance, was $actual", kotlin.math.abs(expected - actual) <= tolerance)

    @Test fun gridUsesSpacingWidthAndShade() {
        val b = render(PageTemplate.GRID, BackgroundStyle(spacing = 100f, lineWidth = 6f, shade = 0x50))
        assertNear(0x50, grey(b, 100, 50), 8)  // vertical line at x = 100
        assertNear(0x50, grey(b, 102, 50), 8)  // 6 units wide → still on the line
        assertNear(0x50, grey(b, 50, 200), 8)  // horizontal line at y = 200
        assertEquals(0xFF, grey(b, 50, 50))      // between lines: paper
        assertEquals(0xFF, grey(b, 106, 50))     // just past the line's width
    }

    @Test fun dotPitchAndSize() {
        val b = render(PageTemplate.DOTS, BackgroundStyle(spacing = 80f, lineWidth = 4f, shade = BackgroundStyle.SHADE_DARK))
        assertTrue(grey(b, 160, 240) < 0x80)                 // dot centre at a multiple of 80
        assertTrue(grey(b, 164, 240) < 0xD0)                 // radius 4 × 1.75 = 7 units
        assertEquals(0xFF, grey(b, 120, 240))                // halfway between dots
    }

    @Test fun linedSpacingFollowsStyle() {
        val b = render(PageTemplate.LINED, BackgroundStyle(spacing = 50f, lineWidth = 2f, shade = 0xB8))
        assertNear(0xB8, grey(b, 300, 100), 10)   // first line at 2 × spacing
        assertNear(0xB8, grey(b, 300, 150), 10)
        assertEquals(0xFF, grey(b, 300, 125))
    }

    @Test fun pageAndNotebookBackgrounds() {
        val nb = db.createNotebook("N", PageTemplate.LINED)
        assertEquals(BackgroundStyle(), db.listPages(nb).single().style) // default = the previous look
        val p2 = db.insertPage(nb, 1, PageTemplate.GRID, 1872f, BackgroundStyle(40f, 1f, BackgroundStyle.SHADE_LIGHT))
        assertEquals(BackgroundStyle(40f, 1f, BackgroundStyle.SHADE_LIGHT), db.listPages(nb)[1].style)

        val custom = BackgroundStyle(90f, 3f, BackgroundStyle.SHADE_BLACK)
        db.setPageBackground(p2, PageTemplate.DOTS, custom)
        db.listPages(nb).let { assertEquals(PageTemplate.DOTS, it[1].template); assertEquals(custom, it[1].style); assertEquals(BackgroundStyle(), it[0].style) }

        // "All pages" changes handwritten pages but leaves PDF pages alone.
        val uuid = UUID.randomUUID().toString()
        PdfStore.fileFor(ctx, uuid).writeBytes(byteArrayOf(1))
        val doc = db.insertDocument(uuid, "d", listOf(595f to 842f), emptyMap(), emptyList())
        val pdfNb = db.createNotebookFromDocument("P", null, doc, listOf(595f to 842f))
        db.insertPage(pdfNb, 1, PageTemplate.LINED)
        db.setNotebookBackground(pdfNb, PageTemplate.GRID, custom)
        val pages = db.listPages(pdfNb)
        assertEquals(BackgroundStyle(), pages[0].style); assertEquals(PageTemplate.BLANK, pages[0].template)
        assertEquals(custom, pages[1].style); assertEquals(PageTemplate.GRID, pages[1].template)
    }

    @Test fun styleSurvivesBackupAndExport() {
        val custom = BackgroundStyle(75f, 3.25f, BackgroundStyle.SHADE_DARK)
        val nb = db.createNotebook("Styled", PageTemplate.GRID, null, 1872f, custom)
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(nb)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        val restored = db.listNotebooks().single()
        assertEquals(custom, db.listPages(restored.id).single().style)

        val pdf = ByteArrayOutputStream().also { PdfExporter.writeNotebook(ctx, restored, it) }.toByteArray()
        PDDocument.load(pdf).use { d ->
            val ops = String(d.getPage(0).contentStreams.next().toByteArray())
            assertTrue("line width 3.25 in PDF", ops.contains("3.25 w"))
            val g = "%.4f".format(0x8C / 255f).trimEnd('0')
            assertTrue("dark grey in PDF ($g)", ops.contains(g))
        }
    }
}
