package app.kova.core.photo

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt

/** One plane of 8 bit samples inside a larger array. */
class Plane8(val data: ByteArray, val at: Int, val width: Int, val height: Int)

/** Turns samples into the frequencies that JPEG stores. */
object Dct {
    private val table = FloatArray(64) { i -> val u = i / 8; val x = i % 8; ((if (u == 0) sqrt(0.125) else 0.5) * cos((2 * x + 1) * u * PI / 16)).toFloat() }
    private val place = IntArray(64).also { p -> Strength.ZIGZAG.forEachIndexed { i, z -> p[z] = i } }

    /** Fills [out] with the blocks of one row of groups. The edge is repeated where blocks reach past the picture. */
    fun row(p: Plane8, c: Component, y: Int, out: FloatArray) {
        val s = FloatArray(64); val t = FloatArray(64)
        for (v in 0 until c.v) for (bx in 0 until c.across) {
            val top = (y * c.v + v) * 8
            for (j in 0..7) { val line = p.at + min(top + j, p.height - 1) * p.width; for (i in 0..7) s[8 * j + i] = (p.data[line + min(8 * bx + i, p.width - 1)].toInt() and 255) - 128f }
            pass(s, t); pass(t, s)
            val at = 64 * (v * c.across + bx)
            for (i in 0..63) out[at + place[i]] = s[i]
        }
    }

    /** Transforms every line and turns the block on its side, so two passes do both directions. */
    private fun pass(a: FloatArray, o: FloatArray) {
        for (l in 0..7) {
            val b = 8 * l
            val s0 = a[b] + a[b + 7]; val s1 = a[b + 1] + a[b + 6]; val s2 = a[b + 2] + a[b + 5]; val s3 = a[b + 3] + a[b + 4]
            val d0 = a[b] - a[b + 7]; val d1 = a[b + 1] - a[b + 6]; val d2 = a[b + 2] - a[b + 5]; val d3 = a[b + 3] - a[b + 4]
            for (u in 0..7) {
                val k = 8 * u
                o[k + l] = if (u and 1 == 0) s0 * table[k] + s1 * table[k + 1] + s2 * table[k + 2] + s3 * table[k + 3]
                else d0 * table[k] + d1 * table[k + 1] + d2 * table[k + 2] + d3 * table[k + 3]
            }
        }
    }
}
