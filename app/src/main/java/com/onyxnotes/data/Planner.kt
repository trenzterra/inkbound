package com.onyxnotes.data

import android.graphics.RectF
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Planner notebooks ([PageTemplate.TASKS]): one page per day, a row per task with a checkbox
 * at the left. You write a task in a row and tick its box with the pen when it's done; any
 * writing in the box counts as a tick. When a new day starts, rows with writing but no tick
 * are copied to the new day's page ("carried over").
 *
 * All sizes are page units.
 */
object Planner {
    /** Space at the top for the date. */
    const val HEADER = 210f
    const val ROW_H = 104f
    const val BOX_X = 44f
    const val BOX = 56f
    /** Where a task's writing starts (everything left of this in a row is the checkbox). */
    const val TEXT_X = BOX_X + BOX + 30f

    fun rowCount(pageH: Float) = ((pageH - HEADER - 20f) / ROW_H).toInt().coerceAtLeast(1)
    fun rowTop(row: Int) = HEADER + row * ROW_H
    fun boxRect(row: Int): RectF {
        val top = rowTop(row) + (ROW_H - BOX) / 2f
        return RectF(BOX_X, top, BOX_X + BOX, top + BOX)
    }

    /** Which row a point is in (null in the header). */
    fun rowOf(y: Float): Int? = if (y < HEADER) null else ((y - HEADER) / ROW_H).toInt()

    /** A task row: whether something is written in it and whether its box is ticked. */
    data class RowState(val row: Int, val hasTask: Boolean, val done: Boolean) {
        val open get() = hasTask && !done
    }

    private fun isTick(s: Stroke) = s.bounds.centerX() < TEXT_X - 10f

    /** The state of every row that has anything in it, in order. */
    fun analyse(strokes: List<Stroke>, texts: List<TextBox>): List<RowState> {
        val task = HashSet<Int>(); val ticked = HashSet<Int>()
        for (s in strokes) {
            val row = rowOf(s.bounds.centerY()) ?: continue
            if (isTick(s)) ticked += row else task += row
        }
        for (t in texts) {
            val row = rowOf(t.y + t.size / 2) ?: continue
            if (t.x >= TEXT_X - 10f) task += row
        }
        return (task + ticked).sorted().map { RowState(it, it in task, it in ticked) }
    }

    fun openCount(strokes: List<Stroke>, texts: List<TextBox>) = analyse(strokes, texts).count { it.open }

    /**
     * The writing of the unfinished tasks on a page, moved into rows 0, 1, 2… of a new page
     * (new ids; times are kept so writing stays linked to its audio).
     */
    fun carryOver(strokes: List<Stroke>, texts: List<TextBox>, newPageId: Long): Pair<List<Stroke>, List<TextBox>> {
        val open = analyse(strokes, texts).filter { it.open }.map { it.row }
        val outS = ArrayList<Stroke>(); val outT = ArrayList<TextBox>()
        open.forEachIndexed { newRow, oldRow ->
            val dy = rowTop(newRow) - rowTop(oldRow)
            for (s in strokes) {
                if (rowOf(s.bounds.centerY()) != oldRow || isTick(s)) continue
                val p = s.points.copyOf()
                var i = 1
                while (i < p.size) { p[i] += dy; i += 3 }
                outS += Stroke(IdGen.next(), newPageId, s.pen, s.color, s.width, p, s.createdAt)
            }
            for (t in texts) {
                if (rowOf(t.y + t.size / 2) != oldRow || t.x < TEXT_X - 10f) continue
                outT += t.copy(id = IdGen.next(), pageId = newPageId, y = t.y + dy)
            }
        }
        return outS to outT
    }

    // ---------------------------------------------------------------- days

    fun today(): String = LocalDate.now().toString()
    fun parse(day: String): LocalDate = LocalDate.parse(day)

    /** "Tuesday, 24 November 2026" */
    fun title(day: String): String = parse(day).format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.getDefault()))
    /** "Tue 24 Nov" */
    fun shortLabel(day: String): String = parse(day).format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault()))

    private fun titleBox(pageId: Long, day: String) =
        TextBox(IdGen.next(), pageId, BOX_X, 70f, PageGeometry.WIDTH - 2 * BOX_X, title(day), 56f, android.graphics.Color.BLACK)

    /** Height for a page that must hold [rows] task rows (at least the usual page height). */
    fun heightFor(rows: Int, usual: Float) = maxOf(usual, HEADER + (rows + 4) * ROW_H)

    /**
     * Returns the page for [day] in planner [notebook], making it if needed. Pages are kept in
     * date order. When the page for [today] is made, the unfinished tasks of the latest earlier
     * day are carried over to it (once).
     */
    fun pageForDay(db: NotesDatabase, notebook: Notebook, day: String, usualHeight: Float, today: String = today()): Long {
        val pages = db.listPages(notebook.id)
        pages.firstOrNull { it.day == day }?.let { return it.id }

        // A new planner's first page, still empty: it becomes this day.
        val blank = pages.singleOrNull()?.takeIf { it.day == null && db.loadStrokes(it.id).isEmpty() && db.loadTexts(it.id).isEmpty() }
        val earlier = pages.filter { it.day != null && it.day < day }.maxByOrNull { it.day!! }
        val carryFrom = if (day == today) earlier?.takeIf { !it.carried } else null
        val carriedS: List<Stroke>; val carriedT: List<TextBox>
        val fromStrokes = carryFrom?.let { db.loadStrokes(it.id) }.orEmpty()
        val fromTexts = carryFrom?.let { db.loadTexts(it.id) }.orEmpty()
        val openRows = analyse(fromStrokes, fromTexts).count { it.open }

        val pageId = if (blank != null) {
            blank.id
        } else {
            // After the last page dated before this day (undated pages stay where they are).
            val before = pages.indexOfLast { it.day != null && it.day < day }
            db.insertPage(notebook.id, before + 1, PageTemplate.TASKS, heightFor(openRows, usualHeight))
        }
        db.setPageDay(pageId, day, carried = false)
        db.saveTexts(notebook.id, listOf(titleBox(pageId, day)))
        if (carryFrom != null) {
            val (s, t) = carryOver(fromStrokes, fromTexts, pageId)
            carriedS = s; carriedT = t
            db.insertStrokes(notebook.id, carriedS)
            db.saveTexts(notebook.id, carriedT)
            db.setPageDay(carryFrom.id, carryFrom.day, carried = true)
        }
        return pageId
    }
}
