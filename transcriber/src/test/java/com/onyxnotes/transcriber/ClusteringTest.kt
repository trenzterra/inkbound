package com.onyxnotes.transcriber

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

class ClusteringTest {
    private fun unit(v: FloatArray): FloatArray { val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat(); return FloatArray(v.size) { v[it] / n } }

    /** [perGroup] noisy copies of each of [groups] random directions. */
    private fun data(groups: Int, perGroup: Int, noise: Float, seed: Long = 1): Pair<List<FloatArray>, IntArray> {
        val r = Random(seed)
        val centres = List(groups) { unit(FloatArray(64) { r.nextGaussian().toFloat() }) }
        val v = ArrayList<FloatArray>(); val truth = ArrayList<Int>()
        repeat(perGroup) { for (g in 0 until groups) { v += unit(FloatArray(64) { centres[g][it] + noise * r.nextGaussian().toFloat() / 8 }); truth += g } }
        return v to truth.toIntArray()
    }

    /** True if the labels split the items exactly like the truth (whatever the numbering). */
    private fun same(a: IntArray, b: IntArray): Boolean {
        val m = HashMap<Int, Int>(); val back = HashMap<Int, Int>()
        for (i in a.indices) {
            if (m.getOrPut(a[i]) { b[i] } != b[i]) return false
            if (back.getOrPut(b[i]) { a[i] } != a[i]) return false
        }
        return true
    }

    @Test fun findsTheNumberOfGroupsByThreshold() {
        val (v, truth) = data(4, 30, 0.8f)
        val labels = Clustering.averageLinkage(v, null, Diarizer.DEFAULT_THRESHOLD)
        assertEquals(4, labels.max() + 1)
        assert(same(labels, truth))
    }

    @Test fun givenNumberOfGroups() {
        val (v, truth) = data(3, 20, 0.8f)
        val labels = Clustering.averageLinkage(v, 3, Diarizer.DEFAULT_THRESHOLD)
        assertEquals(3, labels.max() + 1)
        assert(same(labels, truth))
        assertEquals(2, Clustering.averageLinkage(v, 2, 0.6).max() + 1)
    }

    @Test fun oneVoiceStaysOneGroup() {
        val (v, _) = data(1, 50, 1.0f)
        assertEquals(1, Clustering.averageLinkage(v, null, 0.6).max() + 1)
    }

    @Test fun edgeCases() {
        assertEquals(0, Clustering.averageLinkage(emptyList(), null, 0.6).size)
        assertEquals(0, Clustering.averageLinkage(listOf(FloatArray(4) { 0.5f }), 3, 0.6)[0])
        val two = listOf(unit(floatArrayOf(1f, 0f)), unit(floatArrayOf(0f, 1f)))
        val l = Clustering.averageLinkage(two, 5, 0.6) // more groups asked for than items
        assertNotEquals(l[0], l[1])
    }
}
