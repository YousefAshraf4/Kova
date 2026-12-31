package app.kova.core.photo

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Tells how different two pictures look, with the published SSIMULACRA 2 method by Cloudinary (BSD licence,
 * see README). It compares detail, new edges and lost edges at six sizes, in colours arranged the way the eye sees.
 *
 * 100 is identical. Its authors tuned it on thousands of people's judgements: at 90 an average person can't tell
 * the two apart even when they flicker back and forth at full size, at 85 when they are shown in the same place.
 *
 * Holds one piece of the original, so that several results can be compared with it.
 */
class Look(rgb: ByteArray, at: Int, stride: Int, private val width: Int, private val height: Int) {
    private class Size(val w: Int, val h: Int, val planes: Array<FloatArray>, val mean: Array<FloatArray>, val power: Array<FloatArray>)

    private val sizes = ArrayList<Size>()
    private val spare = FloatArray(width * height); private val product = FloatArray(width * height)

    init {
        each(rgb, at, stride) { w, h, p -> sizes += Size(w, h, p, Array(3) { blur(p[it], w, h) }, Array(3) { i -> blur(times(p[i], p[i], w * h), w, h) }) }
    }

    private fun times(a: FloatArray, b: FloatArray, n: Int): FloatArray { val o = product; for (i in 0 until n) o[i] = a[i] * b[i]; return o }

    /** Compares the piece at the same place of another picture. */
    fun score(rgb: ByteArray, at: Int, stride: Int): Double {
        val sums = DoubleArray(18 * SIZES); var n = 0
        each(rgb, at, stride) { w, h, p ->
            val s = sizes[n]
            for (c in 0..2) {
                val m2 = blur(p[c], w, h); val s22 = blur(times(p[c], p[c], w * h), w, h); val s12 = blur(times(s.planes[c], p[c], w * h), w, h)
                val a = s.planes[c]; val b = p[c]; val m1 = s.mean[c]; val s11 = s.power[c]
                var d1 = 0.0; var d4 = 0.0; var r1 = 0.0; var r4 = 0.0; var l1 = 0.0; var l4 = 0.0
                for (i in 0 until w * h) {
                    val u = m1[i]; val v = m2[i]; val gap = u - v
                    val d = 1f - (1f - gap * gap) * (2 * (s12[i] - u * v) + C2) / (s11[i] - u * u + (s22[i] - v * v) + C2)
                    if (d > 0) { d1 += d; val q = (d * d).toDouble(); d4 += q * q }
                    val e = (1f + abs(b[i] - v)) / (1f + abs(a[i] - u)) - 1f; val q = (e * e).toDouble()
                    if (e > 0) { r1 += e; r4 += q * q } else { l1 -= e; l4 += q * q }
                }
                val one = 1.0 / (w * h); val o = 6 * (c * sizes.size + n)
                sums[o] = d1 * one; sums[o + 1] = r1 * one; sums[o + 2] = l1 * one
                sums[o + 3] = sqrt(sqrt(d4 * one)); sums[o + 4] = sqrt(sqrt(r4 * one)); sums[o + 5] = sqrt(sqrt(l4 * one))
            }
            n++
        }
        var x = 0.0
        for (i in sums.indices) x += WEIGHTS[i] * sums[i]
        x *= 0.9562382616834844
        x = 2.326765642916932 * x - 0.020884521182843837 * x * x + 6.248496625763138e-05 * x * x * x
        return if (x > 0) 100.0 - 10.0 * x.pow(0.6276336467831387) else 100.0
    }

    /** Walks through the piece at full size, half size and so on. */
    private inline fun each(rgb: ByteArray, at: Int, stride: Int, use: (Int, Int, Array<FloatArray>) -> Unit) {
        var w = width; var h = height
        var light = Array(3) { c -> FloatArray(w * h).also { o -> for (y in 0 until h) for (x in 0 until w) o[y * w + x] = LINEAR[rgb[at + y * stride + 3 * x + c].toInt() and 255] } }
        for (step in 0 until SIZES) {
            if (w < 8 || h < 8) break
            if (step > 0) { val a = w; val b = h; light = Array(3) { half(light[it], a, b) }; w = (w + 1) / 2; h = (h + 1) / 2 }
            use(w, h, eye(light, w * h))
        }
    }

    private fun half(p: FloatArray, w: Int, h: Int): FloatArray {
        val nw = (w + 1) / 2; val nh = (h + 1) / 2; val o = FloatArray(nw * nh)
        for (y in 0 until nh) for (x in 0 until nw) {
            val a = 2 * y * w; val b = min(2 * y + 1, h - 1) * w; val l = 2 * x; val r = min(2 * x + 1, w - 1)
            o[y * nw + x] = (p[a + l] + p[a + r] + p[b + l] + p[b + r]) * 0.25f
        }
        return o
    }

