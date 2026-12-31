package app.kova.core.photo

import kotlin.math.max

/**
 * A JPEG with everything around the picture: notes from the camera, colour profile, HDR layer, motion video.
 * Only the picture itself is written anew.
 */
class JpegPhoto(private val bytes: ByteArray) {
    private val reader = JpegReader(bytes)
    val width get() = reader.width
    val height get() = reader.height
    val components get() = reader.components
    private val exifAt = reader.segments.firstOrNull { it.marker == 0xE1 && it.data.startsWith(Exif.JPEG_HEAD) }
    val exif = exifAt?.let { Exif(it.data.copyOfRange(6, it.data.size)) }
    /** Brightness plus two colours, the only layout that can be resized without risk. */
    val ordinary get() = components.size == 1 || components.size == 3 && components.map { it.id } != listOf(82, 71, 66) &&
        reader.segments.none { it.marker == 0xEE && it.data.size >= 12 && it.data[11].toInt() == 0 && it.data.startsWith("Adobe".encodeToByteArray()) }

    /** Rounds the stored frequencies again. The picture is never turned into pixels. */
    fun squeeze(strength: Strength, keepNotes: Boolean, onProgress: (Double, Long) -> Unit = { _, _ -> }): ByteArray {
        val c = reader.components
        val source = c.map { reader.steps[it.table] ?: throw PhotoFormatException("Damaged header") }
        val steps = c.indices.map { strength.steps(it > 0, source[it]) }
        val writer = JpegWriter(width, height, c, steps, strength.price)
        val rows = Array(c.size) { FloatArray(64 * c[it].across * c[it].v) }
        reader.read { y, v ->
            for (i in v.indices) { val t = source[i]; val o = rows[i]; val q = v[i]; for (k in o.indices) o[k] = (q[k] * t[k and 63]).toFloat() }
            writer.row(rows)
            if (y and 7 == 0) onProgress(0.8 * (y + 1) / reader.groupRows, writer.bitsSoFar / 8)
        }
        return finish(writer, keepNotes, null, onProgress)
    }

    /** Pieces of this photo to try things on. */
    fun mosaic(): Mosaic? {
        val source = components.map { reader.steps[it.table] ?: throw PhotoFormatException("Damaged header") }
        val rows = Array(components.size) { FloatArray(64 * components[it].across * components[it].v) }
        return Mosaic.of(width, height, components, source) { use -> reader.read { y, v ->
            for (i in v.indices) { val t = source[i]; val o = rows[i]; val q = v[i]; for (k in o.indices) o[k] = (q[k] * t[k and 63]).toFloat() }
            use(y, rows)
        } }
    }

    /** Writes [planes], a resized copy of this picture, with the same surroundings. */
    fun replace(planes: List<Plane8>, shape: List<Component>, strength: Strength, keepNotes: Boolean, onProgress: (Double, Long) -> Unit = { _, _ -> }): ByteArray {
        reader.read { _, _ -> } // finds where the picture ends
        return finish(encode(planes, shape, strength, onProgress), keepNotes, planes[0], onProgress)
    }

    private fun finish(writer: JpegWriter, keepNotes: Boolean, resized: Plane8?, onProgress: (Double, Long) -> Unit): ByteArray {
        val notes = if (keepNotes) reader.segments.map { s ->
            if (s === exifAt && resized != null) s.marker to Exif.JPEG_HEAD + Exif(s.data.copyOfRange(6, s.data.size)).also { it.resized(resized.width, resized.height) }.tiff
            else s.marker to s.data
        } else bare()
        val out = writer.write(notes) { f, n -> onProgress(0.8 + 0.2 * f, n.toLong()) }
        if (!keepNotes) return out
        if (reader.end < bytes.size) {
            movePictures(out)
            return out + bytes.copyOfRange(reader.end, bytes.size)
        }
        return out
    }

    /** What the picture needs to look right, and nothing about who, where or when. */
    private fun bare() = listOfNotNull(exif?.orientation?.takeIf { it > 1 }?.let { 0xE1 to Exif.JPEG_HEAD + Exif.upright(it).tiff }) +
        reader.segments.filter { it.marker == 0xE0 && it.data.startsWith("JFIF".encodeToByteArray()) || it.marker == 0xEE || it.marker == 0xE2 && it.data.startsWith(Exif.ICC_HEAD) }.map { it.marker to it.data }

