package app.kova.core.photo

/** Thrown when a file breaks the rules of its format, or uses a corner of it that Kova doesn't read. */
class PhotoFormatException(message: String) : Exception(message)

/** One header block of a JPEG, without the marker and the length. [at] is where its content starts in the file. */
class Segment(val marker: Int, val at: Int, val data: ByteArray)

class Component(val id: Int, val h: Int, val v: Int, val table: Int) {
    /** Blocks across and down, padded to whole groups the way an interleaved scan stores them. */
    var across = 0; var down = 0
    /** Blocks that really hold picture. A scan with a single component stores only these. */
    var realAcross = 0; var realDown = 0
}

/**
 * Reads the frequencies stored in a JPEG without turning them into pixels, so nothing is lost on the way.
 * Knows baseline, extended (8 bit) and progressive files with Huffman codes. Everything in zigzag order.
 */
class JpegReader(private val b: ByteArray) {
    val segments = mutableListOf<Segment>()
    var width = 0; private set
    var height = 0; private set
    var components = emptyList<Component>(); private set
    /** Steps the file was rounded to, per table number. */
    val steps = arrayOfNulls<IntArray>(4)
    var progressive = false; private set
    /** First byte after the main picture. Phones store videos, HDR layers and private data behind it. */
    var end = 0; private set

    private val dc = arrayOfNulls<Codes>(4)
    private val ac = arrayOfNulls<Codes>(4)
    private var restart = 0
    private var firstScan = 0
    private var maxH = 1; private var maxV = 1
    private var columns = 0; private var rows = 0

    init {
        if (b.size < 4 || u8(0) != 0xFF || u8(1) != 0xD8) throw PhotoFormatException("Not a JPEG")
        firstScan = readHeaders(2, keep = true)
        if (components.isEmpty()) throw PhotoFormatException("No picture inside")
    }

    private fun u8(i: Int) = b[i].toInt() and 0xFF
    private fun u16(i: Int) = u8(i) shl 8 or u8(i + 1)

    /** Reads header blocks from [from] up to the next scan and returns where that scan's header starts, or -1 at the end. */
    private fun readHeaders(from: Int, keep: Boolean): Int {
        var p = from
        while (true) {
            // Any amount of filler may stand before a marker.
            while (p < b.size && u8(p) != 0xFF) p++
            while (p < b.size && u8(p) == 0xFF) p++
            if (p >= b.size) { if (keep) throw PhotoFormatException("The file ends early"); end = b.size; return -1 }
            val m = u8(p++)
            if (m == 0xD9) { end = p; return -1 }
            if (m == 0 || m == 1 || m in 0xD0..0xD8) continue
            if (p + 2 > b.size) throw PhotoFormatException("The file ends early")
            val length = u16(p)
            if (length < 2 || p + length > b.size) throw PhotoFormatException("The file ends early")
            val s = p + 2; val e = p + length
            when (m) {
                0xDA -> return p
                0xDB -> tables(s, e)
                0xC4 -> codes(s, e)
                0xDD -> restart = u16(s)
                0xC0, 0xC1, 0xC2 -> frame(s, m == 0xC2)
                in 0xC3..0xCF -> throw PhotoFormatException("An unusual kind of JPEG")
                else -> if (keep) segments += Segment(m, s, b.copyOfRange(s, e))
            }
            p = e
        }
    }

    private fun tables(from: Int, to: Int) {
        var p = from
        while (p < to) {
            val head = u8(p++); val wide = head shr 4 != 0
            val t = IntArray(64) { i -> (if (wide) u16(p + 2 * i) else u8(p + i)).coerceAtLeast(1) }
            // A file may redefine a table between scans. Kova needs one value for the whole picture.
            val old = steps[head and 3]
            if (old != null && firstScan > 0 && !old.contentEquals(t)) throw PhotoFormatException("An unusual kind of JPEG")
            steps[head and 3] = t
            p += if (wide) 128 else 64
        }
    }

    private fun codes(from: Int, to: Int) {
        var p = from
        while (p + 17 <= to) {
            val head = u8(p++)
            val counts = IntArray(17); var n = 0
            for (i in 1..16) { counts[i] = u8(p++); n += counts[i] }
            if (n > 256 || p + n > to) throw PhotoFormatException("Damaged code table")
            val c = Codes(counts, IntArray(n) { u8(p + it) }); p += n
            if (head shr 4 == 0) dc[head and 3] = c else ac[head and 3] = c
        }
    }

