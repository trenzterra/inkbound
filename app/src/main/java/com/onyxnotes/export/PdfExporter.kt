package com.onyxnotes.export

import android.content.Context
import android.graphics.Color
import androidx.documentfile.provider.DocumentFile
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.Page
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.ink.PageRenderer
import com.onyxnotes.ink.StrokeRenderer
import com.onyxnotes.pdf.PageComposer
import com.onyxnotes.pdf.PdfStore
import com.tom_roush.harmony.awt.geom.AffineTransform
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.util.Matrix
import java.io.Closeable
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports notebooks as compact, fully vector PDFs:
 *
 *  * pages of an imported PDF are copied in **unchanged** (text stays real, selectable,
 *    searchable text; the file is about the size of the original) with the handwriting on top;
 *  * handwriting is written as vector paths (a few KB per page);
 *  * the imported PDF's links and table of contents are re-created so they still work;
 *  * pages are written to a temporary file as they go, so very long notebooks (hundreds of
 *    pages) don't run out of memory.
 *
 * Pages are 595 pt wide (A4 width) and as tall as their shape requires.
 */
object PdfExporter {
    const val PDF_WIDTH = 595f

    /** What happened during an export. Page numbers are 1-based positions in the exported PDF. */
    class Report(
        val pages: Int, val copiedAsImage: List<Int>, val couldNotCopy: List<Int>,
        /** True when the original PDF was kept as-is and only the handwriting was added. */
        val keptOriginal: Boolean = false,
    ) {
        val summary: String? get() = buildList {
            if (copiedAsImage.isNotEmpty()) add("${copiedAsImage.size} damaged PDF page(s) were copied as pictures, so their text isn't selectable: ${list(copiedAsImage)}.")
            if (couldNotCopy.isNotEmpty()) add("${couldNotCopy.size} PDF page(s) couldn't be read at all and are blank apart from your writing: ${list(couldNotCopy)}.")
        }.joinToString("\n\n").ifEmpty { null }
        private fun list(p: List<Int>) = p.take(12).joinToString(", ") + if (p.size > 12) "…" else ""
    }

    /** Thrown when an export stops; says which page it stopped on. */
    class ExportException(message: String, cause: Throwable) : Exception(message, cause)

    /** [progress] gets (pages done, total pages). */
    fun writeNotebook(
        context: Context, notebook: Notebook, out: OutputStream, includeSubNotebooks: Boolean = true,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): Report {
        val db = NotesDatabase.get(context)
        val notebooks = if (includeSubNotebooks) db.subtree(notebook) else listOf(notebook)
        val sections = notebooks.map { it to db.listPages(it.id) }
        val total = sections.sumOf { it.second.size }

        // An imported PDF you wrote on: keep the original file and append only the changes.
        val allPages = sections.flatMap { it.second }
        OriginalPdfExport.documentFor(allPages)?.let { docId ->
            val tmp = java.io.File(context.cacheDir, "export-${System.nanoTime()}.pdf")
            try {
                val ok = tmp.outputStream().use { OriginalPdfExport.write(context, docId, allPages, it, progress) }
                if (ok) {
                    tmp.inputStream().use { it.copyTo(out) }
                    return Report(total, emptyList(), emptyList(), keptOriginal = true)
                }
            } catch (t: Throwable) {
                if (t is OutOfMemoryError) System.gc()
                android.util.Log.w("OnyxNotes", "Keeping the original PDF didn't work; doing a full export", t)
            } finally {
                tmp.delete()
            }
        }

        var done = 0
        VectorPdfWriter(context).use { w ->
            for ((nb, pages) in sections) {
                w.startSection(nb.title)
                for (page in pages) {
                    try {
                        w.addPage(page, db.loadStrokes(page.id), db.loadTexts(page.id))
                    } catch (t: Throwable) {
                        throw ExportException(
                            "Export stopped at page ${done + 1} of $total" +
                                (if (t is OutOfMemoryError) " (out of memory)." else ": ${t.message ?: t.javaClass.simpleName}"), t
                        )
                    }
                    progress(++done, total)
                }
            }
            try {
                w.finish(out)
            } catch (t: Throwable) {
                throw ExportException("Export failed while saving the file: ${t.message ?: t.javaClass.simpleName}", t)
            }
            return Report(total, w.copiedAsImage, w.couldNotCopy)
        }
    }

