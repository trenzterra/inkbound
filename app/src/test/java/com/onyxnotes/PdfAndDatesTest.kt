package com.onyxnotes

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotebookSort
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.OutlineEntry
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PdfLink
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.pdf.PdfStore
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PdfAndDatesTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() {
        db.writableDatabase.execSQL("DELETE FROM notebooks")
        PdfStore.deleteOrphans(ctx)
    }

    // ------------------------------------------------------------------ dates & sorting

    @Test fun reDatingAndSortOrders() {
        val a = db.createNotebook("Banana", PageTemplate.BLANK)
        val b = db.createNotebook("apple", PageTemplate.BLANK)
        val c = db.createNotebook("Cherry", PageTemplate.BLANK)
        db.setNotebookDate(a, 1_000L); Thread.sleep(3)   // oldest
        db.setNotebookDate(b, 3_000L); Thread.sleep(3)   // newest
        db.setNotebookDate(c, 2_000L)
        assertEquals(1_000L, db.getNotebook(a)!!.datedAt)
        assertEquals(listOf("apple", "Cherry", "Banana"), db.listNotebooks(NotebookSort.DATE_NEW).map { it.title })
        assertEquals(listOf("Banana", "Cherry", "apple"), db.listNotebooks(NotebookSort.DATE_OLD).map { it.title })
        assertEquals(listOf("apple", "Banana", "Cherry"), db.listNotebooks(NotebookSort.NAME).map { it.title })
        assertEquals("Cherry", db.listNotebooks(NotebookSort.RECENT).first().title) // re-dated last
    }

    @Test fun subNotebooksCanBeReDatedAndSorted() {
        val p = db.createNotebook("Course", PageTemplate.BLANK)
        val w1 = db.createNotebook("Week 1", PageTemplate.BLANK, p)
        val w2 = db.createNotebook("Week 2", PageTemplate.BLANK, p)
        db.setNotebookDate(w1, 5_000L); db.setNotebookDate(w2, 4_000L)
        assertEquals(listOf("Week 1", "Week 2"), db.listChildren(p).map { it.title }) // manual order kept
        assertEquals(listOf("Week 2", "Week 1"), db.listChildren(p, NotebookSort.DATE_OLD).map { it.title })
    }

    @Test fun newNotebooksAreDatedToday() {
        val before = System.currentTimeMillis()
        val nb = db.getNotebook(db.createNotebook("x", PageTemplate.BLANK))!!
        assertTrue(nb.datedAt >= before)
    }

    // ------------------------------------------------------------------ link geometry

    @Test fun linkCoordinatesFollowPageRotation() {
        // A point 10% from the left and 20% from the bottom of an unrotated 100x200 page.
        fun n(rot: Int) = PdfStore.normalise(10f, 40f, 0f, 0f, 100f, 200f, rot)
        assertPair(0.1f, 0.8f, n(0))     // top-left origin
        assertPair(0.2f, 0.1f, n(90))    // page turned clockwise
        assertPair(0.9f, 0.2f, n(180))
        assertPair(0.8f, 0.9f, n(270))
        // Crop box offset is honoured.
        assertPair(0f, 1f, PdfStore.normalise(50f, 50f, 50f, 50f, 100f, 100f, 0))
    }

    private fun assertPair(x: Float, y: Float, p: Pair<Float, Float>) {
        assertEquals(x, p.first, 1e-4f); assertEquals(y, p.second, 1e-4f)
    }

    // ------------------------------------------------------------------ reading a real PDF

    /** Builds a 3-page PDF: page 1 links to page 3 and to a website; the outline has 2 entries. */
    private fun samplePdf(): File {
        val f = File(ctx.cacheDir, "sample-${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            val pages = List(3) { PDPage(PDRectangle(600f, 800f)).also(doc::addPage) }
            val toPage3 = PDAnnotationLink().apply {
                rectangle = PDRectangle(60f, 700f, 120f, 20f) // x, y, w, h (bottom-left origin)
                action = PDActionGoTo().apply { destination = PDPageFitDestination().apply { page = pages[2] } }
            }
            val web = PDAnnotationLink().apply {
                rectangle = PDRectangle(300f, 100f, 200f, 40f)
                action = PDActionURI().apply { uri = "https://example.com/notes" }
            }
            val direct = PDAnnotationLink().apply { // link with /Dest instead of an action
                rectangle = PDRectangle(0f, 0f, 60f, 60f)
                destination = PDPageFitDestination().apply { page = pages[1] }
            }
            pages[0].annotations = listOf(toPage3, web, direct)
            val outline = PDDocumentOutline()
            doc.documentCatalog.documentOutline = outline
            val ch1 = PDOutlineItem().apply { title = "Chapter 1"; destination = PDPageFitDestination().apply { page = pages[0] } }
            val sec = PDOutlineItem().apply { title = "Section 1.1"; destination = PDPageFitDestination().apply { page = pages[2] } }
            outline.addLast(ch1); ch1.addLast(sec)
            doc.documentInformation.title = "Sample Lecture"
            doc.save(f)
        }
        return f
    }

    @Test fun readsLinksOutlineAndTitleFromPdf() {
        val (links, outline, title) = PdfStore.readStructure(ctx, samplePdf()) { _, _ -> }
        assertEquals("Sample Lecture", title)
        val page1 = links[0]!!
        assertEquals(3, page1.size)
        val internal = page1.first { it.targetPage == 2 }
        assertEquals(0.1f, internal.left, 1e-3f)
        assertEquals(0.3f, internal.right, 1e-3f)       // x 60 + width 120 = 180 of 600
        assertEquals(1f - 720f / 800f, internal.top, 1e-3f)
        assertEquals(1f - 700f / 800f, internal.bottom, 1e-3f)
        assertEquals("https://example.com/notes", page1.single { it.uri != null }.uri)
        assertEquals(1, page1.single { it.uri == null && it.targetPage == 1 }.targetPage)
        assertNull(links[1]); assertNull(links[2])
        assertEquals(listOf(OutlineEntry(0, "Chapter 1", 0), OutlineEntry(1, "Section 1.1", 2)), outline)
    }

    @Test fun brokenPdfStillGivesEmptyStructure() {
        val f = File(ctx.cacheDir, "broken.pdf").apply { writeText("not a pdf") }
        val (links, outline, title) = PdfStore.readStructure(ctx, f) { _, _ -> }
        assertTrue(links.isEmpty()); assertTrue(outline.isEmpty()); assertNull(title)
    }

    // ------------------------------------------------------------------ PDF notebooks, backup, cleanup

    private fun importFake(parent: Long? = null): Pair<Long, String> {
        val uuid = UUID.randomUUID().toString()
        PdfStore.fileFor(ctx, uuid).writeBytes("%PDF-fake-$uuid".toByteArray())
        val docId = db.insertDocument(
            uuid, "Lecture", listOf(595f to 842f, 595f to 842f, 842f to 595f),
            mapOf(0 to listOf(PdfLink(0.1f, 0.1f, 0.3f, 0.15f, 2, null), PdfLink(0.5f, 0.5f, 0.9f, 0.6f, null, "https://x.org"))),
            listOf(OutlineEntry(0, "Intro", 0), OutlineEntry(0, "Results", 2)),
        )
        return db.createNotebookFromDocument("Lecture", parent, docId, listOf(595f to 842f, 595f to 842f, 842f to 595f)) to uuid
    }

    @Test fun pdfNotebookPagesPointAtPdfPages() {
        val (nb, _) = importFake()
        val pages = db.listPages(nb)
        assertEquals(listOf(0, 1, 2), pages.map { it.docPage })
        val docId = pages[0].docId!!
        assertTrue(pages.all { it.docId == docId })
        assertEquals(2, db.docLinks(docId, 0).size)
        assertEquals(842f to 595f, db.docPageSize(docId, 2))
        assertEquals(listOf("Intro", "Results"), db.docOutline(docId).map { it.title })
        // A page added to a PDF notebook is an ordinary blank page.
        db.insertPage(nb, 1, PageTemplate.LINED)
        assertNull(db.listPages(nb)[1].docId)
        assertEquals(2, db.listPages(nb)[3].docPage) // later PDF pages keep their PDF page numbers
    }

    @Test fun pdfPlacementFitsAndCentres() {
        val r = PdfStore.placement(842f, 595f) // landscape on a portrait page
        assertEquals(0f, r.left, 0.01f); assertEquals(1404f, r.right, 0.01f)
        assertEquals(1872f / 2f, r.centerY(), 0.01f)
        assertEquals(842f / 595f, r.width() / r.height(), 0.001f)
    }

    @Test fun deletingPdfNotebookRemovesItsFile() {
        val (nb, uuid) = importFake()
        val other = importFake()
        db.deleteNotebook(nb)
        PdfStore.deleteOrphans(ctx)
        assertFalse(PdfStore.fileFor(ctx, uuid).exists())
        assertTrue(PdfStore.fileFor(ctx, other.second).exists())
        assertEquals(1, db.listDocuments().size)
    }

    @Test fun backupCarriesPdfFilesLinksAndDates() {
        val (nb, uuid) = importFake()
        db.setNotebookDate(nb, 123_456L)
        val page = db.listPages(nb)[2]
        db.insertStrokes(nb, listOf(Stroke(IdGen.next(), page.id, PenType.MARKER, Color.YELLOW, 20f, floatArrayOf(1f, 1f, .5f, 9f, 9f, .5f))))
        val original = PdfStore.fileFor(ctx, uuid).readBytes()

        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(nb); PdfStore.deleteOrphans(ctx)
        assertFalse(PdfStore.fileFor(ctx, uuid).exists())

        val r = BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(1, r.added)
        val restored = db.listNotebooks().single()
        assertEquals(123_456L, restored.datedAt)
        val pages = db.listPages(restored.id)
        val docId = pages[0].docId!!
        assertArrayEquals(original, PdfStore.fileFor(ctx, uuid).readBytes())
        assertEquals(uuid, db.getDocument(docId)!!.uuid)
        assertEquals(2, db.docLinks(docId, 0).size)
        assertEquals(2, db.docOutline(docId).size)
        assertEquals(1, db.loadStrokes(pages[2].id).size)

        // Restoring again doesn't duplicate the PDF.
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(1, db.listDocuments().size)
    }

    @Test fun restoreIgnoresUnsafeZipPaths() {
        val zip = ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { z ->
                val dbBytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
                // copy the real db entry
                java.util.zip.ZipInputStream(ByteArrayInputStream(dbBytes)).use { src ->
                    while (true) {
                        val e = src.nextEntry ?: break
                        z.putNextEntry(java.util.zip.ZipEntry(e.name)); src.copyTo(z); z.closeEntry()
                    }
                }
                z.putNextEntry(java.util.zip.ZipEntry("documents/../../evil.pdf")); z.write(1); z.closeEntry()
            }
        }.toByteArray()
        BackupManager.restore(ctx, ByteArrayInputStream(zip))
        assertFalse(File(ctx.filesDir, "evil.pdf").exists())
        assertFalse(File(ctx.cacheDir, "evil.pdf").exists())
    }
}