    /** Phones list further pictures in the file, such as the HDR layer, by position. Those have moved. */
    private fun movePictures(out: ByteArray) {
        val head = "MPF\u0000".encodeToByteArray()
        val old = reader.segments.firstOrNull { it.marker == 0xE2 && it.data.startsWith(head) } ?: return
        // Header blocks come first in the new file, one after the other.
        var at = 2
        for (s in reader.segments) { if (s === old) break; at += 4 + s.data.size }
        val from = old.at + 4; val to = at + 4 + 4
        fun u8(i: Int) = out[to + i].toInt() and 255
        if (to + 8 > out.size) return
        val little = u8(0) == 0x49
        fun get(i: Int, n: Int): Long { var v = 0L; for (k in 0 until n) v = v or (u8(i + k).toLong() shl 8 * if (little) k else n - 1 - k); return v }
        fun set(i: Int, v: Long) { for (k in 0..3) out[to + i + k] = (v shr 8 * if (little) k else 3 - k).toByte() }
        val limit = old.data.size - 4
        val dir = get(4, 4).toInt()
        if (dir < 8 || dir + 2 > limit) return
        for (e in 0 until get(dir, 2).toInt()) {
            val p = dir + 2 + 12 * e
            if (p + 12 > limit) return
            if (get(p, 2) != 0xB002L) continue
            val count = get(p + 4, 4).toInt() / 16; val list = get(p + 8, 4).toInt()
            for (i in 0 until count) {
                val q = list + 16 * i
                if (list < 8 || q + 16 > limit) return
                val offset = get(q + 8, 4)
                if (offset == 0L) set(q + 4, out.size.toLong())
                else { val place = from + offset; if (place >= reader.end) set(q + 8, place - reader.end + out.size - to) }
            }
        }
    }

    companion object {
        fun encode(planes: List<Plane8>, like: List<Component>, strength: Strength, onProgress: (Double, Long) -> Unit): JpegWriter {
            val w = planes[0].width; val h = planes[0].height
            val c = layout(like, w, h)
            val writer = JpegWriter(w, h, c, c.indices.map { strength.steps(it > 0, null) }, strength.price)
            val rows = Array(c.size) { FloatArray(64 * c[it].across * c[it].v) }
            val n = c[0].down / c[0].v
            for (y in 0 until n) {
                for (i in c.indices) Dct.row(planes[i], c[i], y, rows[i])
                writer.row(rows)
                if (y and 7 == 0) onProgress(0.8 * (y + 1) / n, writer.bitsSoFar / 8)
            }
            return writer
        }

        /** Pieces of a picture that isn't a JPEG yet. */
        fun mosaic(planes: List<Plane8>, like: List<Component>): Mosaic? {
            val c = layout(like, planes[0].width, planes[0].height)
            val rows = Array(c.size) { FloatArray(64 * c[it].across * c[it].v) }
            return Mosaic.of(planes[0].width, planes[0].height, c, c.map { null }) { use ->
                for (y in 0 until c[0].down / c[0].v) { for (i in c.indices) Dct.row(planes[i], c[i], y, rows[i]); use(y, rows) }
            }
        }

        fun layout(like: List<Component>, w: Int, h: Int): List<Component> {
            val list = like.map { Component(it.id, it.h, it.v, it.table) }
            val maxH = list.maxOf { it.h }; val maxV = list.maxOf { it.v }
            val columns = (w + 8 * maxH - 1) / (8 * maxH); val rows = (h + 8 * maxV - 1) / (8 * maxV)
            for (c in list) {
                c.across = columns * c.h; c.down = rows * c.v
                c.realAcross = ((w * c.h + maxH - 1) / maxH + 7) / 8; c.realDown = ((h * c.v + maxV - 1) / maxV + 7) / 8
            }
            return list
        }

        /** Header blocks for a picture that comes from another format. */
        fun notes(exif: ByteArray?, xmp: ByteArray?, icc: ByteArray?, comments: List<String>): List<Pair<Int, ByteArray>> = buildList {
            add(0xE0 to byteArrayOf(0x4A, 0x46, 0x49, 0x46, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0))
            if (exif != null && exif.size < 65_000) add(0xE1 to Exif.JPEG_HEAD + exif)
            if (xmp != null && xmp.size < 65_000) add(0xE1 to Exif.XMP_HEAD + xmp)
            if (icc != null) {
                val parts = max(1, (icc.size + 65_000) / 65_001)
                if (parts < 256) for (i in 0 until parts) add(0xE2 to Exif.ICC_HEAD + byteArrayOf((i + 1).toByte(), parts.toByte()) + icc.copyOfRange(i * 65_001, minOf(icc.size, (i + 1) * 65_001)))
            }
            comments.forEach { c -> add(0xFE to c.encodeToByteArray().let { if (it.size > 65_000) it.copyOf(65_000) else it }) }
        }
    }
}