    /**
     * Every notebook in one ZIP, mirroring the tree: `Physics.pdf` holds Physics' own pages and
     * its sub-notebooks go in a `Physics/` folder next to it.
     */
    fun writeAllAsZip(
        context: Context,
        out: OutputStream,
        writeOne: (Notebook, OutputStream) -> Unit = { nb, o -> writeNotebook(context, nb, o, includeSubNotebooks = false) },
    ) {
        ZipOutputStream(out).use { zip -> writeTreeInto(context, zip, "", writeOne, onError = { _, e -> throw e }) }
    }

    /**
     * Writes every notebook as a PDF into [zip] under [prefix], mirroring the tree. If one notebook
     * fails, [onError] decides: rethrow, or note it and carry on with the rest. Returns the count written.
     */
    fun writeTreeInto(
        context: Context,
        zip: ZipOutputStream,
        prefix: String,
        writeOne: (Notebook, OutputStream) -> Unit = { nb, o -> writeNotebook(context, nb, o, includeSubNotebooks = false) },
        onError: (Notebook, Throwable) -> Unit,
    ): Int {
        val db = NotesDatabase.get(context)
        val used = HashSet<String>()
        var count = 0
        fun walk(nb: Notebook, dir: String) {
            val base = uniqueName(dir, safeName(nb.title), used)
            // Build each PDF in a temporary file first, so a failure never leaves half a PDF in the ZIP.
            val tmp = java.io.File(context.cacheDir, "tree-${System.nanoTime()}.pdf")
            try {
                tmp.outputStream().use { writeOne(nb, it) }
                zip.putNextEntry(ZipEntry("$prefix$dir$base.pdf"))
                tmp.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                count++
            } catch (t: Throwable) {
                onError(nb, t)
            } finally {
                tmp.delete()
            }
            db.listChildren(nb.id).forEach { walk(it, "$dir$base/") }
        }
        db.listNotebooks().forEach { walk(it, "") }
        return count
    }

    /** Same layout as [writeAllAsZip], written into a folder the user picked. Returns the PDF count. */
    fun writeAllToFolder(context: Context, root: DocumentFile): Int {
        val db = NotesDatabase.get(context)
        val used = HashSet<String>()
        var count = 0
        fun walk(nb: Notebook, dir: DocumentFile, path: String) {
            val base = uniqueName(path, safeName(nb.title), used)
            dir.findFile("$base.pdf")?.delete()
            val f = dir.createFile("application/pdf", base) ?: error("Can't create $base.pdf")
            context.contentResolver.openOutputStream(f.uri)!!.use {
                writeNotebook(context, nb, it, includeSubNotebooks = false)
            }
            count++
            val children = db.listChildren(nb.id)
            if (children.isNotEmpty()) {
                val sub = dir.findFile(base)?.takeIf { it.isDirectory } ?: dir.createDirectory(base)
                    ?: error("Can't create folder $base")
                children.forEach { walk(it, sub, "$path$base/") }
            }
        }
        db.listNotebooks().forEach { walk(it, root, "") }
        return count
    }

    fun fileNameFor(nb: Notebook) = "${safeName(nb.title)}.pdf"

    fun safeName(title: String): String =
        title.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim().trimEnd('.').ifEmpty { "Notebook" }

    /** A name unique within directory [dir] (case-insensitive), e.g. "Notes", "Notes (2)". */
    fun uniqueName(dir: String, name: String, used: MutableSet<String>): String {
        var candidate = name
        var n = 2
        while (!used.add((dir + candidate).lowercase())) { candidate = "$name ($n)"; n++ }
        return candidate
    }

    /**
     * Matrix that draws a PDF page's own coordinate space ([llx], [lly], [w] x [h] crop box, with
     * clockwise [rotation]) into the target box ([x0], [y0], [tw] x [th]) in bottom-up PDF
     * coordinates — the same mapping as [PdfStore.normalise].
     */
    fun placementMatrix(
        llx: Float, lly: Float, w: Float, h: Float, rotation: Int,
        x0: Float, y0: Float, tw: Float, th: Float,
    ): Matrix = when (((rotation % 360) + 360) % 360) {
        90 -> Matrix(0f, -th / w, tw / h, 0f, x0 - tw * lly / h, y0 + th + th * llx / w)
        180 -> Matrix(-tw / w, 0f, 0f, -th / h, x0 + tw + tw * llx / w, y0 + th + th * lly / h)
        270 -> Matrix(0f, th / w, -tw / h, 0f, x0 + tw + tw * lly / h, y0 - th * llx / w)
        else -> Matrix(tw / w, 0f, 0f, th / h, x0 - llx * tw / w, y0 - lly * th / h)
    }

