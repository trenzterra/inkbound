package com.onyxnotes.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.LruCache
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.OutlineEntry
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.data.PdfLink
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDAction
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import java.io.File
import java.util.UUID
import kotlin.math.min

/**
 * Imported PDFs. The original PDF file is kept unchanged in `files/documents/<uuid>.pdf` (and is
 * included in every backup). Pages are rendered with Android's PdfRenderer; links and the table of
 * contents are read once at import time with PdfBox and stored in the database.
 */
object PdfStore {

    fun dir(c: Context) = File(c.filesDir, "documents").apply { mkdirs() }
    fun fileFor(c: Context, uuid: String) = File(dir(c), "$uuid.pdf")

    val UUID_PDF = Regex("[0-9a-fA-F-]{36}\\.pdf")

    // ------------------------------------------------------------------ placement

    /**
     * Where a PDF page of [w] x [h] points sits on a notebook page of [pageW] x [pageH] units:
     * scaled to fit and centred, keeping its aspect ratio. Pages imported since pages have their own
     * size are shaped like their PDF page, so this fills the page exactly.
     */
    fun placement(w: Float, h: Float, pageW: Float = PageGeometry.WIDTH, pageH: Float = PageGeometry.HEIGHT): RectF {
        val s = min(pageW / w, pageH / h)
        val pw = w * s; val ph = h * s
        val left = (pageW - pw) / 2f
        val top = (pageH - ph) / 2f
        return RectF(left, top, left + pw, top + ph)
    }

    // ------------------------------------------------------------------ rendering

    private val lock = Any()
    private val renderers = LinkedHashMap<String, Pair<ParcelFileDescriptor, PdfRenderer>>()
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private fun renderer(c: Context, uuid: String): PdfRenderer {
        renderers[uuid]?.let { return it.second }
        while (renderers.size >= 3) {
            val (k, v) = renderers.entries.first()
            runCatching { v.second.close(); v.first.close() }
            renderers.remove(k)
        }
        val fd = ParcelFileDescriptor.open(fileFor(c, uuid), ParcelFileDescriptor.MODE_READ_ONLY)
        val r = PdfRenderer(fd)
        renderers[uuid] = fd to r
        return r
    }

    /** Renders one PDF page to a white-backed bitmap of exactly [w] x [h] pixels (cached). */
    fun render(c: Context, uuid: String, pageIndex: Int, w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val key = "$uuid:$pageIndex:$w:$h"
        cache.get(key)?.let { return it }
        return synchronized(lock) {
            cache.get(key) ?: runCatching {
                val r = renderer(c, uuid)
                if (pageIndex !in 0 until r.pageCount) return@runCatching null
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                r.openPage(pageIndex).use { it.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                cache.put(key, bmp)
                bmp
            }.getOrNull()
        }
    }

    fun forget(uuid: String) = synchronized(lock) {
        renderers.remove(uuid)?.let { runCatching { it.second.close(); it.first.close() } }
    }

    // ------------------------------------------------------------------ import

    class ImportResult(val notebookId: Long, val pages: Int, val links: Int, val outline: Int)

    /**
     * Imports the PDF at [uri] as a new notebook (a sub-notebook if [parentId] is set).
     * [progress] receives (step, total) while links are being read.
     */
    fun import(c: Context, uri: Uri, parentId: Long?, progress: (Int, Int) -> Unit = { _, _ -> }): ImportResult {
        val uuid = UUID.randomUUID().toString()
        val file = fileFor(c, uuid)
        c.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        try {
            // Page sizes as Android renders them (rotation applied).
            val sizes = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                try {
                    PdfRenderer(fd).use { r ->
                        List(r.pageCount) { i -> r.openPage(i).use { p -> p.width.toFloat() to p.height.toFloat() } }
                    }
                } catch (e: SecurityException) {
                    throw IllegalStateException("This PDF is password-protected. Remove the password and try again.")
                }
            }
            require(sizes.isNotEmpty()) { "This PDF has no pages" }

            val (links, outline, metaTitle) = readStructure(c, file, progress)
            val title = metaTitle?.takeIf { it.isNotBlank() }
                ?: displayName(c, uri)?.removeSuffix(".pdf")?.removeSuffix(".PDF")
                ?: "Imported PDF"

            val db = NotesDatabase.get(c)
            val docId = db.insertDocument(uuid, title, sizes, links, outline)
            val nbId = db.createNotebookFromDocument(title, parentId, docId, sizes)
            return ImportResult(nbId, sizes.size, links.values.sumOf { it.size }, outline.size)
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
    }

    /** Reads links and bookmarks. A PDF whose structure can't be read still imports, just without links. */
    internal fun readStructure(
        c: Context, file: File, progress: (Int, Int) -> Unit,
    ): Triple<Map<Int, List<PdfLink>>, List<OutlineEntry>, String?> {
        PDFBoxResourceLoader.init(c.applicationContext)
        val links = HashMap<Int, List<PdfLink>>()
        val outline = ArrayList<OutlineEntry>()
        var title: String? = null
        runCatching {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                title = runCatching { doc.documentInformation?.title }.getOrNull()
                val pages = doc.pages
                val n = pages.count
                for (i in 0 until n) {
                    val page = pages.get(i)
                    val list = runCatching { pageLinks(doc, page) }.getOrDefault(emptyList())
                    if (list.isNotEmpty()) links[i] = list
                    if (i % 10 == 0) progress(i, n)
                }
                runCatching { doc.documentCatalog.documentOutline?.let { walkOutline(doc, it, 0, outline) } }
            }
        }.onFailure { android.util.Log.w("OnyxNotes", "Couldn't read PDF links", it) }
        return Triple(links, outline, title)
    }

