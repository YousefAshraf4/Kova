package app.kova.core.photo

/** PNG as a list of named blocks. */
class PngFile(b: ByteArray) {
    class Chunk(val type: String, val raw: ByteArray) { val data get() = raw.copyOfRange(8, raw.size - 4) }
    val chunks = mutableListOf<Chunk>()
    val width: Int; val height: Int
    private val colorType: Int
    /** The format allows see-through pixels. Many screenshots allow them and have none. */
    val mayBeClear: Boolean
    val palette get() = colorType == 3
    val animated get() = chunks.any { it.type == "acTL" }

    init {
        fun n(i: Int) = (0..3).fold(0) { a, k -> a shl 8 or (b[i + k].toInt() and 255) }
        var p = 8
        while (p + 12 <= b.size) {
            val size = n(p); if (size < 0 || p + 12L + size > b.size) throw PhotoFormatException("The file ends early")
            chunks += Chunk(b.decodeToString(p + 4, p + 8), b.copyOfRange(p, p + 12 + size)); p += 12 + size
            if (chunks.last().type == "IEND") break
        }
        val head = chunks.firstOrNull()?.takeIf { it.type == "IHDR" }?.data ?: throw PhotoFormatException("Damaged header")
        if (chunks.last().type != "IEND") throw PhotoFormatException("The file ends early")
        width = n(16); height = n(20); colorType = head[9].toInt()
        mayBeClear = colorType >= 4 || chunks.any { it.type == "tRNS" }
    }

    val exif get() = chunks.firstOrNull { it.type == "eXIf" }?.data?.let { if (it.startsWith(Exif.JPEG_HEAD)) it.copyOfRange(6, it.size) else it }?.takeIf(Exif::looksRight)

    /** Every text note, in the order of the file. [inflate] unpacks compressed ones. */
    fun texts(inflate: (ByteArray) -> ByteArray?): List<Pair<String, ByteArray>> = chunks.mapNotNull { c ->
        val d = c.data; val zero = d.indexOf(0); if (zero < 0) return@mapNotNull null
        val key = d.decodeToString(0, zero)
        when (c.type) {
            "tEXt" -> key to CharArray(d.size - zero - 1) { (d[zero + 1 + it].toInt() and 255).toChar() }.concatToString().encodeToByteArray()
            "zTXt" -> inflate(d.copyOfRange(zero + 2, d.size))?.let { key to it }
            "iTXt" -> { var p = zero + 3; repeat(2) { while (p < d.size && d[p].toInt() != 0) p++; p++ }
                val rest = if (p < d.size) d.copyOfRange(p, d.size) else ByteArray(0); (if (d[zero + 1].toInt() == 1) inflate(rest) else rest)?.let { key to it } }
            else -> null
        }
    }
    fun icc(inflate: (ByteArray) -> ByteArray?) = chunks.firstOrNull { it.type == "iCCP" }?.data?.let { d -> inflate(d.copyOfRange(d.indexOf(0) + 2, d.size)) }

    /** The picture data of [other], which holds the same pixels, with the notes of this file. */
    fun with(other: PngFile, keepNotes: Boolean): ByteArray? {
        if (other.colorType != colorType && !(palette && other.colorType == 6)) return null
        val picture = setOf("IHDR", "PLTE", "tRNS", "IDAT", "IEND")
        val look = setOf("gAMA", "cHRM", "sRGB", "iCCP", "cICP", "mDCV", "cLLI")
        // Blocks that index the palette or describe the old size would be wrong in the new file.
        val mine = chunks.filter { it.type !in picture && it.type !in setOf("hIST", "bKGD", "sBIT", "sPLT") && (keepNotes || it.type in look) }
        val first = chunks.indexOfFirst { it.type == "IDAT" }
        val (before, after) = mine.partition { chunks.indexOf(it) < first }
        val out = Bytes(1 shl 16)
        out.put(SIGNATURE)
        val theirs = other.chunks.filter { it.type in picture }
        out.put(theirs[0].raw); before.filter { it.type in look }.forEach { out.put(it.raw) }
        theirs.filter { it.type == "PLTE" || it.type == "tRNS" }.forEach { out.put(it.raw) }
        before.filter { it.type !in look }.forEach { out.put(it.raw) }
        theirs.filter { it.type == "IDAT" }.forEach { out.put(it.raw) }; after.forEach { out.put(it.raw) }
        out.put(theirs.last().raw)
        return out.done()
    }

    companion object { val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10) }
}

/** WebP as a list of named blocks. */
class WebpFile(b: ByteArray) {
    val chunks: Map<String, ByteArray>
    val width: Int; val height: Int
    val animated: Boolean; val mayBeClear: Boolean

    init {
        chunks = buildMap {
            var p = 12
            while (p + 8 <= b.size) {
                val size = (3 downTo 0).fold(0) { a, k -> a shl 8 or (b[p + 4 + k].toInt() and 255) }
                if (size < 0 || p + 8L + size > b.size) throw PhotoFormatException("The file ends early")
                val t = b.decodeToString(p, p + 4); if (t !in this) put(t, b.copyOfRange(p + 8, p + 8 + size)); p += 8 + size + (size and 1)
            }
        }
        fun ByteArray.u(i: Int) = this[i].toInt() and 255
        val x = chunks["VP8X"]; val lossy = chunks["VP8 "]; val exact = chunks["VP8L"]
        animated = "ANIM" in chunks
        when {
            x != null -> { width = 1 + (x.u(4) or (x.u(5) shl 8) or (x.u(6) shl 16)); height = 1 + (x.u(7) or (x.u(8) shl 8) or (x.u(9) shl 16)); mayBeClear = x.u(0) and 16 != 0 }
            lossy != null -> { width = (lossy.u(6) or (lossy.u(7) shl 8)) and 0x3FFF; height = (lossy.u(8) or (lossy.u(9) shl 8)) and 0x3FFF; mayBeClear = false }
            exact != null -> { val v = exact.u(1) or (exact.u(2) shl 8) or (exact.u(3) shl 16) or (exact.u(4) shl 24); width = 1 + (v and 0x3FFF); height = 1 + (v ushr 14 and 0x3FFF); mayBeClear = v ushr 28 and 1 == 1 }
            else -> throw PhotoFormatException("No picture inside")
        }
    }
    val exif get() = chunks["EXIF"]?.let { if (it.startsWith(Exif.JPEG_HEAD)) it.copyOfRange(6, it.size) else it }?.takeIf(Exif::looksRight)
}
