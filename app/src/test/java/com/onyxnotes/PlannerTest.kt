package com.onyxnotes

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.onyxnotes.backup.BackupManager
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Planner
import com.onyxnotes.data.Stroke
import com.onyxnotes.data.TextBox
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlannerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @Before fun init() { WorkManagerTestInitHelper.initializeTestWorkManager(ctx) }
    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks") }

    /** Handwriting across a task row. */
    private fun task(page: Long, row: Int, time: Long = 1000) = line(page, Planner.TEXT_X + 20, Planner.TEXT_X + 400, Planner.rowTop(row) + 50, time)
    /** A tick in a row's box. */
    private fun tick(page: Long, row: Int) = Planner.boxRect(row).let { b -> line(page, b.left + 10, b.right - 10, b.centerY(), 2000) }
    private fun line(page: Long, x0: Float, x1: Float, y: Float, time: Long) = Stroke(IdGen.next(), page, PenType.BALLPOINT, Color.BLACK, 3f,
        FloatArray(30) { i -> when (i % 3) { 0 -> x0 + (x1 - x0) * (i / 3) / 9f; 1 -> y + (i / 3 % 2) * 4f; else -> 0.5f } }, time)

    private fun planner(): Long = db.createNotebook("Planner", PageTemplate.TASKS)

    @Test fun rowsWithWritingButNoTickAreOpen() {
        val s = listOf(task(1, 0), tick(1, 0), task(1, 1), task(1, 3), tick(1, 5))
        val rows = Planner.analyse(s, listOf(TextBox(IdGen.next(), 1, Planner.TEXT_X, Planner.rowTop(2) + 20, 600f, "Call the bank", 34f, Color.BLACK)))
        assertEquals(listOf(0, 1, 2, 3, 5), rows.map { it.row })
        assertEquals(listOf(1, 2, 3), rows.filter { it.open }.map { it.row })
        assertTrue("a tick alone isn't a task", rows.single { it.row == 5 }.let { !it.hasTask && it.done })
        assertEquals("rows 1 and 3 by handwriting", 2, Planner.openCount(s, emptyList()))
    }

    @Test fun unfinishedTasksCarryOverToTodayOnce() {
        val nb = planner()
        val notebook = db.getNotebook(nb)!!
        // First open: the new planner's page becomes that day, with the date as a title.
        val mon = Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23")
        assertEquals(1, db.listPages(nb).size)
        assertEquals("2026-11-23", db.listPages(nb).single().day)
        assertTrue(db.loadTexts(mon).single().text.contains("23"))

        db.insertStrokes(nb, listOf(task(mon, 0, 111), tick(mon, 0), task(mon, 1, 222), task(mon, 4, 333)))
        assertTrue("writing makes the draft a real page", Planner.confirm(db, mon))

        // Next day: rows 1 and 4 (not ticked) are copied to rows 0 and 1; row 0 (done) isn't.
        val tue = Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-24")
        val carried = db.loadStrokes(tue)
        assertEquals(listOf(222L, 333L), carried.map { it.createdAt }.sorted())
        assertEquals(listOf(0, 1), carried.sortedBy { it.createdAt }.map { Planner.rowOf(it.bounds.centerY()) })
        assertEquals(2, Planner.openCount(carried, db.loadTexts(tue)))
        assertTrue(db.listPages(nb).first { it.id == tue }.draft)
        assertTrue("not carried until Tuesday is written on", db.listPages(nb).first { it.id == mon }.carriedRows.isEmpty())
        Planner.confirm(db, tue)
        assertEquals(setOf(1, 4), db.listPages(nb).first { it.id == mon }.carriedRows)
        // The moved tasks are marked with an arrow in their box; that's neither a task nor a tick.
        assertEquals(2, db.loadTexts(mon).count { it.text == "→" })
        assertEquals(2, Planner.openCount(db.loadStrokes(mon), db.loadTexts(mon)))
        // Monday's handwriting is unchanged.
        assertEquals(4, db.loadStrokes(mon).size)

        // Opening Tuesday again doesn't carry anything twice.
        assertEquals(tue, Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-24"))
        assertEquals(2, db.loadStrokes(tue).size)

        // Skipped days: Friday gets what was still open on Tuesday (one now ticked).
        db.insertStrokes(nb, listOf(tick(tue, 0)))
        Planner.confirm(db, tue)
        val fri = Planner.pageForDay(db, notebook, "2026-11-27", 1872f, today = "2026-11-27")
        assertEquals(listOf(333L), db.loadStrokes(fri).map { it.createdAt })
        assertEquals(listOf("2026-11-23", "2026-11-24", "2026-11-27"), db.listPages(nb).map { it.day })

        // Looking ahead or back with the calendar makes a page but carries nothing.
        val wed = Planner.pageForDay(db, notebook, "2026-11-25", 1872f, today = "2026-11-27")
        assertTrue(db.loadStrokes(wed).isEmpty())
        assertEquals(listOf("2026-11-23", "2026-11-24", "2026-11-25", "2026-11-27"), db.listPages(nb).map { it.day })
    }

    @Test fun aDayCanHaveSeveralPagesAndAllAreCarriedOver() {
        val nb = planner()
        val notebook = db.getNotebook(nb)!!
        val mon1 = Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23")
        val mon2 = Planner.addPageToDay(db, notebook, "2026-11-23", 1872f)
        assertEquals(listOf(mon1, mon2), db.listPages(nb).map { it.id })
        assertEquals(listOf("2026-11-23", "2026-11-23"), db.listPages(nb).map { it.day })
        assertTrue(db.loadTexts(mon2).single().text.endsWith("page 2"))
        // Going to the day still opens its first page.
        assertEquals(mon1, Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23"))

        db.insertStrokes(nb, listOf(task(mon1, 0, 1), task(mon1, 1, 2), tick(mon1, 1), task(mon2, 0, 3), task(mon2, 2, 4)))
        Planner.confirm(db, mon1); Planner.confirm(db, mon2)
        val tue = Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-24")
        Planner.confirm(db, tue)
        val carried = db.loadStrokes(tue).sortedBy { it.createdAt }
        assertEquals("open tasks from both pages, in order", listOf(1L, 3L, 4L), carried.map { it.createdAt })
        assertEquals(listOf(0, 1, 2), carried.map { Planner.rowOf(it.bounds.centerY()) })
        assertEquals(listOf(setOf(0), setOf(0, 2)), db.listPages(nb).filter { it.day == "2026-11-23" }.map { it.carriedRows })
        // The next day's pages come after both of Monday's.
        assertEquals(listOf(mon1, mon2, tue), db.listPages(nb).map { it.id })
    }

    @Test fun daysWithNothingWrittenLeaveNoPage() {
        val nb = planner()
        val notebook = db.getNotebook(nb)!!
        val mon = Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23")
        db.insertStrokes(nb, listOf(task(mon, 0, 7))); Planner.confirm(db, mon)

        // Tuesday is opened (with Monday's open task on it) but nothing is written: it goes.
        val tue = Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-24")
        assertEquals(1, db.loadStrokes(tue).size)
        assertEquals(1, db.discardDrafts(nb))
        assertEquals(listOf("2026-11-23"), db.listPages(nb).map { it.day })
        assertTrue(db.listPages(nb).single().carriedRows.isEmpty())

        // So Wednesday, the next day used, still gets Monday's open task.
        val wed = Planner.pageForDay(db, notebook, "2026-11-25", 1872f, today = "2026-11-25")
        assertEquals(listOf(7L), db.loadStrokes(wed).map { it.createdAt })
        Planner.confirm(db, wed)
        assertEquals(0, db.discardDrafts(nb))
        assertEquals(listOf("2026-11-23", "2026-11-25"), db.listPages(nb).map { it.day })
        assertEquals(setOf(0), db.listPages(nb).first().carriedRows)

        // An extra page left empty goes too; the day's own page stays.
        Planner.addPageToDay(db, notebook, "2026-11-25", 1872f)
        assertEquals(1, db.discardDrafts(nb))
        assertEquals(2, db.listPages(nb).size)
    }

    @Test fun tasksCanBeMovedToTomorrowEarlyWithoutDuplicates() {
        val nb = planner()
        val notebook = db.getNotebook(nb)!!
        val mon = Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23")
        db.insertStrokes(nb, listOf(task(mon, 0, 1), task(mon, 1, 2), tick(mon, 1))); Planner.confirm(db, mon)

        // Monday 6 pm: move what's open to Tuesday.
        val (tue, n) = Planner.carryToNextDay(db, notebook, "2026-11-23", 1872f)
        assertEquals(1, n)
        assertFalse("made on request, so it's a real page", db.listPages(nb).first { it.id == tue }.draft)
        assertEquals(listOf(1L), db.loadStrokes(tue!!).map { it.createdAt })
        assertEquals(setOf(0), db.listPages(nb).first { it.id == mon }.carriedRows)
        // Again: nothing more to move.
        assertEquals(0, Planner.carryToNextDay(db, notebook, "2026-11-23", 1872f).second)

        // Monday 9 pm: a new task; moving again adds only that one, under the first.
        db.insertStrokes(nb, listOf(task(mon, 2, 3)))
        assertEquals(1, Planner.carryToNextDay(db, notebook, "2026-11-23", 1872f).second)
        val onTue = db.loadStrokes(tue).sortedBy { it.createdAt }
        assertEquals(listOf(1L, 3L), onTue.map { it.createdAt })
        assertEquals(listOf(0, 1), onTue.map { Planner.rowOf(it.bounds.centerY()) })

        // Monday 11 pm: one more; Tuesday morning picks it up automatically, after the others.
        db.insertStrokes(nb, listOf(task(mon, 3, 4)))
        assertEquals(tue, Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-24"))
        assertEquals(listOf(1L, 3L, 4L), db.loadStrokes(tue).sortedBy { it.createdAt }.map { it.createdAt })
        // And never twice.
        Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-24")
        assertEquals(3, db.loadStrokes(tue).size)
        assertEquals(listOf("2026-11-23", "2026-11-24"), db.listPages(nb).map { it.day })
    }

    @Test fun movedTasksShowTheDayTheyCameFrom() {
        val nb = planner()
        val notebook = db.getNotebook(nb)!!
        val mon = Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23")
        db.insertStrokes(nb, listOf(task(mon, 0, 1))); Planner.confirm(db, mon)
        val tue = Planner.carryToNextDay(db, notebook, "2026-11-23", 1872f).first!!
        assertEquals(Planner.originLabel("2026-11-23"), Planner.originIn(db.loadTexts(tue), 0))
        assertTrue(Planner.originLabel("2026-11-23").startsWith("23"))
        // The label is neither a task nor a tick.
        assertEquals(1, Planner.openCount(db.loadStrokes(tue), db.loadTexts(tue)))

        // Moved again: Wednesday still says it came from the 23rd; Tuesday's box shows the arrow.
        val wed = Planner.carryToNextDay(db, notebook, "2026-11-24", 1872f).first!!
        assertEquals(Planner.originLabel("2026-11-23"), Planner.originIn(db.loadTexts(wed), 0))
        assertEquals(null, Planner.originIn(db.loadTexts(tue), 0))
        assertEquals(1, db.loadTexts(tue).count { it.text == Planner.MOVED_MARK })
    }

    @Test fun movingIntoAFullDayContinuesOnAnotherPage() {
        val nb = planner()
        val notebook = db.getNotebook(nb)!!
        val mon = Planner.pageForDay(db, notebook, "2026-11-23", 1872f, today = "2026-11-23")
        db.insertStrokes(nb, (0 until 5).map { task(mon, it, it.toLong()) }); Planner.confirm(db, mon)
        val tue = Planner.pageForDay(db, notebook, "2026-11-24", 1872f, today = "2026-11-23")
        val rows = Planner.rowCount(db.listPages(nb).first { it.id == tue }.height)
        db.insertStrokes(nb, (0 until rows).map { task(tue, it, 100L + it) }); Planner.confirm(db, tue)
        assertEquals(5, Planner.carryToNextDay(db, notebook, "2026-11-23", 1872f).second)
        val tuePages = db.listPages(nb).filter { it.day == "2026-11-24" }
        assertEquals(2, tuePages.size)
        assertEquals(5, db.loadStrokes(tuePages[1].id).size)
    }

    @Test fun plannerDaysSurviveBackupAndRestore() {
        val nb = planner()
        val mon = Planner.pageForDay(db, db.getNotebook(nb)!!, "2026-11-23", 1872f, today = "2026-11-23")
        db.insertStrokes(nb, listOf(task(mon, 0)))
        Planner.confirm(db, mon)
        Planner.confirm(db, Planner.pageForDay(db, db.getNotebook(nb)!!, "2026-11-24", 1872f, today = "2026-11-24"))
        val bytes = ByteArrayOutputStream().also { BackupManager.writeBackup(ctx, it) }.toByteArray()
        db.deleteNotebook(nb)
        BackupManager.restore(ctx, ByteArrayInputStream(bytes))
        val pages = db.listPages(db.listNotebooks().single().id)
        assertEquals(listOf("2026-11-23", "2026-11-24"), pages.map { it.day })
        assertEquals(listOf(setOf(0), emptySet<Int>()), pages.map { it.carriedRows })
        assertFalse(pages.any { it.template != PageTemplate.TASKS })
    }
}