    private fun frame(p: Int, prog: Boolean) {
        if (components.isNotEmpty()) throw PhotoFormatException("An unusual kind of JPEG")
        if (u8(p) != 8) throw PhotoFormatException("More than 8 bits per colour")
        progressive = prog
        height = u16(p + 1); width = u16(p + 3)
        if (width == 0 || height == 0) throw PhotoFormatException("No size given")
        val found = List(u8(p + 5)) { i -> val q = p + 6 + 3 * i; Component(u8(q), u8(q + 1) shr 4, u8(q + 1) and 15, u8(q + 2) and 3) }
        if (found.isEmpty() || found.size > 4 || found.any { it.h !in 1..4 || it.v !in 1..4 }) throw PhotoFormatException("Damaged header")
        // Sampling means nothing with a single component, whatever the file says.
        val list = if (found.size == 1) listOf(Component(found[0].id, 1, 1, found[0].table)) else found
        maxH = list.maxOf { it.h }; maxV = list.maxOf { it.v }
        columns = (width + 8 * maxH - 1) / (8 * maxH); rows = (height + 8 * maxV - 1) / (8 * maxV)
        for (c in list) {
            c.across = columns * c.h; c.down = rows * c.v
            c.realAcross = ((width * c.h + maxH - 1) / maxH + 7) / 8; c.realDown = ((height * c.v + maxV - 1) / maxV + 7) / 8
        }
        components = list
    }

    val groupRows get() = rows

    /**
     * Hands over the picture one row of groups at a time: per component, 64 values for every block of that row.
     * The arrays are reused for the next row.
     */
    fun read(onRow: (Int, Array<ShortArray>) -> Unit) {
        val whole = progressive || !holdsEverything(firstScan)
        val store = Array(components.size) { i -> val c = components[i]; ShortArray(64 * c.across * if (whole) c.down else c.v) }
        if (!whole) {
            val scan = Scan(firstScan)
            for (y in 0 until rows) {
                store.forEach { it.fill(0) }
                scan.interleavedRow(y, store, true)
                onRow(y, store)
            }
            readHeaders(scan.finish(), keep = false)
            return
        }
        var at = firstScan
        while (at >= 0) at = readHeaders(Scan(at).run { all(store); finish() }, keep = false)
        val part = Array(components.size) { i -> ShortArray(64 * components[i].across * components[i].v) }
        for (y in 0 until rows) {
            for (i in part.indices) store[i].copyInto(part[i], 0, y * part[i].size, (y + 1) * part[i].size)
            onRow(y, part)
        }
    }

    private fun holdsEverything(at: Int) = u8(at + 2) == components.size

    /** Fast lookup for short codes, step by step for long ones. */
    private class Codes(counts: IntArray, val symbols: IntArray) {
        val quick = IntArray(512) { -1 }
        val last = IntArray(18); val offset = IntArray(17)
        init {
            var code = 0; var k = 0
            for (len in 1..16) {
                offset[len] = k - code
                repeat(counts[len]) {
                    if (len <= 9) { val lo = code shl (9 - len); for (i in lo until minOf(512, lo + (1 shl (9 - len)))) quick[i] = len shl 8 or symbols[k] }
                    code++; k++
                }
                last[len] = if (counts[len] > 0) code - 1 else -1
                code = code shl 1
            }
            last[17] = Int.MAX_VALUE
        }
    }

