package com.onyxnotes

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.onyxnotes.data.IdGen
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.data.PenType
import com.onyxnotes.data.Stroke
import com.onyxnotes.ink.InkClipboard
import com.onyxnotes.ink.Selection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class SelectionAndMoveTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val db get() = NotesDatabase.get(ctx)

    @After fun tearDown() { db.writableDatabase.execSQL("DELETE FROM notebooks") }

    /** A horizontal stroke from (x0, y) to (x1, y). */
    private fun line(x0: Float, x1: Float, y: Float, pageId: Long = 1) = Stroke(
        IdGen.next(), pageId, PenType.BALLPOINT, Color.BLACK, 4f,
        FloatArray(30) { i -> when (i % 3) { 0 -> x0 + (x1 - x0) * (i / 3) / 9f; 1 -> y; else -> 0.5f } }
    )

    /** A rectangular lasso (x,y,p triples). */
    private fun box(l: Float, t: Float, r: Float, b: Float) = floatArrayOf(l, t, .5f, r, t, .5f, r, b, .5f, l, b, .5f)

    // ------------------------------------------------------------------ selection

    @Test fun lassoSelectsStrokesMostlyInside() {
        val inside = line(110f, 190f, 150f)
        val outside = line(400f, 500f, 150f)
        val half = line(150f, 250f, 160f)   // half in, half out → not selected (needs 60%)
        val mostly = line(120f, 220f, 170f) // 80% in → selected
        val got = Selection.lasso(listOf(inside, outside, half, mostly), box(100f, 100f, 200f, 200f))
        assertEquals(setOf(inside.id, mostly.id), got.map { it.id }.toSet())
    }

    @Test fun lassoWorksWithIrregularShapes() {
        // An L-shaped lasso: a stroke in the notch must not be selected.
        val l = floatArrayOf(0f, 0f, 1f, 100f, 0f, 1f, 100f, 50f, 1f, 50f, 50f, 1f, 50f, 100f, 1f, 0f, 100f, 1f)
        assertTrue(Selection.contains(l, 25f, 75f))
        assertFalse(Selection.contains(l, 75f, 75f))
        val inNotch = line(60f, 90f, 80f)
        val inArm = line(10f, 40f, 80f)
        assertEquals(listOf(inArm.id), Selection.lasso(listOf(inNotch, inArm), l).map { it.id })
    }

    @Test fun areaEraserRemovesOnlyWhatItTouches() {
        // A horizontal line from x=100 to 500 with points only at its ends.
        val s = com.onyxnotes.data.Stroke(1, 1, com.onyxnotes.data.PenType.BALLPOINT, 0, 3f,
            floatArrayOf(100f, 100f, 0.5f, 500f, 100f, 0.5f), createdAt = 1234)
        // Rub out the middle with a vertical swipe at x=300.
        val pieces = Selection.eraseArea(s, floatArrayOf(300f, 50f, 1f, 300f, 150f, 1f), 14f)!!
        assertEquals(2, pieces.size)
        fun xs(st: com.onyxnotes.data.Stroke) = (0 until st.pointCount).map { st.points[it * 3] }
        val left = pieces.minBy { xs(it).min() }; val right = pieces.maxBy { xs(it).min() }
        assertEquals(100f, xs(left).min(), 0.01f); assertTrue(xs(left).max() < 300f - 14f)
        assertEquals(500f, xs(right).max(), 0.01f); assertTrue(xs(right).min() > 300f + 14f)
        assertTrue("pieces keep pen, width and time", pieces.all { it.createdAt == 1234L && it.width == 3f && it.id != s.id })
        // Missing it leaves the stroke alone; covering it all leaves nothing.
        assertEquals(null, Selection.eraseArea(s, floatArrayOf(300f, 300f, 1f, 300f, 400f, 1f), 14f))
        assertTrue(Selection.eraseArea(s, floatArrayOf(90f, 100f, 1f, 510f, 100f, 1f), 14f)!!.isEmpty())
        // Erasing the end trims it.
        val trimmed = Selection.eraseArea(s, floatArrayOf(500f, 100f, 1f), 30f)!!.single()
        assertTrue((0 until trimmed.pointCount).maxOf { trimmed.points[it * 3] } < 500f - 25f)
        assertEquals(41, Selection.densify(floatArrayOf(0f, 0f, 0f, 400f, 0f, 1f), 10f).size / 3)
    }

    @Test fun fingerTapsFindTheNearestStrokeWithinReach() {
        val a = line(100f, 300f, 100f)
        val b = line(100f, 300f, 160f)
        assertEquals(b, Selection.nearest(listOf(a, b), 200f, 140f, 60f)) // 20 from b, 40 from a
        assertEquals(a, Selection.nearest(listOf(a, b), 200f, 125f, 60f))
        assertEquals(a, Selection.nearest(listOf(a, b), 350f, 90f, 60f)) // past the end of the line
        assertEquals(null, Selection.nearest(listOf(a, b), 200f, 400f, 60f))
    }

    @Test fun tapHitsTheTopmostStroke() {
        val under = line(0f, 100f, 50f)
        val over = line(0f, 100f, 52f)
        assertEquals(over.id, Selection.hit(listOf(under, over), 50f, 51f)?.id)
        assertNull(Selection.hit(listOf(under, over), 50f, 300f))
        assertTrue(Selection.isTap(floatArrayOf(10f, 10f, 1f, 14f, 12f, 1f)))
        assertFalse(Selection.isTap(floatArrayOf(10f, 10f, 1f, 80f, 12f, 1f)))
    }

    @Test fun moveKeepsIdentityAndShiftsPoints() {
        val s = line(0f, 90f, 10f)
        val m = Selection.moved(listOf(s), 30f, -5f).single()
        assertEquals(s.id, m.id); assertEquals(s.createdAt, m.createdAt)
        assertEquals(30f, m.points[0], 0f); assertEquals(5f, m.points[1], 0f)
        assertEquals(s.points[2], m.points[2], 0f) // pressure untouched
        assertEquals(10f, s.points[1], 0f)         // original not modified
    }

    @Test fun copiesGetNewIdsAndLandOnTop() {
        val a = line(0f, 10f, 0f); val b = line(0f, 10f, 20f)
        Thread.sleep(2)
        val copies = Selection.copies(listOf(a, b), pageId = 7, dx = 40f, dy = 40f)
        assertEquals(2, copies.size)
        assertTrue(copies.all { it.pageId == 7L && it.id != a.id && it.id != b.id })
        assertNotEquals(copies[0].id, copies[1].id)
        assertTrue(copies.all { it.createdAt > b.createdAt })
        assertEquals(40f, copies[0].points[0], 0f)
    }

    @Test fun recolourAndClipboard() {
        val a = line(0f, 10f, 0f)
        assertEquals(Color.RED, Selection.recoloured(listOf(a), Color.RED).single().color)
        InkClipboard.copy(listOf(a))
        assertFalse(InkClipboard.isEmpty)
        assertEquals(1L, InkClipboard.sourcePageId)
    }

    @Test fun pastedAndMovedStrokesPersist() {
        val nb = db.createNotebook("N", PageTemplate.BLANK)
        val page = db.listPages(nb).single()
        val s = line(0f, 100f, 100f, page.id)
        db.insertStrokes(nb, listOf(s))
        val moved = Selection.moved(listOf(s), 10f, 10f)
        db.insertStrokes(nb, moved) // same id → updated, not duplicated
        val pasted = Selection.copies(moved, page.id, 40f, 40f)
        db.insertStrokes(nb, pasted)
        val stored = db.loadStrokes(page.id)
        assertEquals(2, stored.size)
        assertEquals(110f, stored.first { it.id == s.id }.points[1], 0f)
    }

    // ------------------------------------------------------------------ move to

    @Test fun moveSubNotebookIntoAnotherSubNotebook() {
        val physics = db.createNotebook("Physics", PageTemplate.BLANK)
        val mech = db.createNotebook("Mechanics", PageTemplate.BLANK, physics)
        val optics = db.createNotebook("Optics", PageTemplate.BLANK, physics)
        val lenses = db.createNotebook("Lenses", PageTemplate.BLANK, physics)
        db.insertStrokes(lenses, listOf(line(0f, 10f, 10f, db.listPages(lenses).single().id)))

        assertTrue(db.moveNotebookTo(lenses, optics))
        assertEquals(listOf("Mechanics", "Optics"), db.listChildren(physics).map { it.title })
        assertEquals(listOf("Lenses"), db.listChildren(optics).map { it.title })
        assertEquals(1, db.loadStrokes(db.listPages(lenses).single().id).size) // contents come along

        // Moved to the end of its new list.
        db.createNotebook("Mirrors", PageTemplate.BLANK, optics)
        assertTrue(db.moveNotebookTo(mech, optics))
        assertEquals(listOf("Lenses", "Mirrors", "Mechanics"), db.listChildren(optics).map { it.title })
    }

    @Test fun cannotMoveANotebookInsideItself() {
        val a = db.createNotebook("A", PageTemplate.BLANK)
        val b = db.createNotebook("B", PageTemplate.BLANK, a)
        val c = db.createNotebook("C", PageTemplate.BLANK, b)
        assertFalse(db.moveNotebookTo(a, c))
        assertFalse(db.moveNotebookTo(a, a))
        assertFalse(db.moveNotebookTo(b, c))
        assertEquals(a, db.getNotebook(b)!!.parentId)
        assertNull(db.getNotebook(a)!!.parentId)
    }

    @Test fun moveToTopLevelAndBack() {
        val a = db.createNotebook("A", PageTemplate.BLANK)
        val b = db.createNotebook("B", PageTemplate.BLANK, a)
        db.createNotebook("Inside B", PageTemplate.BLANK, b)
        assertTrue(db.moveNotebookTo(b, null))
        assertEquals(setOf("A", "B"), db.listNotebooks().map { it.title }.toSet())
        assertEquals(1, db.getNotebook(b)!!.childCount)
        assertTrue(db.moveNotebookTo(a, b)) // a top-level notebook can become a sub-notebook too
        assertEquals(listOf("B"), db.listNotebooks().map { it.title })
        val tree = db.tree().map { it.first.title to it.second }
        assertEquals(listOf("B" to 0, "Inside B" to 1, "A" to 1), tree)
    }
}
