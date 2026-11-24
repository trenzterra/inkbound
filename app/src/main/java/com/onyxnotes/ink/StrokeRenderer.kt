package com.onyxnotes.ink

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.onyxnotes.data.BackgroundStyle
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke

/**
 * Draws strokes in page coordinates. The same code renders the screen, thumbnails and PDFs
 * (on a PDF canvas everything stays vector).
 */
object StrokeRenderer {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /** Pressure → width factor per pen (shared with PDF export so both look the same). */
    fun widthFactor(pen: PenType, p: Float): Float = when (pen) {
        PenType.BALLPOINT -> 0.85f + 0.3f * p
        PenType.FOUNTAIN -> 0.35f + 1.0f * p
        PenType.PENCIL -> 0.6f + 0.6f * p
        PenType.MARKER -> 1f
        PenType.BRUSH -> 0.12f + 1.6f * p * p
    }

    fun draw(canvas: Canvas, s: Stroke) = synchronized(paint) {
        val pts = s.points
        val n = s.pointCount
        if (n == 0) return
        paint.color = s.color
        paint.shader = null
        when (s.pen) {
            PenType.MARKER -> {
                paint.alpha = 0x66
                paint.strokeCap = Paint.Cap.SQUARE
                paint.strokeWidth = s.width
                drawSmoothPath(canvas, pts, n)
                paint.strokeCap = Paint.Cap.ROUND
            }
            PenType.BALLPOINT -> {
                paint.alpha = 0xFF
                // Ballpoint: near-constant width — draw as one smooth path.
                var avgP = 0f
                for (i in 0 until n) avgP += pts[i * 3 + 2]
                avgP /= n
                paint.strokeWidth = s.width * widthFactor(s.pen, avgP)
                drawSmoothPath(canvas, pts, n)
            }
            else -> {
                paint.alpha = if (s.pen == PenType.PENCIL) 0xC8 else 0xFF
                drawVariableWidth(canvas, s.pen, s.width, pts, n)
            }
        }
        paint.alpha = 0xFF
    }

    private fun drawSmoothPath(canvas: Canvas, pts: FloatArray, n: Int) {
        path.rewind()
        if (n == 1) {
            canvas.drawPoint(pts[0], pts[1], paint)
            return
        }
        path.moveTo(pts[0], pts[1])
        for (i in 1 until n - 1) {
            val x = pts[i * 3]; val y = pts[i * 3 + 1]
            val nx = pts[(i + 1) * 3]; val ny = pts[(i + 1) * 3 + 1]
            path.quadTo(x, y, (x + nx) / 2f, (y + ny) / 2f)
        }
        path.lineTo(pts[(n - 1) * 3], pts[(n - 1) * 3 + 1])
        canvas.drawPath(path, paint)
    }

    /** Pressure-sensitive pens: short round-capped segments whose width follows pressure. */
    private fun drawVariableWidth(canvas: Canvas, pen: PenType, base: Float, pts: FloatArray, n: Int) {
        if (n == 1) {
            paint.strokeWidth = base * widthFactor(pen, pts[2])
            canvas.drawPoint(pts[0], pts[1], paint)
            return
        }
        var px = pts[0]; var py = pts[1]; var pp = pts[2]
        for (i in 1 until n) {
            val x = pts[i * 3]; val y = pts[i * 3 + 1]; val p = pts[i * 3 + 2]
            // Light smoothing of pressure so width doesn't jitter.
            val sp = pp * 0.6f + p * 0.4f
            paint.strokeWidth = base * widthFactor(pen, sp)
            canvas.drawLine(px, py, x, y, paint)
            px = x; py = y; pp = sp
        }
    }
}

object PageRenderer {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0xB8, 0xB8, 0xB8)
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x90, 0x90, 0x90)
        style = Paint.Style.FILL
    }

    /** Margin line of lined paper: a soft red that stays visible on colour e-ink. */
    val MARGIN_COLOR = Color.rgb(0xE0, 0x9A, 0x9A)

    fun drawBackground(
        canvas: Canvas, template: PageTemplate, w: Float = PageGeometry.WIDTH, h: Float = PageGeometry.HEIGHT,
        style: BackgroundStyle = BackgroundStyle(),
    ) = synchronized(linePaint) {
        canvas.drawColor(Color.WHITE)
        val sp = style.spacing.coerceAtLeast(4f)
        linePaint.strokeWidth = style.lineWidth
        linePaint.color = Color.rgb(style.shade, style.shade, style.shade)
        when (template) {
            PageTemplate.BLANK -> Unit
            PageTemplate.LINED -> {
                var y = sp * 2
                while (y < h - sp / 2) { canvas.drawLine(0f, y, w, y, linePaint); y += sp }
                linePaint.color = MARGIN_COLOR
                canvas.drawLine(sp * 1.8f, 0f, sp * 1.8f, h, linePaint)
            }
            PageTemplate.GRID -> {
                var y = sp
                while (y < h) { canvas.drawLine(0f, y, w, y, linePaint); y += sp }
                var x = sp
                while (x < w) { canvas.drawLine(x, 0f, x, h, linePaint); x += sp }
            }
            PageTemplate.TASKS -> {
                val P = com.onyxnotes.data.Planner
                for (r in 0..P.rowCount(h)) canvas.drawLine(P.BOX_X, P.rowTop(r), w - P.BOX_X, P.rowTop(r), linePaint)
                linePaint.color = Color.rgb(0x55, 0x55, 0x55)
                linePaint.strokeWidth = 3f
                for (r in 0 until P.rowCount(h)) canvas.drawRect(P.boxRect(r), linePaint)
            }
            PageTemplate.DOTS -> {
                dotPaint.color = Color.rgb(style.dotShade, style.dotShade, style.dotShade)
                var y = sp
                while (y < h) {
                    var x = sp
                    while (x < w) { canvas.drawCircle(x, y, style.dotRadius, dotPaint); x += sp }
                    y += sp
                }
            }
        }
    }

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val pdfBorder = Paint().apply { style = Paint.Style.STROKE; color = Color.rgb(0xCC, 0xCC, 0xCC); strokeWidth = 1f }

    /**
     * Draws a full page in page coordinates. [pdf] (if any) is an imported PDF page rendered to a
     * bitmap, drawn into [pdfRect] (page units) between the background and the ink.
     */
    fun drawPage(
        canvas: Canvas, template: PageTemplate, strokes: List<Stroke>,
        pdf: Bitmap? = null, pdfRect: RectF? = null,
        pageW: Float = PageGeometry.WIDTH, pageH: Float = PageGeometry.HEIGHT,
        style: BackgroundStyle = BackgroundStyle(),
        texts: List<com.onyxnotes.data.TextBox> = emptyList(),
    ) {
        drawBackground(canvas, if (pdfRect != null) PageTemplate.BLANK else template, pageW, pageH, style)
        if (pdfRect != null) {
            if (pdf != null) canvas.drawBitmap(pdf, null, pdfRect, bitmapPaint)
            canvas.drawRect(pdfRect, pdfBorder)
        }
        // Typed text under the ink, so handwritten notes can mark it up.
        for (t in texts) TextRenderer.draw(canvas, t)
        for (s in strokes) StrokeRenderer.draw(canvas, s)
    }
}