    private class NonClosing(private val inner: OutputStream) : OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() = inner.flush()
    }
}

/** Builds one export PDF, page by page, backed by temporary files rather than memory. */
private class VectorPdfWriter(private val c: Context) : Closeable {
    private val db = NotesDatabase.get(c)
    private val out: PDDocument
    private val layers: LayerUtility
    private val sources = HashMap<Long, PDDocument?>()

    private class Placed(val outPage: PDPage, val page: Page, val pdfLeft: Float, val pdfTop: Float, val pdfW: Float, val pdfH: Float, val scale: Float, val heightPt: Float)
    private val placed = ArrayList<Placed>()
    /** (document, PDF page) → first exported page showing it; link and bookmark targets. */
    private val outPageFor = HashMap<Pair<Long, Int>, PDPage>()

    private class Section(val title: String, var first: PDPage? = null, val docs: LinkedHashSet<Long> = LinkedHashSet())
    private val sections = ArrayList<Section>()

    init {
        PDFBoxResourceLoader.init(c.applicationContext)
        out = PDDocument(MemoryUsageSetting.setupTempFileOnly())
        layers = LayerUtility(out)
    }

    fun startSection(title: String) { sections += Section(title) }

    fun addPage(page: Page, strokes: List<Stroke>, texts: List<com.onyxnotes.data.TextBox> = emptyList()) {
        val s = PdfExporter.PDF_WIDTH / page.width
        val hPt = page.height * s
        val p = PDPage(PDRectangle(PdfExporter.PDF_WIDTH, hPt))
        out.addPage(p)
        val section = sections.lastOrNull() ?: Section("").also { sections += it }
        if (section.first == null) section.first = p

        val rect = PageComposer.pdfRect(c, page)
        PDPageContentStream(out, p, PDPageContentStream.AppendMode.OVERWRITE, true, true).use { cs ->
            if (rect != null && page.docId != null) {
                val number = out.numberOfPages
                // Best: copy the original page (real text, small). If that page is damaged, fall back
                // to a picture of it, and if even that fails, leave it blank — never stop the export.
                val copied = runCatching { drawOriginal(cs, page, rect, s, hPt) }.getOrElse { e ->
                    if (e is OutOfMemoryError) throw e
                    android.util.Log.w("OnyxNotes", "Page $number: copying failed, trying as picture", e)
                    false
                }
                if (!copied) {
                    if (runCatching { drawAsPicture(cs, page, rect, s, hPt) }.getOrDefault(false)) copiedAsImage += number
                    else couldNotCopy += number
                }
                outPageFor.putIfAbsent(page.docId to page.docPage, p)
                section.docs += page.docId
                placed += Placed(p, page, rect.left, rect.top, rect.width(), rect.height(), s, hPt)
            }
            // Everything else in page units, y pointing down like on screen.
            cs.saveGraphicsState()
            cs.transform(Matrix(s, 0f, 0f, -s, 0f, hPt))
            if (rect == null) drawTemplate(cs, page)
            ink.drawTexts(out, cs, texts)
            for (st in strokes) drawStroke(cs, st)
            cs.restoreGraphicsState()
        }
    }

    val copiedAsImage = ArrayList<Int>()
    val couldNotCopy = ArrayList<Int>()

    /** Copies the original PDF page in as a vector form (keeps its text). False if unavailable. */
    private fun drawOriginal(cs: PDPageContentStream, page: Page, rect: android.graphics.RectF, s: Float, hPt: Float): Boolean {
        val src = source(page.docId!!) ?: return false
        if (page.docPage >= src.numberOfPages) return false
        val srcPage = src.getPage(page.docPage)
        val form = layers.importPageAsForm(src, srcPage).apply {
            // Draw the page in its own coordinates; our matrix does the placement.
            setMatrix(AffineTransform())
            bBox = srcPage.cropBox
        }
        val crop = srcPage.cropBox
        cs.saveGraphicsState()
        cs.transform(PdfExporter.placementMatrix(
            crop.lowerLeftX, crop.lowerLeftY, crop.width, crop.height, srcPage.rotation,
            rect.left * s, hPt - rect.bottom * s, rect.width() * s, rect.height() * s,
        ))
        cs.drawForm(form)
        cs.restoreGraphicsState()
        return true
    }