    /** The XYB colours of JPEG XL: how cones in the eye respond, split into brightness and two colour differences. */
    private fun eye(p: Array<FloatArray>, n: Int): Array<FloatArray> {
        val x = FloatArray(n); val y = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val r = p[0][i]; val g = p[1][i]; val u = p[2][i]
            val l = root(0.30f * r + 0.622f * g + 0.078f * u + BIAS); val m = root(0.23f * r + 0.692f * g + 0.078f * u + BIAS)
            val s = root(0.24342269f * r + 0.20476745f * g + 0.55180986f * u + BIAS) - ROOT
            val bright = 0.5f * (l + m) - ROOT
            x[i] = 7f * (l - m) + 0.42f; y[i] = bright + 0.01f; b[i] = s - bright + 0.55f
        }
        return arrayOf(x, y, b)
    }

    private fun blur(p: FloatArray, w: Int, h: Int): FloatArray {
        val t = spare; val o = FloatArray(w * h)
        val k0 = KERNEL[0]; val k1 = KERNEL[1]; val k2 = KERNEL[2]; val k3 = KERNEL[3]; val k4 = KERNEL[4]
        for (y in 0 until h) {
            val s = y * w
            for (x in 0 until w) {
                val i = s + x
                t[i] = if (x in 4 until w - 4) k0 * p[i] + k1 * (p[i - 1] + p[i + 1]) + k2 * (p[i - 2] + p[i + 2]) + k3 * (p[i - 3] + p[i + 3]) + k4 * (p[i - 4] + p[i + 4])
                else { var v = 0f; for (d in -4..4) if (x + d in 0 until w) v += KERNEL[abs(d)] * p[i + d]; v }
            }
        }
        for (y in 0 until h) {
            val s = y * w
            if (y in 4 until h - 4) for (i in s until s + w)
                o[i] = k0 * t[i] + k1 * (t[i - w] + t[i + w]) + k2 * (t[i - 2 * w] + t[i + 2 * w]) + k3 * (t[i - 3 * w] + t[i + 3 * w]) + k4 * (t[i - 4 * w] + t[i + 4 * w])
            else for (i in s until s + w) { var v = 0f; for (d in -4..4) if (y + d in 0 until h) v += KERNEL[abs(d)] * t[i + d * w]; o[i] = v }
        }
        return o
    }

    companion object {
        private const val SIZES = 6
        private const val C2 = 0.0009f
        private const val BIAS = 0.0037930734f
        private val ROOT = root(BIAS)
        private val LINEAR = FloatArray(256) { val v = it / 255.0; (if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)).toFloat() }

        /** Cube root of a small positive number: a guess from the exponent, then two rounds of Newton's method. */
        private fun root(v: Float): Float {
            var t = Float.fromBits(v.toRawBits() / 3 + 709921077)
            t = (2f * t + v / (t * t)) * 0.33333334f
            t = (2f * t + v / (t * t)) * 0.33333334f
            return t
        }

        /** Charalampidis' sum of cosines for a Gaussian of 1.5 pixels, written out as nine plain factors. */
        private val KERNEL = run {
            val radius = 5.0; val sigma = 1.5
            val w = doubleArrayOf(PI / (2 * radius), 3 * PI / (2 * radius), 5 * PI / (2 * radius))
            val p = doubleArrayOf(1 / tan(0.5 * w[0]), -1 / tan(0.5 * w[1]), 1 / tan(0.5 * w[2]))
            val r = doubleArrayOf(p[0] * p[0] / sin(w[0]), -p[1] * p[1] / sin(w[1]), p[2] * p[2] / sin(w[2]))
            val rho = DoubleArray(3) { exp(-0.5 * sigma * sigma * w[it] * w[it]) / radius }
            val d13 = p[0] * r[1] - r[0] * p[1]; val z1 = (p[1] * r[2] - r[1] * p[2]) / d13; val z3 = (p[2] * r[0] - r[2] * p[0]) / d13
            // Solve [p; r; (z1, z3, 1)] * beta = (1, radius² - sigma², z1 rho1 + z3 rho3 + rho5) by Cramer's rule.
            val m = arrayOf(p, r, doubleArrayOf(z1, z3, 1.0)); val g = doubleArrayOf(1.0, radius * radius - sigma * sigma, z1 * rho[0] + z3 * rho[1] + rho[2])
            fun det(a: Array<DoubleArray>) = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) - a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])
            val beta = DoubleArray(3) { c -> det(Array(3) { i -> DoubleArray(3) { j -> if (j == c) g[i] else m[i][j] } }) / det(m) }
            FloatArray(5) { d -> (0..2).sumOf { beta[it] * cos(w[it] * d) }.toFloat() }
        }

        private val WEIGHTS = doubleArrayOf(
            0.0, 0.0007376606707406586, 0.0, 0.0, 0.0007793481682867309, 0.0,
            0.0, 0.0004371155730107379, 0.0, 1.1041726426657346, 0.00066284834129271, 0.00015231632783718752,
            0.0, 0.0016406437456599754, 0.0, 1.8422455520539298, 11.441172603757666, 0.0,
            0.0007989109436015163, 0.000176816438078653, 0.0, 1.8787594979546387, 10.94906990605142, 0.0,
            0.0007289346991508072, 0.9677937080626833, 0.0, 0.00014003424285435884, 0.9981766977854967, 0.00031949755934435053,
            0.0004550992113792063, 0.0, 0.0, 0.0013648766163243398, 0.0, 0.0,
            0.0, 0.0, 0.0, 7.466890328078848, 0.0, 17.445833984131262,
            0.0006235601634041466, 0.0, 0.0, 6.683678146179332, 0.00037724407979611296, 1.027889937768264,
            225.20515300849274, 0.0, 0.0, 19.213238186143016, 0.0011401524586618361, 0.001237755635509985,
            176.39317598450694, 0.0, 0.0, 24.43300999870476, 0.28520802612117757, 0.0004485436923833408,
            0.0, 0.0, 0.0, 34.77906344483772, 44.835625328877896, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0008680556573291698, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0005313191874358747, 0.0, 0.00016533814161379112, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0004179171803251336, 0.0017290828234722833, 0.0,
            0.0020827005846636437, 0.0, 0.0, 8.826982764996862, 23.19243343998926, 0.0,
            95.1080498811086, 0.9863978034400682, 0.9834382792465353, 0.0012286405048278493, 171.2667255897307, 0.9807858872435379,
            0.0, 0.0, 0.0, 0.0005130064588990679, 0.0, 0.00010854057858411537,
        )
    }
}
