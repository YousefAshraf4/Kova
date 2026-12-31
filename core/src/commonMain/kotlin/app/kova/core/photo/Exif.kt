package app.kova.core.photo

/** What a camera noted down, as a TIFF block. Values are changed in place, so everything else stays byte for byte. */
class Exif(val tiff: ByteArray) {
    private val little = tiff.size > 1 && tiff[0].toInt() == 0x49
    /** Tag to the position of its 12 byte entry. The first directory and the camera's own one. */
    private val main = mutableMapOf<Int, Int>()
    private val camera = mutableMapOf<Int, Int>()

    init {
        runCatching {
            directory(long(4).toInt(), main)
            main[0x8769]?.let { directory(long(it + 8).toInt(), camera) }
        }
    }

    private fun directory(at: Int, into: MutableMap<Int, Int>) {
        if (at < 8 || at + 2 > tiff.size) return
        for (i in 0 until short(at)) { val e = at + 2 + 12 * i; if (e + 12 > tiff.size) return; into[short(e)] = e }
    }

    private fun u8(i: Int) = tiff[i].toInt() and 255
    private fun short(i: Int) = if (little) u8(i) or (u8(i + 1) shl 8) else (u8(i) shl 8) or u8(i + 1)
    private fun long(i: Int) = if (little) short(i).toLong() or (short(i + 2).toLong() shl 16) else (short(i).toLong() shl 16) or short(i + 2).toLong()
    private fun number(e: Int?) = e?.let { when (short(it + 2)) { 3 -> short(it + 8).toLong(); 4 -> long(it + 8); else -> null } }

    private fun set(e: Int?, v: Int) {
        e ?: return
        val wide = when (short(e + 2)) { 3 -> false; 4 -> true; else -> return }
        for (i in 0 until if (wide) 4 else 2) tiff[e + 8 + if (little) i else (if (wide) 3 else 1) - i] = (v shr (8 * i)).toByte()
    }

    var orientation: Int?
        get() = number(main[0x112])?.toInt()?.takeIf { it in 1..8 }
        set(v) = set(main[0x112], v!!)
    val hasPlace get() = main[0x8825]?.let { e -> runCatching { val at = long(e + 8).toInt(); (0 until short(at)).any { short(at + 2 + 12 * it) == 2 } }.getOrDefault(false) } ?: false

    fun resized(width: Int, height: Int) {
        set(camera[0xA002], width); set(camera[0xA003], height); set(main[0x100], width); set(main[0x101], height)
    }

    companion object {
        val JPEG_HEAD = "Exif\u0000\u0000".encodeToByteArray()
        val XMP_HEAD = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()
        val ICC_HEAD = "ICC_PROFILE\u0000".encodeToByteArray()

        fun looksRight(t: ByteArray) = t.size > 8 && (t[0].toInt() == 0x49 && t[1].toInt() == 0x49 || t[0].toInt() == 0x4D && t[1].toInt() == 0x4D)

        /** The least that still turns the picture the right way up. */
        fun upright(orientation: Int) = Exif(byteArrayOf(0x4D, 0x4D, 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0))
    }
}

fun ByteArray.startsWith(head: ByteArray) = size >= head.size && head.indices.all { this[it] == head[it] }
