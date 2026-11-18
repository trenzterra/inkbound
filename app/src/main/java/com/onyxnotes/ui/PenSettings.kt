package com.onyxnotes.ui

import android.content.Context
import android.graphics.Color
import com.onyxnotes.data.PenType

/** Remembers the selected pen and each pen's own colour and width. */
class PenSettings(context: Context) {
    private val p = context.getSharedPreferences("pens", Context.MODE_PRIVATE)

    var pen: PenType
        get() = PenType.fromId(p.getInt("pen", PenType.BALLPOINT.id))
        set(v) { p.edit().putInt("pen", v.id).apply() }

    fun color(pen: PenType): Int = p.getInt("color_${pen.id}", defaultColor(pen))
    fun setColor(pen: PenType, c: Int) = p.edit().putInt("color_${pen.id}", c).apply()

    fun width(pen: PenType): Float = p.getFloat("width_${pen.id}", pen.defaultWidth)
    fun setWidth(pen: PenType, w: Float) = p.edit().putFloat("width_${pen.id}", w).apply()

    /** Eraser: whole strokes (true) or only what it touches (false). */
    var eraseWholeStrokes: Boolean
        get() = p.getBoolean("erase_whole", true)
        set(v) { p.edit().putBoolean("erase_whole", v).apply() }

    /** Eraser size: radius in page units. */
    var eraserRadius: Float
        get() = p.getFloat("eraser_radius", 14f)
        set(v) { p.edit().putFloat("eraser_radius", v).apply() }

    private fun defaultColor(pen: PenType) =
        if (pen == PenType.MARKER) Color.rgb(0xFF, 0xD6, 0x00) else Color.BLACK

    companion object {
        /** Palette tuned for Kaleido 3 colour e-ink: saturated colours that stay distinct. */
        val PALETTE = intArrayOf(
            Color.BLACK, Color.rgb(0x55, 0x55, 0x55), Color.rgb(0x99, 0x99, 0x99),
            Color.rgb(0xD3, 0x2F, 0x2F), Color.rgb(0xF5, 0x7C, 0x00), Color.rgb(0xFF, 0xD6, 0x00),
            Color.rgb(0x38, 0x8E, 0x3C), Color.rgb(0x00, 0x96, 0x88), Color.rgb(0x19, 0x76, 0xD2),
            Color.rgb(0x30, 0x3F, 0x9F), Color.rgb(0x7B, 0x1F, 0xA2), Color.rgb(0xE9, 0x1E, 0x63),
            Color.rgb(0x79, 0x55, 0x48), Color.rgb(0x80, 0xDE, 0xEA), Color.rgb(0xA5, 0xD6, 0xA7),
        )
        val PALETTE_NAMES = arrayOf(
            "Black", "Dark grey", "Grey", "Red", "Orange", "Yellow", "Green", "Teal", "Blue",
            "Indigo", "Purple", "Pink", "Brown", "Light cyan", "Light green",
        )
        /** Width presets in page units (1 unit ≈ 1 Air 4C pixel). */
        /** Eraser sizes (radius, page units) and their names. */
        val ERASER_SIZES = floatArrayOf(6f, 14f, 28f, 50f)
        val ERASER_SIZE_NAMES = arrayOf("Fine", "Medium", "Large", "Extra large")
        val WIDTHS = floatArrayOf(1.5f, 2.5f, 3.5f, 5f, 7f, 10f, 14f, 20f, 28f, 40f)
    }
}
