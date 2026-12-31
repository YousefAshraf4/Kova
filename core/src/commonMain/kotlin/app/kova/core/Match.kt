package app.kova.core

/** Finds the moment in the original that a moment in the result came from, across trims and speed changes. */
data class Match(val pieces: List<ClosedFloatingPointRange<Double>>, val speed: Double) {
    fun sourceAt(resultSeconds: Double): Double {
        var left = resultSeconds.coerceAtLeast(0.0) * speed
        for (p in pieces) {
            val length = p.endInclusive - p.start
            if (left < length) return p.start + left
            left -= length
        }
        return pieces.last().endInclusive
    }
}
