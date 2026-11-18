package com.onyxnotes

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.TextBox
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.ink.TextRenderer
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text layout
class TextBoxTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @Before fun init() { WorkManagerTestInitHelper.initializeTestWorkManager(ctx); PDFBoxResourceLoader.init(ctx) }
    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks") }

    private fun box(page: Long, text: String, y: Float = 100f) = TextBox(IdGen.next(), page, 60f, y, 1200f, text, 34f, Color.BLACK)

    @Test fun textBoxesAreSavedEditedAndDeleted() {
        val nb = db.createNotebook("Typed", PageTemplate.LINED)
        val page = db.listPages(nb).first().id
        val a = box(page, "Hello there")
        db.saveTexts(nb, listOf(a, box(page, "Second", 300f)))
        assertEquals(listOf("Hello there", "Second"), db.loadTexts(page).map { it.text })
        db.saveTexts(nb, listOf(a.copy(text = "Hello again", x = 80f)))
        val back = db.loadTexts(page).first { it.id == a.id }
        assertEquals("Hello again", back.text); assertEquals(80f, back.x)
        db.deleteTexts(nb, listOf(a.id))
        assertEquals(listOf("Second"), db.loadTexts(page).map { it.text })
        // Deleting the page removes its text.
        db.deletePage(db.listPages(nb).first())
        assertTrue(db.loadTexts(page).isEmpty())
    }

    @Test fun typedTextIsRealTextInExportedPdfs() {
        val nb = db.createNotebook("Typed", PageTemplate.LINED)
        val page = db.listPages(nb).first().id
        db.saveTexts(nb, listOf(box(page, "The quick brown fox jumps over the lazy dog"), box(page, "Café — naïve ✓", 400f)))
        val bytes = ByteArrayOutputStream().also { PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, it) }.toByteArray()
        PDDocument.load(bytes).use { d ->
            val text = PDFTextStripper().getText(d)
            assertTrue(text, text.contains("The quick brown fox"))
            assertTrue("unsupported characters don't stop the export: $text", text.contains("Caf"))
        }
    }

    @Test fun textBoxesAreBackedUpAndRestored() {
        val nb = db.createNotebook("Typed", PageTemplate.LINED)
        val page = db.listPages(nb).first().id
        db.saveTexts(nb, listOf(box(page, "Keep me")))
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(nb)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        val restored = db.listNotebooks().single()
        val texts = db.loadTexts(db.listPages(restored.id).first().id)
        assertEquals("Keep me", texts.single().text)
        assertEquals(34f, texts.single().size)
    }

    @Test fun longTextIsSplitBetweenLines() {
        val text = (1..80).joinToString(" ") { "word$it" }
        val (all, none) = TextRenderer.split(text, 34f, 1200f, 100_000f)
        assertEquals(text, all); assertNull(none)
        val (first, rest) = TextRenderer.split(text, 34f, 600f, 200f)
        assertTrue(first.isNotEmpty() && rest != null)
        assertTrue(TextRenderer.layout(first, 34f, 600f).height <= 200)
        assertEquals("nothing lost or repeated", text.split(" "), (first + " " + rest).split(Regex("\\s+")))
    }
}
