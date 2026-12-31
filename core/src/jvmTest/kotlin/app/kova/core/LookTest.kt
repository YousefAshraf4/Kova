package app.kova.core

import app.kova.core.photo.*
import kotlin.random.Random
import kotlin.test.*

class LookTest {
    private val side = 256
    /** A soft pattern with some noise, as a photo has. */
    private fun picture() = Random(5).let { r -> ByteArray(3 * side * side) { i -> val x = i / 3 % side; val y = i / 3 / side; (128 + 60 * kotlin.math.sin(x / 9.0 + i % 3) * kotlin.math.cos(y / 14.0) + r.nextInt(-9, 10)).toInt().toByte() } }

    @Test fun moreDamageScoresLower() {
        val a = picture(); val look = Look(a, 0, 3 * side, side, side)
        fun spoiled(by: Int) = Random(7).let { r -> ByteArray(a.size) { ((a[it].toInt() and 255) + r.nextInt(-by, by + 1)).coerceIn(0, 255).toByte() } }
        assertEquals(100.0, look.score(a, 0, 3 * side))
        val scores = listOf(1, 3, 8, 20).map { look.score(spoiled(it), 0, 3 * side) }
        assertEquals(scores.sortedDescending(), scores); assertTrue(scores[0] > 88, "$scores"); assertTrue(scores[3] < 60, "$scores")
    }

    @Test fun piecesAreCutFromTheRightPlaces() {
        // The first value of each block says where it came from.
        val c = JpegPhoto.layout(listOf(Component(1, 2, 2, 0), Component(2, 1, 1, 1), Component(3, 1, 1, 1)), 4000, 3000)
        val m = Mosaic.of(4000, 3000, c, c.map { null }) { use ->
            for (y in 0 until c[0].down / 2) use(y, Array(3) { i -> FloatArray(64 * c[i].across * c[i].v).also { o -> for (b in 0 until o.size / 64) o[64 * b] = ((y * c[i].v + b / c[i].across) * 3 + b % c[i].across % 100).toFloat() } })
        }!!
        assertEquals(4 * Mosaic.SIDE, m.width); assertEquals(3 * Mosaic.SIDE, m.height)
        val all = mutableListOf<Short>()
        JpegReader(m.original()).read { _, v -> for (b in 0 until v[0].size / 64) all += v[0][64 * b] }
        val row = 4 * 48; val groups = 3000 / 16
        for (t in 0..2) for (n in 0..3) {
            val y = ((groups - 24) * (t + 0.5) / 3).toInt() * 2; val x = ((4000 / 16 - 24) * (n + 0.5) / 4).toInt() * 2
            assertEquals(y * 3 + x % 100, all[t * 48 * row + n * 48].toInt(), "piece $n, $t")
        }
        assertNull(Mosaic.of(20, 20, c, c.map { null }) { })
    }
}
