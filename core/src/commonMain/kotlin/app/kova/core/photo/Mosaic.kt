package app.kova.core.photo

import kotlin.math.max
import kotlin.math.min

/**
 * Pieces from all over a photo, put together as one small picture. What rounding does to the whole photo can be
 * tried on this first, in a fraction of the time. [values] holds the true frequencies of every component.
 */
class Mosaic private constructor(private val across: Int, private val down: Int, private val components: List<Component>, private val source: List<IntArray?>, private val values: Array<FloatArray>) {
    val width get() = across * 8 * components.maxOf { it.h }
    val height get() = down * 8 * components.maxOf { it.v }

    fun encode(strength: Strength): ByteArray = write(components.indices.map { strength.steps(it > 0, source[it]) }, strength.price)
    /** As exact as JPEG gets. */
    fun original(): ByteArray = write(source.map { it ?: IntArray(64) { 1 } }, 0.0)

    private fun write(steps: List<IntArray>, price: Double): ByteArray {
        val writer = JpegWriter(width, height, components, steps, price)
        val size = components.map { 64 * it.across * it.v }
        val row = Array(size.size) { FloatArray(size[it]) }
        for (y in 0 until down) { for (i in row.indices) values[i].copyInto(row[i], 0, y * size[i], (y + 1) * size[i]); writer.row(row) }
        return writer.write(emptyList())
    }

    /** Which groups of blocks to take, along one side of the photo. */
    private class Places(whole: Int, tile: Int, most: Int) {
        val count = max(1, min(most, whole / tile))
        val each = min(tile, whole)
        val starts = IntArray(count) { if (whole < tile * most) it * each else ((whole - each) * (it + 0.5) / count).toInt() }
        val total get() = count * each
    }

    companion object {
        /** Side of one piece in pixels, for the comparison as well. */
        const val SIDE = 384
        private const val ACROSS = 4
        private const val DOWN = 3

        /** Cuts pieces out of a photo whose rows of blocks arrive one by one from [read], or null when it is tiny. */
        fun of(width: Int, height: Int, like: List<Component>, source: List<IntArray?>, read: ((Int, Array<FloatArray>) -> Unit) -> Unit): Mosaic? {
            val whole = JpegPhoto.layout(like, width, height)
            val h = like.maxOf { it.h }; val v = like.maxOf { it.v }
            // Only groups that are filled with picture.
            if (width / (8 * h) < 4 || height / (8 * v) < 4) return null
            val x = Places(width / (8 * h), SIDE / (8 * h), ACROSS); val y = Places(height / (8 * v), SIDE / (8 * v), DOWN)
            val c = JpegPhoto.layout(like, x.total * 8 * h, y.total * 8 * v)
            val values = Array(c.size) { FloatArray(64 * c[it].across * c[it].down) }
            read { row, data ->
                for (t in 0 until y.count) {
                    val r = row - y.starts[t]
                    if (r !in 0 until y.each) continue
                    val to = t * y.each + r
                    for (i in c.indices) for (line in 0 until c[i].v) for (n in 0 until x.count) {
                        val from = 64 * (line * whole[i].across + x.starts[n] * c[i].h)
                        data[i].copyInto(values[i], 64 * ((to * c[i].v + line) * c[i].across + n * x.each * c[i].h), from, from + 64 * x.each * c[i].h)
                    }
                }
            }
            return Mosaic(x.total, y.total, c, source, values)
        }
    }
}
