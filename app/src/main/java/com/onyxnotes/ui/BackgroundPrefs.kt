package com.onyxnotes.ui

import android.content.Context
import com.onyxnotes.data.BackgroundStyle

/** The background style you last applied; new notebooks start with it. */
object BackgroundPrefs {
    private const val PREFS = "background"

    fun last(c: Context): BackgroundStyle {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return BackgroundStyle(
            p.getFloat("spacing", BackgroundStyle.DEFAULT_SPACING),
            p.getFloat("line", BackgroundStyle.DEFAULT_LINE_WIDTH),
            p.getInt("shade", BackgroundStyle.SHADE_MEDIUM),
        )
    }

    fun remember(c: Context, s: BackgroundStyle) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("spacing", s.spacing).putFloat("line", s.lineWidth).putInt("shade", s.shade).apply()
    }
}