    private inner class Scan(header: Int) {
        private val parts: List<Int>
        private val dcOf: IntArray; private val acOf: IntArray
        private val from: Int; private val to: Int; private val high: Int; private val low: Int
        private var p: Int
        private var bits = 0; private var count = 0
        private var hitMarker = false
        private var ends = 0
        private val before = IntArray(4)
        private var untilRestart = restart
        private var overrun = 0

        init {
            val n = u8(header + 2)
            parts = List(n) { i -> components.indexOfFirst { it.id == u8(header + 3 + 2 * i) }.also { if (it < 0) throw PhotoFormatException("Damaged scan") } }
            dcOf = IntArray(n) { u8(header + 4 + 2 * it) shr 4 and 3 }; acOf = IntArray(n) { u8(header + 4 + 2 * it) and 3 }
            val q = header + 3 + 2 * n
            from = if (progressive) u8(q) else 0; to = if (progressive) u8(q + 1).coerceAtMost(63) else 63
            high = if (progressive) u8(q + 2) shr 4 else 0; low = if (progressive) u8(q + 2) and 15 else 0
            if (n == 0 || from > to || from > 0 && n > 1) throw PhotoFormatException("Damaged scan")
            p = header + u16(header)
        }

        private fun fill() {
            while (count <= 24) {
                var v = 0
                if (!hitMarker) {
                    if (p >= b.size) hitMarker = true
                    else {
                        v = u8(p)
                        if (v == 0xFF) {
                            var q = p + 1
                            while (q < b.size && u8(q) == 0xFF) q++
                            if (q < b.size && u8(q) == 0) p = q + 1 else { hitMarker = true; v = 0 }
                        } else p++
                    }
                }
                // A little reading past the end is normal. Much of it means that data is missing.
                if (hitMarker && ++overrun > 64) throw PhotoFormatException("Part of the picture is missing")
                bits = bits or (v shl (24 - count)); count += 8
            }
        }

        private fun bit(): Int { if (count < 1) fill(); val r = bits ushr 31; bits = bits shl 1; count--; return r }
        private fun bits(n: Int): Int { if (n == 0) return 0; if (count < n) fill(); val r = bits ushr (32 - n); bits = bits shl n; count -= n; return r }
        private fun signed(n: Int): Int { val v = bits(n); return if (n > 0 && v < (1 shl (n - 1))) v - (1 shl n) + 1 else v }

        private fun symbol(c: Codes?): Int {
            if (c == null) throw PhotoFormatException("A code table is missing")
            if (count < 16) fill()
            val hit = c.quick[bits ushr 23]
            if (hit >= 0) { val len = hit shr 8; bits = bits shl len; count -= len; return hit and 255 }
            for (len in 10..16) {
                val code = bits ushr (32 - len)
                if (c.last[len] >= 0 && code <= c.last[len]) { bits = bits shl len; count -= len; return c.symbols.getOrElse(code + c.offset[len]) { throw PhotoFormatException("Damaged picture data") } }
            }
            throw PhotoFormatException("Damaged picture data")
        }

        private fun checkRestart() {
            if (restart == 0) return
            if (untilRestart == 0) {
                bits = 0; count = 0; hitMarker = false; overrun = 0; ends = 0; before.fill(0)
                while (p + 1 < b.size && !(u8(p) == 0xFF && u8(p + 1) in 0xD0..0xD7)) {
                    if (u8(p) == 0xFF && u8(p + 1) != 0 && u8(p + 1) != 0xFF) throw PhotoFormatException("Part of the picture is missing")
                    p++
                }
                p += 2; untilRestart = restart
            }
            untilRestart--
        }

        fun interleavedRow(y: Int, store: Array<ShortArray>, single: Boolean) {
            for (x in 0 until columns) {
                checkRestart()
                for (i in parts.indices) {
                    val c = components[parts[i]]
                    for (v in 0 until c.v) for (h in 0 until c.h) block(i, store[parts[i]], 64 * (((if (single) 0 else y * c.v) + v) * c.across + x * c.h + h))
                }
            }
        }

        fun all(store: Array<ShortArray>) {
            if (parts.size > 1) for (y in 0 until rows) interleavedRow(y, store, false)
            else { val c = components[parts[0]]; for (y in 0 until c.realDown) for (x in 0 until c.realAcross) { checkRestart(); block(0, store[parts[0]], 64 * (y * c.across + x)) } }
        }

        private fun block(i: Int, o: ShortArray, at: Int) {
            if (!progressive) {
                before[i] += signed(symbol(dc[dcOf[i]]).coerceAtMost(15)); o[at] = before[i].toShort()
                val t = ac[acOf[i]]; var k = 1
                while (k < 64) {
                    val rs = symbol(t); val s = rs and 15; val r = rs shr 4
                    if (s == 0) { if (r < 15) break; k += 16; continue }
                    k += r; if (k > 63) throw PhotoFormatException("Damaged picture data")
                    o[at + k++] = signed(s).toShort()
                }
            } else if (from == 0) {
                if (high == 0) { before[i] += signed(symbol(dc[dcOf[i]]).coerceAtMost(15)); o[at] = (before[i] shl low).toShort() }
                else if (bit() == 1) o[at] = (o[at].toInt() or (1 shl low)).toShort()
            } else if (high == 0) firstPass(o, at) else refine(o, at)
        }

        private fun firstPass(o: ShortArray, at: Int) {
            if (ends > 0) { ends--; return }
            val t = ac[acOf[0]]; var k = from
            while (k <= to) {
                val rs = symbol(t); val s = rs and 15; val r = rs shr 4
                if (s == 0) { if (r < 15) { ends = (1 shl r) - 1 + bits(r); return }; k += 16; continue }
                k += r; if (k > 63) throw PhotoFormatException("Damaged picture data")
                o[at + k++] = (signed(s) shl low).toShort()
            }
        }

        private fun refine(o: ShortArray, at: Int) {
            val up = 1 shl low; var k = from
            fun touch(j: Int) { val v = o[at + j].toInt(); if (bit() == 1 && (if (v < 0) -v else v) and up == 0) o[at + j] = (if (v > 0) v + up else v - up).toShort() }
            if (ends == 0) {
                val t = ac[acOf[0]]
                while (k <= to) {
                    val rs = symbol(t); var r = rs shr 4; var value = 0
                    if (rs and 15 != 0) value = if (bit() == 1) up else -up
                    else if (r < 15) { ends = (1 shl r) + bits(r); break }
                    while (k <= to) {
                        if (o[at + k].toInt() != 0) touch(k) else { if (r == 0) break; r-- }
                        k++
                    }
                    if (value != 0) { if (k > 63) throw PhotoFormatException("Damaged picture data"); o[at + k] = value.toShort() }
                    k++
                }
            }
            if (ends > 0) { while (k <= to) { if (o[at + k].toInt() != 0) touch(k); k++ }; ends-- }
        }

        /** Where the next marker may start. */
        fun finish(): Int {
            var q = p
            while (q + 1 < b.size && !(u8(q) == 0xFF && u8(q + 1) != 0 && u8(q + 1) !in 0xD0..0xD7 && u8(q + 1) != 0xFF)) q++
            return q
        }
    }
}