    /** Fallback for damaged pages: Android's (more forgiving) PDF renderer → JPEG. */
    private fun drawAsPicture(cs: PDPageContentStream, page: Page, rect: android.graphics.RectF, s: Float, hPt: Float): Boolean {
        val uuid = db.getDocument(page.docId!!)?.uuid ?: return false
        val wPx = (rect.width() * s * 2f).toInt(); val hPx = (rect.height() * s * 2f).toInt() // ~144 dpi
        val bmp = PdfStore.render(c, uuid, page.docPage, wPx, hPx) ?: return false
        val img = com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory.createFromImage(out, bmp, 0.8f)
        cs.drawImage(img, rect.left * s, hPt - rect.bottom * s, rect.width() * s, rect.height() * s)
        return true
    }

    private fun source(docId: Long): PDDocument? = sources.getOrPut(docId) {
        val uuid = db.getDocument(docId)?.uuid ?: return@getOrPut null
        val f = PdfStore.fileFor(c, uuid)
        if (!f.exists()) null else runCatching { PDDocument.load(f, MemoryUsageSetting.setupTempFileOnly()) }.getOrNull()
    }

    private val ink = PdfInkPainter()
    private fun drawTemplate(cs: PDPageContentStream, page: Page) = ink.drawTemplate(cs, page)
    private fun drawStroke(cs: PDPageContentStream, st: Stroke) = ink.drawStroke(cs, st)

    // ------------------------------------------------------------------ links & bookmarks

    private fun addLinks() {
        val noBorder = PDBorderStyleDictionary().apply { width = 0f }
        for (pl in placed) {
            val docId = pl.page.docId ?: continue
            for (l in db.docLinks(docId, pl.page.docPage)) {
                val left = (pl.pdfLeft + l.left * pl.pdfW) * pl.scale
                val right = (pl.pdfLeft + l.right * pl.pdfW) * pl.scale
                val top = pl.heightPt - (pl.pdfTop + l.top * pl.pdfH) * pl.scale
                val bottom = pl.heightPt - (pl.pdfTop + l.bottom * pl.pdfH) * pl.scale
                val action = when {
                    l.targetPage != null -> {
                        val target = outPageFor[docId to l.targetPage] ?: continue
                        PDActionGoTo().apply { destination = PDPageFitDestination().apply { page = target } }
                    }
                    l.uri != null -> PDActionURI().apply { uri = l.uri }
                    else -> continue
                }
                pl.outPage.annotations.add(PDAnnotationLink().apply {
                    rectangle = PDRectangle(left, bottom, right - left, top - bottom)
                    borderStyle = noBorder
                    this.action = action
                })
            }
        }
    }

    /** One bookmark per notebook section, with the imported PDF's own contents beneath it. */
    private fun addOutline() {
        val outline = PDDocumentOutline()
        var any = false
        val docsDone = HashSet<Long>()
        for (sec in sections) {
            val first = sec.first ?: continue
            val item = PDOutlineItem().apply {
                title = sec.title.ifBlank { "Notes" }
                destination = PDPageFitDestination().apply { page = first }
            }
            for (docId in sec.docs) {
                if (!docsDone.add(docId)) continue
                val stack = ArrayList<Pair<Int, PDOutlineItem>>()
                for (e in db.docOutline(docId)) {
                    val target = outPageFor[docId to e.targetPage] ?: continue
                    val child = PDOutlineItem().apply {
                        title = e.title
                        destination = PDPageFitDestination().apply { page = target }
                    }
                    while (stack.isNotEmpty() && stack.last().first >= e.level) stack.removeAt(stack.lastIndex)
                    (stack.lastOrNull()?.second ?: item).addLast(child)
                    stack += e.level to child
                }
            }
            outline.addLast(item)
            any = true
        }
        if (any) out.documentCatalog.documentOutline = outline
    }

