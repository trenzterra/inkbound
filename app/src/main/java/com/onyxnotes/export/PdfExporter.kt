package com.onyxnotes.export

import android.content.Context
import android.graphics.pdf.PdfDocument
import androidx.documentfile.provider.DocumentFile
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.pdf.PageComposer
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports notebooks as vector PDFs (strokes stay sharp at any zoom). Page size is 595 x 794 pt:
 * A4 width with the Air 4C's 3:4 aspect ratio.
 */
object PdfExporter {
    const val PDF_WIDTH = 595
    val PDF_HEIGHT = (PDF_WIDTH * PageGeometry.HEIGHT / PageGeometry.WIDTH).toInt()

    /**
     * One PDF for [notebook]. With [includeSubNotebooks] its sub-notebooks follow its own pages,
     * depth-first in list order, so a whole topic exports as a single document.
     */
    fun writeNotebook(
        context: Context, notebook: Notebook, out: OutputStream, includeSubNotebooks: Boolean = true,
    ) {
        val db = NotesDatabase.get(context)
        val notebooks = if (includeSubNotebooks) db.subtree(notebook) else listOf(notebook)
        val doc = PdfDocument()
        try {
            val s = PDF_WIDTH / PageGeometry.WIDTH
            var number = 1
            for (nb in notebooks) {
                for (page in db.listPages(nb.id)) {
                    val info = PdfDocument.PageInfo.Builder(PDF_WIDTH, PDF_HEIGHT, number++).create()
                    val pdfPage = doc.startPage(info)
                    val c = pdfPage.canvas
                    c.scale(s, s)
                    // PDF backgrounds are embedded as 2.5x images: sharp in print, reasonable file size.
                    PageComposer.draw(context, c, page, db.loadStrokes(page.id), s * 2.5f)
                    doc.finishPage(pdfPage)
                }
            }
            doc.writeTo(out)
        } finally {
            doc.close()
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
        val db = NotesDatabase.get(context)
        val used = HashSet<String>()
        ZipOutputStream(out).use { zip ->
            fun walk(nb: Notebook, dir: String) {
                val base = uniqueName(dir, safeName(nb.title), used)
                zip.putNextEntry(ZipEntry("$dir$base.pdf"))
                writeOne(nb, NonClosing(zip))
                zip.closeEntry()
                db.listChildren(nb.id).forEach { walk(it, "$dir$base/") }
            }
            db.listNotebooks().forEach { walk(it, "") }
        }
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

    private class NonClosing(private val inner: OutputStream) : OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() = inner.flush()
    }
}
