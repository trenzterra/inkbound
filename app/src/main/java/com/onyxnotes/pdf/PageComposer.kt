package com.onyxnotes.pdf

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.Page
import com.onyxnotes.data.Stroke
import com.onyxnotes.ink.PageRenderer
import kotlin.math.roundToInt

/** Draws a complete notebook page (template or PDF page + ink) for thumbnails and PDF export. */
object PageComposer {

    /** Where the imported PDF page sits on [page] (page units), or null for an ordinary page. */
    fun pdfRect(c: Context, page: Page): RectF? {
        val doc = page.docId ?: return null
        val (w, h) = NotesDatabase.get(c).docPageSize(doc, page.docPage) ?: return null
        return PdfStore.placement(w, h, page.width, page.height)
    }

    /**
     * Draws [page] onto [canvas], which must already be scaled from page units; [pxPerUnit] is
     * that scale in device pixels, used to render the PDF at the right resolution.
     */
    fun draw(c: Context, canvas: Canvas, page: Page, strokes: List<Stroke>, pxPerUnit: Float,
             texts: List<com.onyxnotes.data.TextBox> = NotesDatabase.get(c).loadTexts(page.id)) {
        val rect = pdfRect(c, page)
        val bmp = if (rect != null) {
            val uuid = NotesDatabase.get(c).getDocument(page.docId!!)?.uuid
            uuid?.let {
                PdfStore.render(c, it, page.docPage, (rect.width() * pxPerUnit).roundToInt(), (rect.height() * pxPerUnit).roundToInt())
            }
        } else null
        PageRenderer.drawPage(canvas, page.template, strokes, bmp, rect, page.width, page.height, page.style, texts)
    }
}
