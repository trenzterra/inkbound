package com.onyxnotes.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import com.onyxnotes.data.PenType

/**
 * A short wavy sample stroke in the pen's colour and thickness — used on the thickness button and
 * in the thickness picker so you see the result rather than a number.
 *
 * [strokePx] is the on-screen line width in pixels.
 */
class StrokeSampleDrawable(
    private val pen: PenType,
    private val color: Int,
    private val strokePx: Float,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = if (pen == PenType.MARKER) Paint.Cap.SQUARE else Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
        alpha = when (pen) { PenType.MARKER -> 0x77; PenType.PENCIL -> 0xC8; else -> 0xFF }
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val inset = strokePx / 2f + 2f
        val left = b.left + inset; val right = b.right - inset
        val midY = b.exactCenterY()
        val amp = ((b.height() - strokePx) / 2f - 2f).coerceIn(0f, b.height() * 0.22f)
        path.rewind()
        path.moveTo(left, midY + amp * 0.4f)
        val w = right - left
        path.cubicTo(left + w * 0.3f, midY - amp, left + w * 0.6f, midY + amp, right, midY - amp * 0.4f)
        paint.strokeWidth = strokePx
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        /** Maps a pen width (page units) to a legible preview width in pixels. */
        fun previewPx(width: Float, density: Float) = (width * 0.55f * density).coerceIn(1.5f * density, 22f * density)
    }
}
