package app.kova.core.photo

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class Bytes(size: Int = 1 shl 16) {
    var data = ByteArray(size); private set
    var size = 0; private set
    fun put(v: Int) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v.toByte() }
    fun put16(v: Int) { put(v shr 8); put(v) }
    fun put32(v: Long) { put16((v shr 16).toInt()); put16(v.toInt()) }
    fun put(b: ByteArray, from: Int = 0, to: Int = b.size) {
        if (size + to - from > data.size) data = data.copyOf(max(data.size * 2, size + to - from))
        b.copyInto(data, size, from, to); size += to - from
    }
    fun text(s: String) = put(s.encodeToByteArray())
    fun done() = data.copyOf(size)
}

/** How strongly to round. Higher [quality] keeps more, on the 1 to 100 scale that JPEG programs share. */
class Strength(quality: Double, private val thrift: Double = 0.11, private val fine: Boolean = false) {
    private val scale = if (quality < 50) 5000 / max(1.0, quality) else 200 - 2 * min(100.0, quality)
    /** Never finer than the source was: that would only store its rounding errors more exactly. */
    fun steps(color: Boolean, source: IntArray?) = IntArray(64) { i ->
        max(((if (fine) FINE[ZIGZAG[i]] * (if (color) FINE_COLOR else 1.0) else BASE[ZIGZAG[i]] * (if (color) COLOR else 1.0)) * scale / 100).roundToInt().coerceIn(1, 255), min(source?.get(i) ?: 1, 255))
    }
    /** What a bit is worth in rounding error. */
    val price get() = thrift

    companion object {
        /** Steps by Nicolas Robidoux, which follow what the eye notices more closely than the tables in the JPEG standard. */
        private val BASE = intArrayOf(
            16, 16, 16, 18, 25, 37, 56, 85, 16, 17, 20, 27, 34, 40, 53, 75, 16, 20, 24, 31, 43, 62, 91, 135, 18, 27, 31, 40, 53, 74, 106, 156,
            25, 34, 43, 53, 69, 94, 131, 189, 37, 40, 62, 74, 94, 124, 169, 238, 56, 53, 91, 106, 131, 169, 226, 311, 85, 75, 135, 156, 189, 238, 311, 418)
        /**
         * For results that have to look the same as the original. Compared with the steps above, brightness and colour
         * move closer together and the finest detail gives a bit more. That took 17% off the size at the same likeness.
         */
        private val FINE = DoubleArray(64) { 16 * (BASE[it] / 16.0).pow(1.15) }
        private const val FINE_COLOR = 0.7
        /** Changes nothing but the way the file is packed. */
        val EXACT = Strength(100.0, 0.0)
        fun fine(quality: Double) = Strength(quality, 0.06, true)
        /** Eyes see brightness more sharply than colour. */
        private const val COLOR = 1.3
        val ZIGZAG = intArrayOf(
            0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63)
    }
}

/**
 * Kova's photo method. Every block is rounded so that the bits it costs and the error it leaves are balanced,
 * with prices learned from the photo itself. Then the file is written in steps from coarse to fine with codes
 * made for this photo. The result is an ordinary progressive JPEG.
 *
 * Feed it with [row], in the order [JpegReader.read] uses, then call [write].
 */
class JpegWriter(private val width: Int, private val height: Int, private val components: List<Component>, private val steps: List<IntArray>, private val price: Double) {
    /**
     * Rounded values of one component: a DC list, and per block a count followed by pairs of position (6 bits) and
     * value (10 bits). Rare large values take two bytes more. Compact, because huge photos must fit in a phone's memory.
     */
    private class Plane(blocks: Int) { val dc = ShortArray(blocks); val ac = Bytes(blocks * 6 + 64); val starts = IntArray(blocks + 1); var n = 0 }

    private val planes = components.map { Plane(it.across * it.down) }
    private val inverse = steps.map { t -> FloatArray(64) { 1f / t[it] } }
    /** Bits per run and size, learned as the photo goes by. One set for brightness, one for colour. */
    private val seen = Array(2) { IntArray(256) }
    private val cost = Array(2) { typicalCosts() }
    private var sinceUpdate = 0
    /** Rough size of the picture data so far, for the progress display. */
    var bitsSoFar = 0L; private set

