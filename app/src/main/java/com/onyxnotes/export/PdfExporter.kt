package com.onyxnotes.export

import android.content.Context
import android.graphics.pdf.PdfDocument
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.ink.PageRenderer
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports notebooks as vector PDFs (strokes stay sharp at any zoom and text-searchable tools can
 * still OCR them). Page size is 595 x 794 pt: A4 width with the Air 4C's 3:4 aspect ratio.
 */
object PdfExporter {
    const val PDF_WIDTH = 595
    val PDF_HEIGHT = (PDF_WIDTH * PageGeometry.HEIGHT / PageGeometry.WIDTH).toInt()

    fun writeNotebook(context: Context, notebook: Notebook, out: OutputStream, onPage: ((Int, Int) -> Unit)? = null) {
        val db = NotesDatabase.get(context)
        val pages = db.listPages(notebook.id)
        val doc = PdfDocument()
        try {
            val s = PDF_WIDTH / PageGeometry.WIDTH
            pages.forEachIndexed { i, page ->
                val info = PdfDocument.PageInfo.Builder(PDF_WIDTH, PDF_HEIGHT, i + 1).create()
                val pdfPage = doc.startPage(info)
                val c = pdfPage.canvas
                c.scale(s, s)
                PageRenderer.drawPage(c, page.template, db.loadStrokes(page.id))
                doc.finishPage(pdfPage)
                onPage?.invoke(i + 1, pages.size)
            }
            doc.writeTo(out)
        } finally {
            doc.close()
        }
    }

    /** All notebooks as PDFs inside one ZIP — a single file that uploads easily to any cloud. */
    fun writeAllAsZip(context: Context, out: OutputStream, onNotebook: ((Int, Int) -> Unit)? = null) {
        val notebooks = NotesDatabase.get(context).listNotebooks()
        val used = HashSet<String>()
        ZipOutputStream(out).use { zip ->
            notebooks.forEachIndexed { i, nb ->
                zip.putNextEntry(ZipEntry(uniqueName(fileNameFor(nb), used)))
                writeNotebook(context, nb, NonClosing(zip))
                zip.closeEntry()
                onNotebook?.invoke(i + 1, notebooks.size)
            }
        }
    }

    fun fileNameFor(nb: Notebook): String {
        val clean = nb.title.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim().ifEmpty { "Notebook" }
        return "$clean.pdf"
    }

    fun uniqueName(name: String, used: MutableSet<String>): String {
        var candidate = name
        var n = 2
        while (!used.add(candidate.lowercase())) {
            candidate = name.removeSuffix(".pdf") + " ($n).pdf"; n++
        }
        return candidate
    }

    private class NonClosing(private val inner: OutputStream) : OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() = inner.flush()
    }
}
