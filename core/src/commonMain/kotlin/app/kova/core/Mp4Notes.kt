package app.kova.core

/** Reads parts of a file without loading all of it. */
interface Reader {
    val size: Long
    fun read(at: Long, count: Int): ByteArray
    fun close()
}

/** A stretch of a new file: either [data], or bytes [from] until [to] of the file being rewritten. */
class Piece(val data: ByteArray? = null, val from: Long = 0, val to: Long = 0)

/**
 * Carries over what a camera wrote about a video: place, dates, maker, model, and everything a phone brand adds in its
 * own way. ffmpeg knows only some of it, so Kova copies the original blocks byte for byte.
 */
internal object Mp4Notes {
    private class Box(val type: String, val at: Long, val head: Int, val end: Long)

    /** What was found in the original. */
    class Notes(val movie: ByteArray, val movieTimes: ByteArray?, val video: Track?, val audio: List<Track>, val outside: List<ByteArray>, val placeBlanked: Boolean)
    class Track(val blocks: ByteArray, val times: ByteArray?, val mediaTimes: ByteArray?)

    private const val LIMIT = 32_000_000
    /** Android overwrites the whole block that holds the place, even its name, when it hides it from an app. */
    private const val BLANK = "\u0000\u0000\u0000\u0000"

    private fun n(b: ByteArray, i: Int) = (0..3).fold(0L) { a, k -> a shl 8 or (b[i + k].toLong() and 255) }
    private fun long(b: ByteArray, i: Int) = n(b, i) shl 32 or n(b, i + 4)
    private fun name(b: ByteArray, i: Int) = CharArray(4) { (b[i + it].toInt() and 255).toChar() }.concatToString()

    private fun boxes(r: Reader, from: Long, to: Long): List<Box> = buildList {
        var p = from
        while (p + 8 <= to && size < 100_000) {
            val h = r.read(p, 16.coerceAtMost((to - p).toInt().coerceAtLeast(8).coerceAtMost(16)))
            var length = n(h, 0); var head = 8
            if (length == 1L && h.size == 16) { length = long(h, 8); head = 16 } else if (length == 0L) length = to - p
            if (length < head || p + length > to) break
            add(Box(name(h, 4), p, head, p + length)); p += length
        }
    }
    private fun boxes(r: Reader, b: Box) = boxes(r, b.at + b.head, b.end)
    private fun whole(r: Reader, b: Box): ByteArray = (b.end - b.at).let { if (it > LIMIT) ByteArray(0) else r.read(b.at, it.toInt()) }

    /** Null when the file isn't an MP4 or MOV. */
    fun read(r: Reader): Notes? {
        val top = boxes(r, 0, r.size)
        val moov = top.firstOrNull { it.type == "moov" } ?: return null
        val inner = boxes(r, moov)
        // Chapters may no longer fit after a trim, and ffmpeg writes them itself.
        fun user(b: Box) = boxes(r, b).filter { it.type != "chpl" }.fold(ByteArray(0)) { a, x ->
            a + whole(r, x).also { if (x.type == BLANK) "free".encodeToByteArray().copyInto(it, 4) }
        }.let { if (it.isEmpty()) it else box("udta", it) }
        fun blocks(list: List<Box>, types: Set<String>) = list.filter { it.type in types }.fold(ByteArray(0)) { a, x -> a + if (x.type == "udta") user(x) else whole(r, x) }
        fun times(b: Box?) = b?.let { val d = whole(r, it); if (d.size < it.head + 20) null else if (d[it.head].toInt() == 1) d.copyOfRange(it.head + 4, it.head + 20) else pair(n(d, it.head + 4), n(d, it.head + 8)) }
        val tracks = inner.filter { it.type == "trak" }.mapNotNull { t ->
            val parts = boxes(r, t)
            val media = parts.firstOrNull { it.type == "mdia" }?.let { boxes(r, it) } ?: return@mapNotNull null
            val kind = media.firstOrNull { it.type == "hdlr" }?.let { val d = whole(r, it); if (d.size >= it.head + 12) name(d, it.head + 8) else null }
            kind to Track(blocks(parts, setOf("udta", "meta", "uuid")), times(parts.firstOrNull { it.type == "tkhd" }), times(media.firstOrNull { it.type == "mdhd" }))
        }
        return Notes(
            blocks(inner, setOf("udta", "meta", "uuid")), times(inner.firstOrNull { it.type == "mvhd" }),
            tracks.firstOrNull { it.first == "vide" }?.second, tracks.filter { it.first == "soun" }.map { it.second },
            top.filter { it.type == "uuid" && it.end - it.at < 4_000_000 }.map { whole(r, it) },
            inner.any { u -> u.type == "udta" && boxes(r, u).any { it.type == BLANK } },
        )
    }

    /** Created and changed, as two 64 bit numbers. */
    private fun pair(a: Long, b: Long) = ByteArray(16) { i -> (if (i < 8) a shr 8 * (7 - i) else b shr 8 * (15 - i)).toByte() }

