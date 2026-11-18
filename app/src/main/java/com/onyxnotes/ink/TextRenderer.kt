package com.onyxnotes.ink

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import com.onyxnotes.data.TextBox

/**
 * Lays out and draws text boxes. The same line breaks are used on screen, in thumbnails and in
 * exported PDFs.
 */
object TextRenderer {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = Typeface.SANS_SERIF }
    private val cache = LruCache<Triple<String, Float, Float>, StaticLayout>(200)

    /** Space between lines, as a multiple of the font size. */
    const val LINE_SPACING = 1.25f

    fun layout(text: String, size: Float, width: Float): StaticLayout = synchronized(paint) {
        val key = Triple(text, size, width)
        cache.get(key) ?: run {
            paint.textSize = size
            StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(paint), width.toInt().coerceAtLeast(1))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, LINE_SPACING)
                .setIncludePad(false)
                .build().also { cache.put(key, it) }
        }
    }

    fun layout(t: TextBox) = layout(t.text, t.size, t.width)

    fun height(t: TextBox): Float = layout(t).height.toFloat()

    /** The area a text box covers (page units). */
    fun bounds(t: TextBox) = RectF(t.x, t.y, t.x + t.width, t.y + height(t).coerceAtLeast(t.size))

    fun draw(canvas: Canvas, t: TextBox) {
        val l = layout(t)
        l.paint.color = t.color
        canvas.save()
        canvas.translate(t.x, t.y)
        l.draw(canvas)
        canvas.restore()
    }

    /** One laid-out line: its text and where its baseline starts (page units). */
    data class Line(val text: String, val x: Float, val baseline: Float)

    /** The lines of [t] as laid out on screen, for writing them into a PDF. */
    fun lines(t: TextBox): List<Line> {
        val l = layout(t)
        return (0 until l.lineCount).map { i ->
            val s = t.text.substring(l.getLineStart(i), l.getLineEnd(i)).trimEnd('\n', '\r')
            Line(s, t.x + l.getLineLeft(i), t.y + l.getLineBaseline(i))
        }
    }

    /**
     * Splits [text] where it would run past [maxHeight] when laid out at [size] and [width]:
     * returns the part that fits and the rest (null if it all fits). Splits between lines.
     */
    fun split(text: String, size: Float, width: Float, maxHeight: Float): Pair<String, String?> {
        val l = layout(text, size, width)
        if (l.height <= maxHeight) return text to null
        var last = -1
        for (i in 0 until l.lineCount) if (l.getLineBottom(i) <= maxHeight) last = i
        if (last < 0) return "" to text
        val cut = l.getLineEnd(last)
        return text.substring(0, cut).trimEnd() to text.substring(cut).trimStart('\n', ' ')
    }
}
