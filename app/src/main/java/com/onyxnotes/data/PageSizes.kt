package com.onyxnotes.data

import android.content.Context

/**
 * Remembers the shape of the writing area so new pages fill it exactly (no side margins).
 * Updated whenever the editor lays out its canvas, e.g. after moving the toolbar.
 */
object PageSizes {
    private const val PREFS = "page_size"

    fun rememberViewport(c: Context, viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("w", viewW).putInt("h", viewH).apply()
    }

    /** Height (page units) for a new page. */
    fun newPageHeight(c: Context): Float {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val w = p.getInt("w", 0); val h = p.getInt("h", 0)
        if (w > 0 && h > 0) return PageGeometry.heightFor(w, h)
        // Never opened a notebook yet: estimate from the screen minus the two toolbar rows.
        val m = c.resources.displayMetrics
        return PageGeometry.heightFor(m.widthPixels, m.heightPixels - (150 * m.density).toInt())
    }
}
