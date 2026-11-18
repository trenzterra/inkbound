package com.onyxnotes.export

import android.content.Context
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.Page
import com.onyxnotes.data.Stroke
import com.onyxnotes.pdf.PageComposer
import com.onyxnotes.pdf.PdfStore
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.util.Matrix
import java.io.OutputStream

/**
 * Export for the common "I imported a big PDF and wrote on it" case.
 *
 * Instead of copying every page into a new file, the original PDF is kept **byte for byte** and
 * only the changes are appended at the end (a standard PDF "incremental update"): a stream of
 * vector ink for each page you wrote on, any handwritten pages you inserted, and the new page
 * order. So:
 *
 *  * time and memory depend on how much you wrote, not on the size of the PDF;
 *  * pages are never decoded, so damaged pages that some tools can't read are passed through as-is;
 *  * text, links, bookmarks, forms and images stay exactly as in the original.
 *
 * Applies when every exported page is either a page of one imported PDF (each used at most once,
 * in any order, with any pages left out) or a handwritten page.
 */
internal object OriginalPdfExport {

    /** The imported document all PDF pages come from, or null if this export can't be done this way. */
    fun documentFor(pages: List<Page>): Long? {
        val docIds = pages.mapNotNull { it.docId }.toSet()
        if (docIds.size != 1) return null
        val docPages = pages.filter { it.docId != null }.map { it.docPage }
        if (docPages.size != docPages.toSet().size) return null // a PDF page used twice
        return docIds.single()
    }

    /**
     * Writes the export to [out]. Returns false (having written nothing) if the original file
     * can't be used this way (missing, encrypted…); the caller then uses the full exporter.
     */
    fun write(c: Context, docId: Long, pages: List<Page>, out: OutputStream, progress: (Int, Int) -> Unit): Boolean {
        val db = NotesDatabase.get(c)
        val uuid = db.getDocument(docId)?.uuid ?: return false
        val file = PdfStore.fileFor(c, uuid)
        if (!file.exists()) return false
        PDFBoxResourceLoader.init(c.applicationContext)
        PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            if (doc.isEncrypted) return false
            val n = doc.numberOfPages
            if (pages.any { it.docId == docId && it.docPage >= n }) return false
            val painter = PdfInkPainter()
            val outPages = ArrayList<PDPage>(pages.size)
            pages.forEachIndexed { i, page ->
                val strokes = db.loadStrokes(page.id)
                val texts = db.loadTexts(page.id)
                outPages += if (page.docId == docId) {
                    doc.getPage(page.docPage).also { if (strokes.isNotEmpty() || texts.isNotEmpty()) addInk(c, doc, it, page, strokes, painter, texts) }
                } else {
                    handwrittenPage(doc, page, strokes, painter, texts)
                }
                progress(i + 1, pages.size)
            }
            setPageOrder(doc, outPages)
            doc.saveIncremental(out)
        }
        return true
    }

    /** Appends a stream of vector ink to an original page, positioned exactly as on screen. */
    private fun addInk(c: Context, doc: PDDocument, pd: PDPage, page: Page, strokes: List<Stroke>, painter: PdfInkPainter,
                       texts: List<com.onyxnotes.data.TextBox> = emptyList()) {
        val rect = PageComposer.pdfRect(c, page) ?: return
        val dict = pd.cosObject

        // Use our own copy of the page's resources (which may be shared with other pages or
        // inherited) so adding the ink's transparency settings never affects anything else.
        val res = COSDictionary().apply { pd.resources?.cosObject?.let { addAll(it) } }
        (res.getDictionaryObject(COSName.EXT_G_STATE) as? COSDictionary)?.let { g ->
            res.setItem(COSName.EXT_G_STATE, COSDictionary().apply { addAll(g) })
        }
        pd.resources = PDResources(res)

        // A fresh /Contents array that refers to the original streams (they stay untouched).
        val contents = COSArray()
        when (val raw = dict.getItem(COSName.CONTENTS)) {
            null -> {}
            else -> when (val obj = dict.getDictionaryObject(COSName.CONTENTS)) {
                is COSArray -> for (i in 0 until obj.size()) contents.add(obj.get(i))
                is COSStream -> contents.add(raw)
                else -> {}
            }
        }
        dict.setItem(COSName.CONTENTS, contents)

        // resetContext = true wraps the original content in q … Q so its graphics state can't
        // shift our ink.
        PDPageContentStream(doc, pd, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            val crop = pd.cropBox
            // page units → 0..1 of the PDF page (bottom-up) → the page's own coordinates.
            cs.transform(invert(PdfExporter.placementMatrix(crop.lowerLeftX, crop.lowerLeftY, crop.width, crop.height, pd.rotation, 0f, 0f, 1f, 1f)))
            cs.transform(Matrix(1f / rect.width(), 0f, 0f, -1f / rect.height(), -rect.left / rect.width(), 1f + rect.top / rect.height()))
            painter.drawTexts(doc, cs, texts)
            for (s in strokes) painter.drawStroke(cs, s)
        }
    }

    /** A handwritten page inserted between PDF pages: 595 pt wide, shaped like the notebook page. */
    private fun handwrittenPage(doc: PDDocument, page: Page, strokes: List<Stroke>, painter: PdfInkPainter,
                                texts: List<com.onyxnotes.data.TextBox> = emptyList()): PDPage {
        val s = PdfExporter.PDF_WIDTH / page.width
        val hPt = page.height * s
        val pd = PDPage(PDRectangle(PdfExporter.PDF_WIDTH, hPt))
        PDPageContentStream(doc, pd).use { cs ->
            cs.transform(Matrix(s, 0f, 0f, -s, 0f, hPt))
            painter.drawTemplate(cs, page)
            painter.drawTexts(doc, cs, texts)
            for (st in strokes) painter.drawStroke(cs, st)
        }
        return pd
    }

    /**
     * Points the document at a new, flat page list in notebook order. Attributes pages used to
     * inherit from the old page tree are copied onto each page first. Pages left out of the
     * notebook simply aren't listed.
     */
    private fun setPageOrder(doc: PDDocument, pages: List<PDPage>) {
        val root = COSDictionary().apply { setItem(COSName.TYPE, COSName.PAGES) }
        val kids = COSArray()
        for (p in pages) {
            val d = p.cosObject
            // Resolve inherited values while the page still has its old parent.
            val media = p.mediaBox; val crop = p.cropBox; val rotation = p.rotation
            val resources = p.resources
            if (!d.containsKey(COSName.MEDIA_BOX)) p.mediaBox = media
            if (!d.containsKey(COSName.CROP_BOX) && crop != media) p.cropBox = crop
            if (!d.containsKey(COSName.ROTATE) && rotation != 0) p.rotation = rotation
            if (!d.containsKey(COSName.RESOURCES)) d.setItem(COSName.RESOURCES, resources?.cosObject ?: COSDictionary())
            d.setItem(COSName.PARENT, root)
            d.setNeedToBeUpdated(true)
            kids.add(d)
        }
        root.setItem(COSName.KIDS, kids)
        root.setInt(COSName.COUNT, pages.size)
        root.setNeedToBeUpdated(true)
        val catalog = doc.documentCatalog.cosObject
        catalog.setItem(COSName.PAGES, root)
        catalog.setNeedToBeUpdated(true)
    }

    private fun invert(m: Matrix): Matrix {
        val a = m.scaleX; val b = m.shearY; val c = m.shearX; val d = m.scaleY
        val e = m.translateX; val f = m.translateY
        val det = a * d - b * c
        return Matrix(d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det)
    }
}