    private val v = FloatArray(64); private val best = FloatArray(64); private val from = IntArray(64); private val pick = IntArray(64); private val skipped = FloatArray(65); private val order = IntArray(64)

    /** @param values true frequencies, not yet divided by any step */
    fun row(values: Array<FloatArray>) {
        for (i in components.indices) {
            val c = components[i]; val src = values[i]
            for (b in 0 until c.across * c.v) block(planes[i], src, 64 * b, inverse[i], min(i, 1))
        }
        if (++sinceUpdate >= 8) { learn(); sinceUpdate = 0 }
    }

    private fun block(p: Plane, src: FloatArray, at: Int, inv: FloatArray, kind: Int) {
        val n = p.n++
        p.dc[n] = (src[at] * inv[0]).roundToInt().toShort()
        p.starts[n] = p.ac.size
        val rate = cost[kind]; val lambda = price.toFloat()
        // Shortest path through the block: which values to keep, and whether to round them down once more.
        var kept = 0
        skipped[1] = 0f
        for (k in 1..63) { val a = abs(src[at + k]) * inv[k]; v[k] = a; skipped[k + 1] = skipped[k] + a * a }
        val total = skipped[64]
        var bestEnd = total + lambda * rate[0]; var last = 0
        for (k in 1..63) {
            val a = v[k]
            val top = (a + 0.5f).toInt()
            if (top == 0) continue
            var mine = Float.MAX_VALUE; var prev = 0; var value = 0
            for (q in top downTo max(1, top - 1)) {
                val size = sizeOf(q); val err = (a - q) * (a - q)
                for (j in kept downTo 0) {
                    val at0 = if (j == 0) 0 else order[j - 1]
                    var run = k - at0 - 1; var bits = size.toFloat()
                    while (run > 15) { bits += rate[0xF0]; run -= 16 }
                    val c = (if (j == 0) 0f else best[at0]) + skipped[k] - skipped[at0 + 1] + err + lambda * (bits + rate[run shl 4 or size])
                    if (c < mine) { mine = c; prev = at0; value = q }
                }
            }
            best[k] = mine; from[k] = prev; pick[k] = value; order[kept++] = k
            val c = mine + total - skipped[k + 1] + if (k < 63) lambda * rate[0] else 0f
            if (c < bestEnd) { bestEnd = c; last = k }
        }
        // Walk back, then store in reading order.
        var m = 0; var k = last
        while (k > 0) { order[m++] = k; k = from[k] }
        p.ac.put(m)
        val hist = seen[kind]; var before = 0; var spent = 0f
        for (i in m - 1 downTo 0) {
            val z = order[i]; val q = pick[z]; val s = if (src[at + z] < 0) -q else q
            if (s in -511..511) p.ac.put16(z shl 10 or (s and 1023)) else { p.ac.put16(z shl 10 or 512); p.ac.put16(s) }
            var run = z - before - 1; while (run > 15) { hist[0xF0]++; run -= 16 }
            val rs = run shl 4 or sizeOf(q); hist[rs]++; spent += rate[rs] + sizeOf(q); before = z
        }
        if (before < 63) hist[0]++
        bitsSoFar += spent.toLong() + 3
        p.starts[n + 1] = p.ac.size
    }

    private fun learn() {
        for (kind in 0..1) {
            val total = seen[kind].sum(); if (total < 2000) continue
            for (i in 0..255) cost[kind][i] = min(16f, (kotlin.math.ln((total + 64.0) / (seen[kind][i] + 0.25)) / LN2).toFloat())
            // Ends of neighbouring blocks share one code, so an end is cheaper than it looks.
            cost[kind][0] *= 0.7f
        }
    }

    private fun typicalCosts() = FloatArray(256) { rs ->
        val run = rs shr 4; val size = rs and 15
        when { rs == 0 -> 2.5f; rs == 0xF0 -> 10f; else -> min(16f, 1.2f + 1.1f * run + 1.5f * size) }
    }