    fun finish(stream: OutputStream) {
        if (out.numberOfPages == 0) out.addPage(PDPage(PDRectangle(PdfExporter.PDF_WIDTH, PdfExporter.PDF_WIDTH * 4 / 3)))
        addLinks()
        addOutline()
        out.save(stream)
    }

    override fun close() {
        runCatching { out.close() }
        sources.values.forEach { d -> runCatching { d?.close() } }
    }
}

/** Writes templates and handwriting as PDF vector paths (page units; the caller sets the transform). */
internal class PdfInkPainter {
    private val alphaStates = HashMap<Int, PDExtendedGraphicsState>()
    private val fonts = java.util.IdentityHashMap<PDDocument, com.tom_roush.pdfbox.pdmodel.font.PDFont>()

    /**
     * Typed text as real PDF text (selectable and searchable), with the same line breaks as on
     * screen. Uses the device's own font, embedded (only the letters used); falls back to
     * Helvetica if that can't be loaded.
     */
    fun drawTexts(doc: PDDocument, cs: PDPageContentStream, texts: List<com.onyxnotes.data.TextBox>) {
        if (texts.isEmpty()) return
        val font = fonts.getOrPut(doc) { loadFont(doc) }
        alpha(cs, 0xFF)
        for (t in texts) {
            cs.setNonStrokingColor(Color.red(t.color) / 255f, Color.green(t.color) / 255f, Color.blue(t.color) / 255f)
            for (line in com.onyxnotes.ink.TextRenderer.lines(t)) {
                if (line.text.isBlank()) continue
                cs.beginText()
                cs.setFont(font, t.size)
                // Our y axis points down; flip the letters back upright.
                cs.setTextMatrix(Matrix(1f, 0f, 0f, -1f, line.x, line.baseline))
                cs.showText(encodable(font, line.text))
                cs.endText()
            }
        }
    }

    private fun loadFont(doc: PDDocument): com.tom_roush.pdfbox.pdmodel.font.PDFont {
        for (path in listOf("/system/fonts/Roboto-Regular.ttf", "/system/fonts/NotoSans-Regular.ttf", "/system/fonts/DroidSans.ttf")) {
            val f = java.io.File(path)
            if (f.exists()) runCatching { return com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(doc, f) }
        }
        return com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA
    }

