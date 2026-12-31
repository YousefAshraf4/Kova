package app.kova.core

import kotlin.math.round
import kotlin.math.roundToInt

fun trimNumber(v: Double): String = if (v == round(v)) v.toLong().toString() else (round(v * 10) / 10).toString()

fun bytes(b: Long): String = when {
    b < 1_000 -> "$b B"
    b < 1_000_000 -> "${b / 1_000} KB"
    b < 1_000_000_000 -> (b / 1e6).let { if (it >= 100) "${it.roundToInt()} MB" else "${trimNumber(it)} MB" }
    else -> "${round(b / 1e7) / 100} GB"
}

fun clock(seconds: Double): String {
    val t = seconds.roundToInt().coerceAtLeast(0)
    val s = (t % 60).toString().padStart(2, '0')
    return if (t >= 3600) "${t / 3600}:${(t / 60 % 60).toString().padStart(2, '0')}:$s" else "${t / 60}:$s"
}

/** Reads `90`, `1:30` or `1:02:03.5`. Null when it isn't a time. */
fun parseClock(text: String): Double? {
    val parts = text.trim().split(':')
    if (parts.size > 3) return null
    var total = 0.0
    for (p in parts) total = total * 60 + (p.toDoubleOrNull()?.takeIf { it >= 0 && it.isFinite() } ?: return null)
    return total
}

fun percentSaved(before: Long, after: Long): Int = if (before <= 0) 0 else ((1 - after.toDouble() / before) * 100).roundToInt()
