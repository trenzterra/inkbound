package com.onyxnotes.transcriber

import com.onyxnotes.transcribe.PcmSource
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Someone ([speaker], counted from 0 in order of first appearance) talking from [startMs] to [endMs]. */
data class SpeakerTurn(val startMs: Long, val endMs: Long, val speaker: Int)

/** Finds who is speaking when in a 10 s window: per frame, log-probabilities of the 7 speaker combinations. */
fun interface SegmentationModel { fun run(window: FloatArray): Array<FloatArray> }

/** A voiceprint of a stretch of speech, from its [Fbank] features. */
fun interface EmbeddingModel { fun embed(features: Array<FloatArray>): FloatArray }

/**
 * Speaker diarization ("who spoke when"), entirely on the phone:
 *
 *  1. A segmentation model (pyannote 3.0) looks at 10-second windows, [step] apart, and says for
 *     each ~17 ms frame which of up to three local speakers is talking.
 *  2. For each local speaker in a window, the speech where only they talk gets a voiceprint
 *     from the embedding model.
 *  3. Voiceprints are grouped (average-linkage clustering on cosine distance), either into a
 *     number of speakers you give, or into as many as there are clearly different voices.
 *  4. The windows' frame decisions are combined, speaker by speaker, into turns.
 */
class Diarizer(
    private val segmentation: SegmentationModel,
    private val embedding: EmbeddingModel,
    private val step: Int = 2 * SR,
) {
    companion object {
        const val SR = 16_000
        const val WINDOW = 160_000
        /** The segmentation model's frames: 589 per window, 270 samples apart, 991 samples wide. */
        const val FRAMES = 589
        const val FRAME_STEP = 270
        private const val FRAME_SIZE = 991
        /** Voices closer than this (1 − cosine similarity) count as the same person when guessing how many there are. */
        const val DEFAULT_THRESHOLD = 0.6
        /** Speech needed (only that person talking) in a window to take a voiceprint. */
        private const val MIN_CLEAN_SECONDS = 1.0
        /** At most this many voiceprints are clustered; the rest are just matched to the groups found. */
        private const val MAX_CLUSTERED = 2500

        /** Which local speakers each of the 7 classes means (bit 0 = speaker 0, …). */
        private val POWERSET = intArrayOf(0, 1, 2, 4, 3, 5, 6)
    }

    /** A voiceprint of local speaker [local] in window [chunk], from [seconds] of their speech. */
    class Item(val chunk: Int, val local: Int, val seconds: Double, val emb: FloatArray)

    /**
     * Diarizes the audio from [src] (16 kHz mono). [speakers] is how many people there are, or
     * null to work it out. [totalSamples] is only for [progress] (0–100). Null if cancelled.
     */
    fun run(
        src: PcmSource, totalSamples: Long, speakers: Int?,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false },
        threshold: Double = DEFAULT_THRESHOLD,
    ): List<SpeakerTurn>? {
        val buf = FloatArray(WINDOW)
        var valid = readFully(src, buf, 0, WINDOW)
        val starts = ArrayList<Long>()
        val activity = ArrayList<ByteArray>() // per window: per frame, a bit per local speaker
        val items = ArrayList<Item>()
        var start = 0L
        while (true) {
            if (cancelled()) return null
            if (valid < WINDOW) java.util.Arrays.fill(buf, valid, WINDOW, 0f)
            val act = frameActivity(segmentation.run(buf))
            val c = starts.size
            starts += start; activity += act
            items += voiceprints(c, buf, valid, act)
            if (totalSamples > 0) progress(((start + WINDOW).coerceAtMost(totalSamples) * 100 / totalSamples).toInt().coerceIn(0, 99))
            if (valid < WINDOW) break // this window already reached the end
            System.arraycopy(buf, step, buf, 0, WINDOW - step)
            val got = readFully(src, buf, WINDOW - step, step)
            if (got == 0) break // the audio ended exactly at the window's end
            valid = WINDOW - step + got
            start += step
        }
        val totalLen = start + valid
        val turns = combine(starts, activity, items, speakers, threshold, totalLen)
        progress(100)
        return turns
    }

    private fun readFully(src: PcmSource, dst: FloatArray, off: Int, len: Int): Int {
        var n = 0
        while (n < len) { val r = src.read(dst, off + n, len - n); if (r < 0) break; n += r }
        return n
    }

    /** The most likely speaker combination for each frame, as a bit mask. */
    private fun frameActivity(logits: Array<FloatArray>): ByteArray = ByteArray(FRAMES) { f ->
        if (f >= logits.size) return@ByteArray 0
        val row = logits[f]
        var best = 0
        for (k in 1 until row.size) if (row[k] > row[best]) best = k
        POWERSET[best].toByte()
    }

    /** Voiceprints for the local speakers in a window, from the frames where only they talk. */
    private fun voiceprints(chunk: Int, buf: FloatArray, valid: Int, act: ByteArray): List<Item> {
        val out = ArrayList<Item>(3)
        for (s in 0 until 3) {
            val bit = 1 shl s
            var frames = 0
            for (f in 0 until FRAMES) if (act[f].toInt() == bit) frames++
            val seconds = frames * FRAME_STEP.toDouble() / SR
            if (seconds < MIN_CLEAN_SECONDS) continue
            val samples = FloatArray(frames * FRAME_STEP)
            var n = 0
            for (f in 0 until FRAMES) if (act[f].toInt() == bit) {
                val a = f * FRAME_STEP
                val b = (a + FRAME_STEP).coerceAtMost(valid)
                if (b > a) { System.arraycopy(buf, a, samples, n, b - a); n += b - a }
            }
            if (n < 1600) continue
            val feats = Fbank.compute(samples, n)
            Fbank.subtractMean(feats)
            out += Item(chunk, s, seconds, normalize(embedding.embed(feats)))
        }
        return out
    }

    /** Groups the voiceprints and turns the windows' frame decisions into turns. */
    internal fun combine(
        starts: List<Long>, activity: List<ByteArray>, items: List<Item>,
        speakers: Int?, threshold: Double, totalLen: Long,
    ): List<SpeakerTurn> {
        if (items.isEmpty()) return emptyList()
        // 1. Group (a sample of) the voiceprints.
        val sample = if (items.size <= MAX_CLUSTERED) items.indices.toList()
                     else items.indices.sortedByDescending { items[it].seconds }.take(MAX_CLUSTERED).sorted()
        val vectors = sample.map { items[it].emb }
        val weights = DoubleArray(sample.size) { items[sample[it]].seconds }
        val tree = Clustering.dendrogram(vectors)
        val minSeconds = maxOf(10.0, 0.01 * weights.sum())
        var centroids = Clustering.groups(tree, vectors, weights, threshold, minSeconds)
        if (speakers != null) {
            // Too few clearly different voices: split more finely until there are enough.
            var t = threshold
            while (centroids.size < speakers && t > 0.15) { t -= 0.05; centroids = Clustering.groups(tree, vectors, weights, t, minSeconds) }
            // Too many: join the most alike until there are as many as you said.
            centroids = Clustering.mergeTo(centroids, speakers)
        }
        val g = centroids.size
        val centroidVectors = centroids.map { it.first }

        // 2. Each local speaker in a window → its closest group (two people in one window never share one).
        val assign = HashMap<Long, Int>() // chunk * 4 + local → group
        items.groupBy { it.chunk }.forEach { (chunk, list) ->
            val sims = Array(list.size) { i -> FloatArray(g) { k -> dot(list[i].emb, centroidVectors[k]) } }
            val usedRow = BooleanArray(list.size); val usedCol = BooleanArray(g)
            repeat(minOf(list.size, g)) {
                var bi = -1; var bk = -1; var best = Float.NEGATIVE_INFINITY
                for (i in list.indices) if (!usedRow[i]) for (k in 0 until g) if (!usedCol[k] && sims[i][k] > best) { best = sims[i][k]; bi = i; bk = k }
                if (bi < 0) return@repeat
                usedRow[bi] = true; usedCol[bk] = true
                assign[chunk * 4L + list[bi].local] = bk
            }
        }

        // 3. Add up, per global frame, how many windows heard each group and how many people spoke.
        val nF = ((totalLen + FRAME_STEP - 1) / FRAME_STEP).toInt() + FRAMES
        val score = Array(g) { FloatArray(nF) }
        val cover = FloatArray(nF); val count = FloatArray(nF)
        for (c in starts.indices) {
            val f0 = (starts[c].toDouble() / FRAME_STEP).roundToInt()
            val act = activity[c]
            val map = IntArray(3) { s -> assign[c * 4L + s] ?: -1 }
            for (f in 0 until FRAMES) {
                val idx = f0 + f
                if (idx >= nF) break
                cover[idx] += 1f
                val a = act[f].toInt()
                count[idx] += Integer.bitCount(a).toFloat()
                for (s in 0 until 3) if (a and (1 shl s) != 0 && map[s] >= 0) score[map[s]][idx] += 1f
            }
        }
        // 4. In each frame, the most likely groups, as many as the number of people speaking.
        val on = Array(g) { BooleanArray(nF) }
        val order = IntArray(g)
        for (f in 0 until nF) {
            val cv = cover[f].coerceAtLeast(1f)
            val n = (count[f] / cv).roundToInt().coerceAtMost(g)
            if (n == 0) continue
            for (k in 0 until g) order[k] = k
            val sorted = order.sortedByDescending { score[it][f] }
            for (r in 0 until n) { val k = sorted[r]; if (score[k][f] > 0) on[k][f] = true }
        }
        // 5. Frames → turns: close gaps under 0.5 s, drop bits under 0.3 s.
        val raw = ArrayList<Triple<Double, Double, Int>>()
        val endSec = totalLen.toDouble() / SR
        for (k in 0 until g) {
            val runs = ArrayList<IntArray>()
            var i = 0
            while (i < nF) {
                if (!on[k][i]) { i++; continue }
                var j = i
                while (j < nF && on[k][j]) j++
                if (runs.isNotEmpty() && (i - runs.last()[1]) * FRAME_STEP.toDouble() / SR < 0.5) runs.last()[1] = j
                else runs += intArrayOf(i, j)
                i = j
            }
            for (r in runs) {
                val s0 = ((r[0] * FRAME_STEP + FRAME_SIZE / 2) - 0.5 * FRAME_STEP) / SR
                val s1 = (r[1] * FRAME_STEP + FRAME_SIZE / 2).toDouble() / SR
                if (s1 - s0 >= 0.3) raw += Triple(s0.coerceAtLeast(0.0), s1.coerceAtMost(endSec), k)
            }
        }
        raw.sortBy { it.first }
        // Number speakers in the order they first speak.
        val renumber = HashMap<Int, Int>()
        for (t in raw) renumber.getOrPut(t.third) { renumber.size }
        return raw.filter { it.second > it.first }
            .map { SpeakerTurn((it.first * 1000).toLong(), (it.second * 1000).toLong(), renumber[it.third]!!) }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }

    private fun normalize(v: FloatArray): FloatArray {
        var s = 0.0
        for (x in v) s += x * x
        val n = sqrt(s).toFloat()
        if (n > 0) for (i in v.indices) v[i] /= n
        return v
    }
}