    private fun pageLinks(doc: PDDocument, page: PDPage): List<PdfLink> {
        val crop = page.cropBox
        val rot = ((page.rotation % 360) + 360) % 360
        val out = ArrayList<PdfLink>()
        for (a in page.annotations) {
            if (a !is PDAnnotationLink) continue
            val r = a.rectangle ?: continue
            var target: Int? = null
            var uri: String? = null
            when (val action = a.action) {
                is PDActionURI -> uri = action.uri
                is PDActionGoTo -> target = pageOf(doc, action.destination)
                null -> target = pageOf(doc, runCatching { a.destination }.getOrNull())
                else -> {}
            }
            if (target == null && uri.isNullOrBlank()) continue
            // PDF user space (origin bottom-left) → 0..1 of the displayed page (origin top-left).
            val p1 = normalise(r.lowerLeftX, r.upperRightY, crop.lowerLeftX, crop.lowerLeftY, crop.width, crop.height, rot)
            val p2 = normalise(r.upperRightX, r.lowerLeftY, crop.lowerLeftX, crop.lowerLeftY, crop.width, crop.height, rot)
            out += PdfLink(
                min(p1.first, p2.first), min(p1.second, p2.second),
                maxOf(p1.first, p2.first), maxOf(p1.second, p2.second),
                target, uri?.trim()
            )
        }
        return out
    }

    /**
     * Converts a PDF point to 0..1 coordinates of the page as displayed, honouring the page's
     * /Rotate (clockwise). Public for tests.
     */
    fun normalise(x: Float, y: Float, llx: Float, lly: Float, w: Float, h: Float, rotation: Int): Pair<Float, Float> {
        val a = ((x - llx) / w).coerceIn(0f, 1f)        // left → right, unrotated
        val b = (1f - (y - lly) / h).coerceIn(0f, 1f)   // top → bottom, unrotated
        return when (rotation) {
            90 -> (1f - b) to a
            180 -> (1f - a) to (1f - b)
            270 -> b to (1f - a)
            else -> a to b
        }
    }

    private fun pageOf(doc: PDDocument, dest: PDDestination?): Int? {
        val pd = when (dest) {
            is PDPageDestination -> dest
            is PDNamedDestination -> runCatching { doc.documentCatalog.findNamedDestinationPage(dest) }.getOrNull()
            else -> null
        } ?: return null
        val idx = pd.page?.let { doc.pages.indexOf(it) } ?: pd.pageNumber
        return idx.takeIf { it >= 0 && it < doc.numberOfPages }
    }

    private fun actionPage(doc: PDDocument, action: PDAction?): Int? =
        (action as? PDActionGoTo)?.let { pageOf(doc, it.destination) }

    private fun walkOutline(doc: PDDocument, node: PDOutlineNode, level: Int, out: MutableList<OutlineEntry>) {
        for (item in node.children()) {
            if (out.size > 5000) return
            val page = runCatching { pageOf(doc, item.destination) }.getOrNull() ?: actionPage(doc, item.action)
            if (page != null) out += OutlineEntry(level, item.title?.trim().orEmpty().ifEmpty { "Page ${page + 1}" }, page)
            walkOutline(doc, item, level + 1, out)
        }
    }

    private fun displayName(c: Context, uri: Uri): String? = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** Deletes files of PDFs that no notebook page uses any more. */
    fun deleteOrphans(c: Context) {
        for (uuid in NotesDatabase.get(c).deleteOrphanDocuments()) {
            forget(uuid)
            fileFor(c, uuid).delete()
        }
    }
}
