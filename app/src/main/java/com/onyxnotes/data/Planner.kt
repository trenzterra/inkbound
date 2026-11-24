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
    fun carryOver(
        strokes: List<Stroke>, texts: List<TextBox>, newPageId: Long, firstRow: Int = 0,
        rows: List<Int> = analyse(strokes, texts).filter { it.open }.map { it.row },
    ): Pair<List<Stroke>, List<TextBox>> {
        val open = rows
        val outS = ArrayList<Stroke>(); val outT = ArrayList<TextBox>()
        open.forEachIndexed { i, oldRow ->
            val newRow = firstRow + i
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

    private fun titleBox(pageId: Long, day: String, pageNo: Int = 1) =
        TextBox(IdGen.next(), pageId, BOX_X, 70f, PageGeometry.WIDTH - 2 * BOX_X,
            title(day) + (if (pageNo > 1) " · page $pageNo" else ""), 56f, android.graphics.Color.BLACK)

    /** Adds another page to [day] (after its last page); returns the new page's id. */
    fun addPageToDay(db: NotesDatabase, notebook: Notebook, day: String, usualHeight: Float, draft: Boolean = true): Long {
        val pages = db.listPages(notebook.id)
        val last = pages.indexOfLast { it.day == day }
        if (last < 0) return pageForDay(db, notebook, day, usualHeight)
        val id = db.insertPage(notebook.id, last + 1, PageTemplate.TASKS, usualHeight)
        db.setPageDay(id, day, carried = false)
        db.setPageDraft(id, draft, null)
        db.saveTexts(notebook.id, listOf(titleBox(id, day, pages.count { it.day == day } + 1)))
        return id
    }

    /** Height for a page that must hold [rows] task rows (at least the usual page height). */
    fun heightFor(rows: Int, usual: Float) = maxOf(usual, HEADER + (rows + 4) * ROW_H)

    // ---------------------------------------------------------------- carrying tasks forward

    /** Rows of [page] whose task is open and hasn't been carried forward yet. */
    fun uncarried(page: Page, strokes: List<Stroke>, texts: List<TextBox>): List<Int> =
        if (page.carried) emptyList() // carried as a whole (planners from before per-row tracking)
        else analyse(strokes, texts).filter { it.open && it.row !in page.carriedRows }.map { it.row }

    private class Source(val page: Page, val strokes: List<Stroke>, val texts: List<TextBox>, val rows: List<Int>)

    private fun sources(db: NotesDatabase, pages: List<Page>) = pages.map { p ->
        val s = db.loadStrokes(p.id); val t = db.loadTexts(p.id)
        Source(p, s, t, uncarried(p, s, t))
    }.filter { it.rows.isNotEmpty() }

    /** The latest day before [day] with pages you've written on (null if none). */
    private fun earlierDay(pages: List<Page>, day: String) = pages.filter { !it.draft }.mapNotNull { it.day }.filter { it < day }.maxOrNull()

    /** The arrow left in a moved task's box on the day it moved from. */
    const val MOVED_MARK = "→"

    /** "23\nNov": the day a moved task was first written, shown in its box. */
    fun originLabel(day: String): String = parse(day).let { d ->
        "${d.dayOfMonth}\n" + d.format(DateTimeFormatter.ofPattern("MMM", Locale.getDefault()))
    }

    /** The origin label in [row]'s box on a page, if the task there was moved in from another day. */
    fun originIn(texts: List<TextBox>, row: Int): String? =
        texts.firstOrNull { it.x < TEXT_X - 10f && it.text != MOVED_MARK && it.y >= HEADER && rowOf(it.y + 4f) == row }?.text

    private fun originBox(pageId: Long, row: Int, label: String): TextBox {
        val b = boxRect(row)
        return TextBox(IdGen.next(), pageId, b.left + 4f, b.top + 2f, BOX - 4f, label, 23f, android.graphics.Color.rgb(0x55, 0x55, 0x55))
    }

    /**
     * Copies the [sources]' rows onto [pageId] from [firstRow] on, each with the day it was first
     * written in its box; returns the rows moved, per source page.
     */
    private fun place(db: NotesDatabase, notebook: Notebook, pageId: Long, firstRow: Int, sources: List<Source>): Map<Long, List<Int>> {
        var row = firstRow
        val moved = LinkedHashMap<Long, List<Int>>()
        for (src in sources) {
            val (cs, ct) = carryOver(src.strokes, src.texts, pageId, row, src.rows)
            // Where each task came from: kept from earlier moves, else the day it's moving from.
            val labels = src.rows.mapIndexedNotNull { i, r ->
                val label = originIn(src.texts, r) ?: src.page.day?.let(::originLabel) ?: return@mapIndexedNotNull null
                originBox(pageId, row + i, label)
            }
            db.insertStrokes(notebook.id, cs)
            db.saveTexts(notebook.id, ct + labels)
            row += src.rows.size
            moved[src.page.id] = src.rows
        }
        return moved
    }

    /** Records [moved] rows as carried forward, and marks each one's box with an arrow. */
    fun markCarried(db: NotesDatabase, notebookId: Long, moved: Map<Long, List<Int>>) {
        for ((pageId, rows) in moved) {
            if (rows.isEmpty()) continue
            db.addCarriedRows(pageId, rows)
            // The date label (if the task had come from elsewhere) has moved on with it; the
            // arrow takes its place here.
            val texts = db.loadTexts(pageId)
            val labels = rows.mapNotNull { r -> texts.firstOrNull { it.x < TEXT_X - 10f && it.text != MOVED_MARK && it.y >= HEADER && rowOf(it.y + 4f) == r }?.id }
            db.deleteTexts(notebookId, labels)
            db.saveTexts(notebookId, rows.map { r ->
                val b = boxRect(r)
                // Left of the task area, so it's neither a task nor a tick.
                TextBox(IdGen.next(), pageId, b.left + 8f, b.top + 2f, BOX, MOVED_MARK, 44f, android.graphics.Color.rgb(0x66, 0x66, 0x66))
            })
        }
    }

    private fun encode(moved: Map<Long, List<Int>>): String =
        org.json.JSONObject().apply { moved.forEach { (k, v) -> put(k.toString(), org.json.JSONArray(v)) } }.toString()

    private fun decode(s: String?): Map<Long, List<Int>> = runCatching {
        val j = org.json.JSONObject(s ?: return emptyMap())
        j.keys().asSequence().associate { k -> k.toLong() to j.getJSONArray(k).let { a -> List(a.length()) { a.getInt(it) } } }
    }.getOrDefault(emptyMap())

    /**
     * Something was written on [pageId]: if it's a draft it becomes a real page, and the tasks it
     * carried over now count as carried (with arrows on the days they came from).
     */
    fun confirm(db: NotesDatabase, pageId: Long): Boolean {
        val pending = db.takeDraft(pageId) ?: return false
        val nb = db.readableDatabase.rawQuery("SELECT notebook_id FROM pages WHERE id=?", arrayOf(pageId.toString())).use { if (it.moveToFirst()) it.getLong(0) else return true }
        markCarried(db, nb, decode(pending))
        return true
    }

    /** A new page for [day] (or the new planner's untouched first page), titled; not yet a draft. */
    private fun newDayPage(db: NotesDatabase, notebook: Notebook, pages: List<Page>, day: String, height: Float): Long {
        val blank = pages.singleOrNull()?.takeIf { it.day == null && db.loadStrokes(it.id).isEmpty() && db.loadTexts(it.id).isEmpty() }
        val id = blank?.id ?: db.insertPage(notebook.id, pages.indexOfLast { it.day != null && it.day < day } + 1, PageTemplate.TASKS, height)
        db.setPageDay(id, day, carried = false)
        db.saveTexts(notebook.id, listOf(titleBox(id, day)))
        return id
    }

    /** Puts [sources]' tasks after what's already on [day]'s last page (or on a new page of the day if full). */
    private fun appendToDay(db: NotesDatabase, notebook: Notebook, day: String, sources: List<Source>, usualHeight: Float): Long {
        val dayPages = db.listPages(notebook.id).filter { it.day == day }
        val last = dayPages.last()
        val used = (analyse(db.loadStrokes(last.id), db.loadTexts(last.id)).maxOfOrNull { it.row } ?: -1) + 1
        val n = sources.sumOf { it.rows.size }
        val (target, first) = if (used + n <= rowCount(last.height)) last.id to used
            else addPageToDay(db, notebook, day, heightFor(n, usualHeight), draft = false) to 0
        markCarried(db, notebook.id, place(db, notebook, target, first, sources))
        return target
    }

    /**
     * Returns the page for [day] in planner [notebook], making it if needed (pages are kept in
     * date order). Today's page gets the unfinished tasks of the latest earlier day you wrote on:
     * a new page is a draft that keeps them only if you write on it (see [confirm]); if today's
     * page already exists, tasks still waiting (e.g. added after an early move) are added to it.
     */
    fun pageForDay(db: NotesDatabase, notebook: Notebook, day: String, usualHeight: Float, today: String = today()): Long {
        val pages = db.listPages(notebook.id)
        val earlier = if (day == today) earlierDay(pages, day) else null
        val src = earlier?.let { e -> sources(db, pages.filter { it.day == e }) }.orEmpty()
        pages.firstOrNull { it.day == day }?.let { existing ->
            if (src.isNotEmpty() && pages.filter { it.day == day }.none { it.draft }) appendToDay(db, notebook, day, src, usualHeight)
            return existing.id
        }
        val n = src.sumOf { it.rows.size }
        val id = newDayPage(db, notebook, pages, day, heightFor(n, usualHeight))
        val moved = place(db, notebook, id, 0, src)
        db.setPageDraft(id, true, if (moved.isEmpty()) null else encode(moved))
        return id
    }

    /**
     * "Move unfinished tasks to tomorrow", any time of day: copies [day]'s open tasks that haven't
     * moved on yet to the next day (after anything already there) and marks them as carried.
     * Returns the next day's page and how many tasks moved (0: nothing to move).
     */
    fun carryToNextDay(db: NotesDatabase, notebook: Notebook, day: String, usualHeight: Float): Pair<Long?, Int> {
        val next = parse(day).plusDays(1).toString()
        // This day's and the next day's drafts become real now (with whatever they were carrying),
        // before working out what's still to move, so nothing is copied twice.
        db.listPages(notebook.id).filter { (it.day == day || it.day == next) && it.draft }.forEach { confirm(db, it.id) }
        val pages = db.listPages(notebook.id)
        val src = sources(db, pages.filter { it.day == day })
        val n = src.sumOf { it.rows.size }
        if (n == 0) return null to 0
        val existing = pages.filter { it.day == next }
        if (existing.isEmpty()) {
            val id = newDayPage(db, notebook, pages, next, heightFor(n, usualHeight))
            markCarried(db, notebook.id, place(db, notebook, id, 0, src))
            return id to n
        }
        return appendToDay(db, notebook, next, src, usualHeight) to n
    }
}