/** Agglomerative clustering of unit vectors on cosine distance, with average linkage. */
object Clustering {
    /** Two groups (by an item in each) joined at a distance. */
    data class Merge(val a: Int, val b: Int, val distance: Float)

    /**
     * All the merges, closest first, with the nearest-neighbour chain algorithm (O(n²) time and
     * memory). Average linkage never merges closer after further, so cutting the list at a
     * distance gives the same groups as stopping there.
     */
    fun dendrogram(v: List<FloatArray>): List<Merge> {
        val n = v.size
        if (n < 2) return emptyList()
        val d = FloatArray(n * n)
        for (i in 0 until n) for (j in i + 1 until n) {
            var s = 0f; val a = v[i]; val b = v[j]
            for (k in a.indices) s += a[k] * b[k]
            d[i * n + j] = 1 - s; d[j * n + i] = 1 - s
        }
        val size = IntArray(n) { 1 }
        val active = BooleanArray(n) { true }
        val merges = ArrayList<Merge>(n - 1)
        val chain = IntArray(n); var top = 0
        var remaining = n
        while (remaining > 1) {
            if (top == 0) chain[top++] = (0 until n).first { active[it] }
            while (true) {
                val a = chain[top - 1]
                val prev = if (top >= 2) chain[top - 2] else -1
                var best = -1; var bd = Float.MAX_VALUE
                for (j in 0 until n) if (j != a && active[j]) {
                    val x = d[a * n + j]
                    if (x < bd || (x == bd && j == prev)) { bd = x; best = j }
                }
                if (best == prev) {
                    top -= 2
                    // Merge a into prev (Lance–Williams update for average linkage).
                    merges += Merge(prev, a, bd)
                    for (k in 0 until n) if (active[k] && k != a && k != prev) {
                        val nd = (d[prev * n + k] * size[prev] + d[a * n + k] * size[a]) / (size[prev] + size[a])
                        d[prev * n + k] = nd; d[k * n + prev] = nd
                    }
                    size[prev] += size[a]; active[a] = false; remaining--
                    break
                }
                chain[top++] = best
            }
        }
        return merges.sortedBy { it.distance }
    }