    /** @param headers written after the start marker as they are, for example what the camera noted down */
    fun write(headers: List<Pair<Int, ByteArray>>, onProgress: (Double, Int) -> Unit = { _, _ -> }): ByteArray {
        val out = Bytes(1 shl 18)
        out.put16(0xFFD8)
        for ((m, d) in headers) { out.put16(0xFF00 or m); out.put16(d.size + 2); out.put(d) }
        val unique = steps.distinctBy { it.toList() }
        unique.forEachIndexed { i, t -> out.put16(0xFFDB); out.put16(67); out.put(i); t.forEach { out.put(it) } }
        out.put16(0xFFC2); out.put16(8 + 3 * components.size); out.put(8); out.put16(height); out.put16(width); out.put(components.size)
        components.forEachIndexed { i, c -> out.put(c.id); out.put(c.h shl 4 or c.v); out.put(unique.indexOfFirst { it.contentEquals(steps[i]) }) }

        dcScan(out)
        val jobs = components.indices.map { i -> splits(i) }
        // The coarse part of the brightness first, so a half loaded photo already looks like one.
        val list = jobs.flatMapIndexed { i, s -> s.mapIndexed { n, r -> Triple(i, n, r) } }.sortedWith(compareBy({ it.second }, { it.first }))
        list.forEachIndexed { n, (i, _, r) -> acScan(out, i, r); onProgress((n + 1.0) / list.size, out.size) }
        out.put16(0xFFD9)
        return out.done()
    }

    // --- writing ----------------------------------------------------------------

    private class BitSink(val out: Bytes) {
        private var acc = 0L; private var n = 0
        fun put(v: Int, bits: Int) {
            if (bits == 0) return
            acc = acc shl bits or (v.toLong() and ((1L shl bits) - 1)); n += bits
            while (n >= 8) { n -= 8; val b = (acc shr n).toInt() and 255; out.put(b); if (b == 255) out.put(0) }
            acc = acc and ((1L shl n) - 1)
        }
        fun flush() { if (n > 0) put((1 shl (8 - n)) - 1, 8 - n) }
    }

    private fun extra(v: Int) = if (v < 0) v - 1 else v

    private fun dcScan(out: Bytes) {
        val n = components.size
        val hist = Array(2) { IntArray(257) }
        fun each(use: (Int, Int, Int) -> Unit) {
            val last = IntArray(n)
            fun one(i: Int, b: Int) { val d = planes[i].dc[b] - last[i]; last[i] = planes[i].dc[b].toInt(); use(min(i, 1), sizeOf(abs(d)), d) }
            if (n == 1) { val c = components[0]; for (y in 0 until c.realDown) for (x in 0 until c.realAcross) one(0, y * c.across + x); return }
            val rows = components[0].down / components[0].v; val columns = components[0].across / components[0].h
            for (y in 0 until rows) for (x in 0 until columns) for (i in 0 until n) { val c = components[i]; for (v in 0 until c.v) for (h in 0 until c.h) one(i, (y * c.v + v) * c.across + x * c.h + h) }
        }
        each { t, s, _ -> hist[t][s]++ }
        val codes = Array(min(n, 2)) { Huffman(hist[it]) }
        codes.forEachIndexed { t, c -> c.define(out, t) }
        out.put16(0xFFDA); out.put16(6 + 2 * n); out.put(n)
        components.forEachIndexed { i, c -> out.put(c.id); out.put(min(i, 1) shl 4) }
        out.put(0); out.put(0); out.put(0)
        val sink = BitSink(out)
        each { t, s, d -> codes[t].put(sink, s); sink.put(extra(d), s) }
        sink.flush()
    }

    /** Runs through one band of one component the way a scan stores it. */
    private inline fun band(i: Int, range: IntRange, code: (Int, Int, Int) -> Unit) {
        val c = components[i]; val p = planes[i]; val d = p.ac.data
        var ends = 0
        for (y in 0 until c.realDown) for (x in 0 until c.realAcross) {
            var at = p.starts[y * c.across + x]; var m = d[at++].toInt()
            var next = range.first
            while (m-- > 0) {
                val pair = (d[at].toInt() and 255 shl 8) or (d[at + 1].toInt() and 255); at += 2
                val z = pair shr 10; var value = pair shl 22 shr 22
                if (value == -512) { value = (d[at].toInt() shl 8) or (d[at + 1].toInt() and 255); at += 2 }
                if (z < range.first) continue
                if (z > range.last) break
                if (ends > 0) { val s = sizeOf(ends) - 1; code(s shl 4, ends - (1 shl s), s); ends = 0 }
                var run = z - next
                while (run > 15) { code(0xF0, 0, 0); run -= 16 }
                val s = sizeOf(abs(value)); code(run shl 4 or s, extra(value), s); next = z + 1
            }
            if (next <= range.last && ++ends == 0x7FFF) { code(0xE0, ends - 0x4000, 14); ends = 0 }
        }
        if (ends > 0) { val s = sizeOf(ends) - 1; code(s shl 4, ends - (1 shl s), s) }
    }