    /** [s] with any character the font can't show replaced by "?". */
    private fun encodable(font: com.tom_roush.pdfbox.pdmodel.font.PDFont, s: String): String {
        if (runCatching { font.encode(s) }.isSuccess) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val ch = String(Character.toChars(cp))
            sb.append(if (runCatching { font.encode(ch) }.isSuccess) ch else "?")
            i += Character.charCount(cp)
        }
        return sb.toString()
    }


    private fun color(cs: PDPageContentStream, argb: Int) =
        cs.setStrokingColor(Color.red(argb) / 255f, Color.green(argb) / 255f, Color.blue(argb) / 255f)

    private fun alpha(cs: PDPageContentStream, a: Int) {
        cs.setGraphicsStateParameters(alphaStates.getOrPut(a) {
            PDExtendedGraphicsState().apply { strokingAlphaConstant = a / 255f; nonStrokingAlphaConstant = a / 255f }
        })
    }

    fun drawTemplate(cs: PDPageContentStream, page: Page) {
        val w = page.width; val h = page.height
        val st = page.style
        val sp = st.spacing.coerceAtLeast(4f)
        val grey = Color.rgb(st.shade, st.shade, st.shade)
        cs.setLineWidth(st.lineWidth)
        alpha(cs, 0xFF)
        when (page.template) {
            PageTemplate.BLANK -> return
            PageTemplate.LINED -> {
                color(cs, grey)
                var y = sp * 2
                while (y < h - sp / 2) { cs.moveTo(0f, y); cs.lineTo(w, y); y += sp }
                cs.stroke()
                color(cs, PageRenderer.MARGIN_COLOR)
                cs.moveTo(sp * 1.8f, 0f); cs.lineTo(sp * 1.8f, h); cs.stroke()
            }
            PageTemplate.GRID -> {
                color(cs, grey)
                var y = sp; while (y < h) { cs.moveTo(0f, y); cs.lineTo(w, y); y += sp }
                var x = sp; while (x < w) { cs.moveTo(x, 0f); cs.lineTo(x, h); x += sp }
                cs.stroke()
            }
            PageTemplate.DOTS -> {
                color(cs, Color.rgb(st.dotShade, st.dotShade, st.dotShade))
                cs.setLineCapStyle(1); cs.setLineWidth(st.dotRadius * 2f)
                var y = sp
                while (y < h) { var x = sp; while (x < w) { cs.moveTo(x, y); cs.lineTo(x + 0.01f, y); x += sp }; y += sp }
                cs.stroke()
            }
            PageTemplate.TASKS -> {
                val P = com.onyxnotes.data.Planner
                color(cs, grey)
                cs.setLineWidth(st.lineWidth)
                for (r in 0..P.rowCount(h)) { val y = P.rowTop(r); cs.moveTo(P.BOX_X, y); cs.lineTo(w - P.BOX_X, y) }
                cs.stroke()
                color(cs, Color.rgb(0x55, 0x55, 0x55))
                cs.setLineWidth(3f)
                for (r in 0 until P.rowCount(h)) { val b = P.boxRect(r); cs.addRect(b.left, b.top, b.width(), b.height()) }
                cs.stroke()
            }
        }
    }

    fun drawStroke(cs: PDPageContentStream, st: Stroke) {
        val pts = st.points
        val n = st.pointCount
        if (n == 0) return
        color(cs, st.color)
        alpha(cs, when (st.pen) { PenType.MARKER -> 0x66; PenType.PENCIL -> 0xC8; else -> 0xFF })
        cs.setLineJoinStyle(1)
        cs.setLineCapStyle(if (st.pen == PenType.MARKER) 2 else 1)
        when (st.pen) {
            PenType.MARKER, PenType.BALLPOINT -> {
                val w = if (st.pen == PenType.MARKER) st.width else {
                    var avg = 0f; for (i in 0 until n) avg += pts[i * 3 + 2]
                    st.width * StrokeRenderer.widthFactor(st.pen, avg / n)
                }
                cs.setLineWidth(w)
                smoothPath(cs, pts, n)
                cs.stroke()
            }
            else -> variableWidth(cs, st, pts, n)
        }
    }

    /** Same smoothing as on screen: quadratic curves through midpoints (written as cubics). */
    private fun smoothPath(cs: PDPageContentStream, pts: FloatArray, n: Int) {
        var cx = pts[0]; var cy = pts[1]
        cs.moveTo(cx, cy)
        if (n == 1) { cs.lineTo(cx + 0.01f, cy); return }
        for (i in 1 until n - 1) {
            val qx = pts[i * 3]; val qy = pts[i * 3 + 1]
            val ex = (qx + pts[(i + 1) * 3]) / 2f; val ey = (qy + pts[(i + 1) * 3 + 1]) / 2f
            cs.curveTo(cx + 2f / 3f * (qx - cx), cy + 2f / 3f * (qy - cy), ex + 2f / 3f * (qx - ex), ey + 2f / 3f * (qy - ey), ex, ey)
            cx = ex; cy = ey
        }
        cs.lineTo(pts[(n - 1) * 3], pts[(n - 1) * 3 + 1])
    }

    /** Pressure pens: consecutive segments of (nearly) equal width are merged into one path. */
    private fun variableWidth(cs: PDPageContentStream, st: Stroke, pts: FloatArray, n: Int) {
        if (n == 1) {
            cs.setLineWidth(st.width * StrokeRenderer.widthFactor(st.pen, pts[2]))
            cs.moveTo(pts[0], pts[1]); cs.lineTo(pts[0] + 0.01f, pts[1]); cs.stroke()
            return
        }
        val step = 0.3f
        var pp = pts[2]
        var runWidth = -1f
        for (i in 1 until n) {
            val sp = pp * 0.6f + pts[i * 3 + 2] * 0.4f
            val w = (Math.round(st.width * StrokeRenderer.widthFactor(st.pen, sp) / step) * step).coerceAtLeast(step)
            if (w != runWidth) {
                if (runWidth > 0) cs.stroke()
                cs.setLineWidth(w)
                cs.moveTo(pts[(i - 1) * 3], pts[(i - 1) * 3 + 1])
                runWidth = w
            }
            cs.lineTo(pts[i * 3], pts[i * 3 + 1])
            pp = sp
        }
        cs.stroke()
    }

}