    /** A group per item: merges are applied until [clusters] groups are left, or up to [threshold]. */
    fun cut(merges: List<Merge>, n: Int, clusters: Int?, threshold: Double): IntArray {
        val parent = IntArray(n) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; var y = x; while (parent[y] != r) { val nx = parent[y]; parent[y] = r; y = nx }; return r }
        var groups = n
        for (m in merges) {
            if (clusters != null) { if (groups <= clusters) break } else if (m.distance > threshold) break
            val ra = find(m.a); val rb = find(m.b)
            if (ra != rb) { parent[rb] = ra; groups-- }
        }
        val label = HashMap<Int, Int>()
        return IntArray(n) { label.getOrPut(find(it)) { label.size } }
    }

    fun averageLinkage(v: List<FloatArray>, clusters: Int?, threshold: Double): IntArray = cut(dendrogram(v), v.size, clusters, threshold)

    /**
     * The groups found up to [threshold], as (unit centroid, total weight), leaving out groups
     * lighter than [minWeight] (noise such as coughs and crosstalk) unless all are that light.
     */
    fun groups(merges: List<Merge>, v: List<FloatArray>, w: DoubleArray, threshold: Double, minWeight: Double): List<Pair<FloatArray, Double>> {
        if (v.isEmpty()) return emptyList()
        val labels = cut(merges, v.size, null, threshold)
        val n = labels.max() + 1
        val dim = v[0].size
        val sums = Array(n) { FloatArray(dim) }
        val weight = DoubleArray(n)
        for (i in v.indices) {
            val g = labels[i]
            for (d in 0 until dim) sums[g][d] += (v[i][d] * w[i]).toFloat()
            weight[g] += w[i]
        }
        val all = (0 until n).map { unit(sums[it]) to weight[it] }
        return all.filter { it.second >= minWeight }.ifEmpty { all }.sortedByDescending { it.second }
    }

    /** Joins the most alike groups until there are at most [k]. */
    fun mergeTo(groups: List<Pair<FloatArray, Double>>, k: Int): List<Pair<FloatArray, Double>> {
        val g = groups.toMutableList()
        while (g.size > k.coerceAtLeast(1)) {
            var bi = 0; var bj = 1; var best = Float.NEGATIVE_INFINITY
            for (i in g.indices) for (j in i + 1 until g.size) {
                var s = 0f; for (d in g[i].first.indices) s += g[i].first[d] * g[j].first[d]
                if (s > best) { best = s; bi = i; bj = j }
            }
            val (a, wa) = g[bi]; val (b, wb) = g[bj]
            val joined = unit(FloatArray(a.size) { (a[it] * wa + b[it] * wb).toFloat() }) to (wa + wb)
            g.removeAt(bj); g[bi] = joined
        }
        return g
    }

    private fun unit(v: FloatArray): FloatArray {
        var s = 0.0
        for (x in v) s += x * x
        val n = sqrt(s).toFloat()
        return if (n > 0) FloatArray(v.size) { v[it] / n } else v
    }
}