    private fun size(i: Int, r: IntRange): Long {
        val h = IntArray(257); var bits = 0L
        band(i, r) { rs, _, n -> h[rs]++; bits += n }
        val c = Huffman(h)
        for (s in 0..255) bits += h[s].toLong() * c.length[s]
        return bits + 8 * (30 + c.symbols.size)
    }

    /** Where to cut the frequencies into scans. Tries a few places and keeps what is smallest for this photo. */
    private fun splits(i: Int): List<IntRange> {
        val whole = listOf(1..63)
        val tries = (if (i == 0) listOf(2, 5, 8, 14) else listOf(2, 5)).map { listOf(1..it, it + 1..63) } + listOf(whole)
        return tries.minBy { t -> t.sumOf { size(i, it) } }
    }

    private fun acScan(out: Bytes, i: Int, r: IntRange) {
        val h = IntArray(257)
        band(i, r) { rs, _, _ -> h[rs]++ }
        val codes = Huffman(h); val t = min(i, 1)
        codes.define(out, 0x10 or t)
        out.put16(0xFFDA); out.put16(8); out.put(1); out.put(components[i].id); out.put(t); out.put(r.first); out.put(r.last); out.put(0)
        val sink = BitSink(out)
        band(i, r) { rs, v, n -> codes.put(sink, rs); sink.put(v, n) }
        sink.flush()
    }

    /** The shortest codes for these counts that JPEG allows. */
    private class Huffman(counts: IntArray) {
        val length = IntArray(257); private val code = IntArray(257)
        val symbols: List<Int>
        private val perLength = IntArray(33)

        init {
            val freq = LongArray(257) { counts[it].toLong() }; freq[256] = 1 // keeps the code of all ones free
            val others = IntArray(257) { -1 }; val size = IntArray(257)
            while (true) {
                var a = -1; var b = -1
                for (i in 0..256) if (freq[i] > 0 && (a < 0 || freq[i] <= freq[a])) a = i
                for (i in 0..256) if (freq[i] > 0 && i != a && (b < 0 || freq[i] <= freq[b])) b = i
                if (b < 0) break
                freq[a] += freq[b]; freq[b] = 0
                var x = a; size[x]++; while (others[x] >= 0) { x = others[x]; size[x]++ }
                others[x] = b; x = b; size[x]++; while (others[x] >= 0) { x = others[x]; size[x]++ }
            }
            for (i in 0..256) if (size[i] > 0) perLength[min(size[i], 32)]++
            for (i in 32 downTo 17) while (perLength[i] > 0) {
                var j = i - 2; while (perLength[j] == 0) j--
                perLength[i] -= 2; perLength[i - 1]++; perLength[j + 1] += 2; perLength[j]--
            }
            var top = 16; while (top > 0 && perLength[top] == 0) top--
            if (top > 0) perLength[top]--
            symbols = (0..255).filter { size[it] > 0 }.sortedBy { size[it] }
            var c = 0; var k = 0
            for (l in 1..16) { repeat(perLength[l]) { length[symbols[k]] = l; code[symbols[k++]] = c++ }; c = c shl 1 }
        }

        fun define(out: Bytes, id: Int) {
            out.put16(0xFFC4); out.put16(19 + symbols.size); out.put(id)
            for (l in 1..16) out.put(perLength[l])
            symbols.forEach { out.put(it) }
        }

        fun put(sink: BitSink, s: Int) = sink.put(code[s], length[s])
    }

    companion object {
        private const val LN2 = 0.6931471805599453
        fun sizeOf(v: Int) = 32 - v.countLeadingZeroBits()
    }
}