    /**
     * Describes a new file made of [r], a video that ffmpeg wrote, and [notes].
     * @param front puts the index first, so that a video on the web starts at once
     */
    fun graft(r: Reader, notes: Notes?, front: Boolean, audioTracks: List<Int>): List<Piece>? {
        val top = boxes(r, 0, r.size)
        val moov = top.firstOrNull { it.type == "moov" } ?: return null
        val data = top.filter { it.type == "mdat" }
        if (data.isEmpty() || moov.end - moov.at > LIMIT * 4L || top.last().end != r.size) return null
        val old = r.read(moov.at, (moov.end - moov.at).toInt())
        val m = Memory(old)
        var sound = 0; var picture = false

        fun stamp(b: Box, times: ByteArray?): ByteArray {
            val d = whole(m, b)
            if (times == null || times.all { it.toInt() == 0 }) return d
            if (d[b.head].toInt() == 1) times.copyInto(d, b.head + 4)
            else { if (long(times, 0) > 0xFFFFFFFFL) return d; times.copyInto(d, b.head + 4, 4, 8); times.copyInto(d, b.head + 8, 12, 16) }
            return d
        }
        fun chapters(b: Box) = boxes(m, b).filter { it.type == "chpl" }.fold(ByteArray(0)) { a, x -> a + whole(m, x) }

        fun track(t: Box): ByteArray {
            val parts = boxes(m, t)
            val mdia = parts.first { it.type == "mdia" }
            val kind = boxes(m, mdia).first { it.type == "hdlr" }.let { name(whole(m, it), it.head + 8) }
            val from = when (kind) {
                "vide" -> if (picture) null else notes?.video.also { picture = true }
                "soun" -> notes?.audio?.getOrNull(audioTracks.getOrElse(sound) { -1 }).also { sound++ }
                else -> null
            } ?: return whole(m, t)
            val out = parts.fold(ByteArray(0)) { a, x -> a + when {
                x.type == "tkhd" -> stamp(x, from.times)
                x.type == "mdia" -> box("mdia", boxes(m, x).fold(ByteArray(0)) { c, y -> c + if (y.type == "mdhd") stamp(y, from.mediaTimes) else whole(m, y) })
                x.type in setOf("udta", "meta") && from.blocks.isNotEmpty() -> ByteArray(0)
                else -> whole(m, x)
            } }
            return box("trak", out + from.blocks)
        }

        var content = ByteArray(0)
        var kept = ByteArray(0)
        for (x in boxes(m, Box("moov", 0, moov.head, old.size.toLong()))) content += when {
            x.type == "mvhd" -> stamp(x, notes?.movieTimes)
            x.type == "trak" -> track(x)
            x.type == "udta" && notes != null && notes.movie.isNotEmpty() -> { kept = chapters(x); ByteArray(0) }
            else -> whole(m, x)
        }
        if (notes != null) content += notes.movie
        if (kept.isNotEmpty()) content += box("udta", kept)
        val fresh = box("moov", content)
        val outside = notes?.outside.orEmpty().map { Piece(it) }

        val rest = top.filter { it !== moov && it.type != "free" }
        val pieces = rest.map { Piece(from = it.at, to = it.end) }
        // Where the picture data starts decides what every position in the index means.
        val oldStart = data[0].at
        val lead = rest.takeWhile { it !== data[0] }.sumOf { it.end - it.at }
        val moved = lead + (if (front) fresh.size else 0) - oldStart
        if (data.size > 1 && rest.dropWhile { it !== data[0] }.zipWithNext().any { (a, b) -> a.end != b.at }) return null
        if (!shift(fresh, moved)) return if (front) graft(r, notes, false, audioTracks) else null
        val at = rest.indexOf(data[0])
        return if (front) pieces.take(at) + Piece(fresh) + pieces.drop(at) + outside else pieces + Piece(fresh) + outside
    }

    /** Adds [by] to every position in the index. False when one no longer fits. */
    private fun shift(moov: ByteArray, by: Long): Boolean {
        if (by == 0L) return true
        val m = Memory(moov); var fine = true
        fun walk(b: Box) {
            for (x in boxes(m, b)) when (x.type) {
                "trak", "mdia", "minf", "stbl" -> walk(x)
                "stco", "co64" -> {
                    val wide = x.type == "co64"; val start = x.at.toInt() + x.head
                    for (i in 0 until n(moov, start + 4).toInt()) {
                        val p = start + 8 + i * if (wide) 8 else 4
                        val v = (if (wide) long(moov, p) else n(moov, p)) + by
                        if (v < 0 || !wide && v > 0xFFFFFFFFL) { fine = false; return }
                        for (k in 0 until if (wide) 8 else 4) moov[p + k] = (v shr 8 * ((if (wide) 7 else 3) - k)).toByte()
                    }
                }
            }
        }
        walk(Box("moov", 0, 8, moov.size.toLong()))
        return fine
    }

    private fun box(type: String, content: ByteArray): ByteArray {
        val size = content.size + 8
        return byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()) + type.encodeToByteArray() + content
    }

    private class Memory(val b: ByteArray) : Reader {
        override val size get() = b.size.toLong()
        override fun read(at: Long, count: Int) = b.copyOfRange(at.toInt(), at.toInt() + count)
        override fun close() = Unit
    }
}
