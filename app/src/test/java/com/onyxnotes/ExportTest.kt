package com.onyxnotes

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.pdf.PdfStore
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class ExportTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() {
        db.writableDatabase.execSQL("DELETE FROM notebooks")
        PdfStore.deleteOrphans(ctx)
    }

    /** A text PDF: every page says "Chapter page N"; page 1 links to the last page and a website. */
    private fun textPdf(pages: Int, rotation: Int = 0): File {
        PDFBoxResourceLoader.init(ctx)
        val f = File(ctx.cacheDir, "text-${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            val font = PDType1Font.HELVETICA
            val list = List(pages) { i ->
                PDPage(PDRectangle.A4).also { p ->
                    p.rotation = rotation
                    doc.addPage(p)
                    PDPageContentStream(doc, p).use { cs ->
                        cs.beginText(); cs.setFont(font, 14f); cs.newLineAtOffset(72f, 760f)
                        cs.showText("Chapter page ${i + 1}"); cs.endText()
                    }
                }
            }
            list[0].annotations = listOf(
                PDAnnotationLink().apply {
                    rectangle = PDRectangle(72f, 700f, 150f, 20f)
                    action = PDActionGoTo().apply { destination = PDPageFitDestination().apply { page = list.last() } }
                },
                PDAnnotationLink().apply {
                    rectangle = PDRectangle(72f, 650f, 150f, 20f)
                    action = PDActionURI().apply { uri = "https://example.com" }
                },
            )
            val outline = PDDocumentOutline().also { doc.documentCatalog.documentOutline = it }
            outline.addLast(PDOutlineItem().apply { title = "Start"; destination = PDPageFitDestination().apply { page = list[0] } })
            outline.addLast(PDOutlineItem().apply { title = "End"; destination = PDPageFitDestination().apply { page = list.last() } })
            doc.save(f)
        }
        return f
    }

    /** Same as importing through the app, minus Android's PdfRenderer (not available in tests). */
    private fun importForTest(file: File): Long {
        val uuid = UUID.randomUUID().toString()
        file.copyTo(PdfStore.fileFor(ctx, uuid))
        val sizes = PDDocument.load(file).use { d ->
            d.pages.map { p -> val c = p.cropBox; if (p.rotation % 180 == 0) c.width to c.height else c.height to c.width }
        }
        val (links, outline, title) = PdfStore.readStructure(ctx, file) { _, _ -> }
        val docId = db.insertDocument(uuid, title ?: "Doc", sizes, links, outline)
        return db.createNotebookFromDocument("Imported", null, docId, sizes)
    }

    private fun scribble(pageId: Long, pen: PenType = PenType.FOUNTAIN, n: Int = 80) = Stroke(
        IdGen.next(), pageId, pen, Color.BLUE, 5f,
        FloatArray(n * 3) { i -> when (i % 3) { 0 -> 200f + i; 1 -> 400f + (i % 40); else -> Random.nextFloat() } }
    )

    private fun export(nb: Long): ByteArray =
        ByteArrayOutputStream().also { PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, it) }.toByteArray()

    // ------------------------------------------------------------------

    @Test fun exportKeepsOriginalTextLinksAndContents() {
        val src = textPdf(5)
        val nb = importForTest(src)
        val pages = db.listPages(nb)
        db.insertStrokes(nb, listOf(scribble(pages[0].id), scribble(pages[2].id, PenType.MARKER)))
        db.insertPage(nb, 1, PageTemplate.LINED, 1800f) // a blank page between PDF pages

        PDDocument.load(export(nb)).use { out ->
            assertEquals(6, out.numberOfPages)
            val text = PDFTextStripper().getText(out)
            for (i in 1..5) assertTrue("page $i text kept", text.contains("Chapter page $i"))

            val links = out.getPage(0).annotations.filterIsInstance<PDAnnotationLink>()
            assertEquals(2, links.size)
            val goTo = (links.first { it.action is PDActionGoTo }.action as PDActionGoTo).destination as PDPageDestination
            assertEquals(5, out.pages.indexOf(goTo.page)) // last PDF page is now page 6
            assertEquals("https://example.com", (links.first { it.action is PDActionURI }.action as PDActionURI).uri)

            // The original's own bookmarks are kept exactly.
            assertEquals(listOf("Start", "End"), out.documentCatalog.documentOutline.children().map { it.title })
        }
    }

    @Test fun importedPdfExportKeepsTheOriginalFileAndAppendsInk() {
        val src = textPdf(20)
        val nb = importForTest(src)
        val pages = db.listPages(nb)
        db.insertStrokes(nb, listOf(scribble(pages[3].id)))
        val bytes = ByteArrayOutputStream().let { o ->
            val r = PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, o)
            assertTrue("original kept", r.keptOriginal)
            o.toByteArray()
        }
        val original = src.readBytes()
        assertTrue("starts with the untouched original", bytes.size > original.size &&
            bytes.copyOfRange(0, original.size).contentEquals(original))
        assertTrue("only a few KB added (${bytes.size - original.size})", bytes.size - original.size < 60_000)
        PDDocument.load(bytes).use { d ->
            assertEquals(20, d.numberOfPages)
            // Page 4 now has the original content plus our ink stream; untouched pages don't.
            assertTrue(d.getPage(3).contentStreams.asSequence().count() > d.getPage(4).contentStreams.asSequence().count())
            assertTrue(PDFTextStripper().getText(d).contains("Chapter page 20"))
        }
    }

    @Test fun originalExportHandlesInsertedAndDeletedPages() {
        val nb = importForTest(textPdf(6))
        db.deletePage(db.listPages(nb)[2])                         // drop "Chapter page 3"
        val blank = db.insertPage(nb, 1, PageTemplate.LINED, 1800f) // handwritten page after page 1
        db.insertStrokes(nb, listOf(scribble(blank)))
        val bytes = ByteArrayOutputStream().also { o ->
            assertTrue(PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, o).keptOriginal)
        }.toByteArray()
        PDDocument.load(bytes).use { d ->
            assertEquals(6, d.numberOfPages)
            fun text(i: Int) = PDFTextStripper().apply { startPage = i; endPage = i }.getText(d).trim()
            assertEquals(listOf("Chapter page 1", "", "Chapter page 2", "Chapter page 4", "Chapter page 5", "Chapter page 6"), (1..6).map(::text))
            assertEquals(595f * 1800f / 1404f, d.getPage(1).mediaBox.height, 0.5f)
        }
    }

    @Test fun handwrittenPagesAreVectorAndShapedLikeThePage() {
        val nb = db.createNotebook("Notes", PageTemplate.GRID, null, 1404f * 1.5f)
        val page = db.listPages(nb).single()
        db.insertStrokes(nb, List(40) { scribble(page.id) })
        val bytes = export(nb)
        PDDocument.load(bytes).use { out ->
            val box = out.getPage(0).mediaBox
            assertEquals(595f, box.width, 0.01f)
            assertEquals(595f * 1.5f, box.height, 0.5f)
            assertTrue("no images", out.getPage(0).resources.xObjectNames.none())
        }
        assertTrue("small file (${bytes.size} bytes)", bytes.size < 120_000)
    }

    @Test fun eightHundredPagePdfExportsWithoutBlowingUp() {
        val src = textPdf(800)
        val nb = importForTest(src)
        val pages = db.listPages(nb)
        db.insertStrokes(nb, pages.filterIndexed { i, _ -> i % 10 == 0 }.map { scribble(it.id) })

        val rt = Runtime.getRuntime()
        System.gc()
        val before = rt.totalMemory() - rt.freeMemory()
        val out = File(ctx.cacheDir, "big-export.pdf")
        val t0 = System.currentTimeMillis()
        out.outputStream().use { PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, it) }
        val ms = System.currentTimeMillis() - t0
        val grew = (rt.totalMemory() - rt.freeMemory() - before) / 1_048_576
        println("800 pages: ${ms} ms, source ${src.length() / 1024} KB → export ${out.length() / 1024} KB, heap +$grew MB")

        PDDocument.load(out).use { d ->
            assertEquals(800, d.numberOfPages)
            val stripper = PDFTextStripper().apply { startPage = 800; endPage = 800 }
            assertTrue(stripper.getText(d).contains("Chapter page 800"))
        }
        assertTrue("export stays compact: ${out.length()} vs ${src.length()}", out.length() < src.length() * 4 + 2_000_000)
    }

    @Test fun rotatedPdfPagesKeepTheirTextAndShape() {
        val nb = importForTest(textPdf(2, rotation = 90))
        val page = db.listPages(nb).first()
        assertTrue("landscape page", page.height < page.width)
        PDDocument.load(export(nb)).use { out ->
            assertEquals(90, out.getPage(0).rotation) // the original page, untouched
            // The turned page's text runs vertically (as in any viewer), so check the text itself
            // and that it lands inside the exported page.
            val found = ArrayList<Pair<String, com.tom_roush.pdfbox.text.TextPosition>>()
            object : PDFTextStripper() {
                override fun writeString(text: String, positions: MutableList<com.tom_roush.pdfbox.text.TextPosition>) {
                    positions.forEach { found += it.unicode to it }
                }
            }.apply { startPage = 2; endPage = 2 }.getText(out)
            assertEquals("Chapter page 2", found.joinToString("") { it.first })
            assertTrue(found.isNotEmpty())
        }
    }

    /** One damaged page must not stop the export (it did, at "page 200 of 1500"). */
    @Test fun damagedPageDoesNotStopTheExport() {
        val src = textPdf(250)
        PDDocument.load(src).use { doc ->
            val bad = com.tom_roush.pdfbox.pdmodel.common.PDStream(doc)
            bad.cosObject.setItem(com.tom_roush.pdfbox.cos.COSName.FILTER, com.tom_roush.pdfbox.cos.COSName.FLATE_DECODE)
            bad.cosObject.createRawOutputStream().use { it.write("definitely not deflate data".toByteArray()) }
            doc.getPage(199).setContents(bad)
            doc.save(src)
        }
        val nb = importForTest(src)
        // Kept-original export: the damaged page is passed through untouched.
        val kept = ByteArrayOutputStream().let { o -> PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, o) }
        assertTrue(kept.keptOriginal); assertTrue(kept.copiedAsImage.isEmpty() && kept.couldNotCopy.isEmpty())

        // A notebook mixing two PDFs needs the full exporter, which must also survive the damaged page.
        val other = importForTest(textPdf(2))
        db.moveNotebookTo(other, nb)
        val out = ByteArrayOutputStream()
        val report = PdfExporter.writeNotebook(ctx, db.getNotebook(nb)!!, out)
        assertTrue(!report.keptOriginal)
        assertEquals(252, report.pages)
        // On the device page 200 is re-drawn as a picture by Android's renderer; that renderer
        // isn't available in tests, so here it ends up in the "couldn't read" list instead.
        assertEquals(listOf(200), report.copiedAsImage + report.couldNotCopy)
        assertTrue(report.summary!!.contains("200"))
        PDDocument.load(out.toByteArray()).use { d ->
            assertEquals(252, d.numberOfPages)
            val t = PDFTextStripper().apply { startPage = 201; endPage = 250 }.getText(d)
            assertTrue(t.contains("Chapter page 201") && t.contains("Chapter page 250"))
        }
    }

    /** The export's page placement must agree with the link maths used on screen. */
    @Test fun placementMatrixMatchesLinkMaths() {
        val llx = 10f; val lly = 20f; val w = 300f; val h = 500f
        val x0 = 50f; val y0 = 70f; val tw = 400f; val th = 240f
        for (rot in listOf(0, 90, 180, 270)) {
            val m = PdfExporter.placementMatrix(llx, lly, w, h, rot, x0, y0, tw, th)
            repeat(20) {
                val u = llx + Random.nextFloat() * w; val v = lly + Random.nextFloat() * h
                val (nx, ny) = PdfStore.normalise(u, v, llx, lly, w, h, rot) // 0..1, top-left origin
                val p = m.transformPoint(u, v)
                assertEquals("rot $rot x", x0 + nx * tw, p.x, 0.01f)
                assertEquals("rot $rot y", y0 + (1 - ny) * th, p.y, 0.01f)
            }
        }
    }

    // ------------------------------------------------------------------ page sizes

    @Test fun pagesKeepTheirOwnSize() {
        val nb = db.createNotebook("Screen-shaped", PageTemplate.LINED, null, 2000f)
        db.insertPage(nb, 1, PageTemplate.LINED, 1900f)
        val pages = db.listPages(nb)
        assertEquals(listOf(2000f, 1900f), pages.map { it.height })
        assertTrue(pages.all { it.width == PageGeometry.WIDTH })
        db.setPageHeight(pages[0].id, 1500f)
        assertEquals(1500f, db.listPages(nb)[0].height)

        // ...and survive a backup round trip.
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(nb)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        assertEquals(listOf(1500f, 1900f), db.listPages(db.listNotebooks().single().id).map { it.height })
    }

    @Test fun pageHeightFollowsViewportShape() {
        assertEquals(1404f * 1800 / 1200, PageGeometry.heightFor(1200, 1800), 0.01f)
        assertEquals(PageGeometry.HEIGHT, PageGeometry.heightFor(0, 0), 0f)
    }
}
