package app.kova.core.photo

import kotlin.math.max

/**
 * A HEIC photo from an iPhone, a Samsung or another phone. The picture is usually cut into tiles, and it shares
 * the file with a small preview, an HDR layer, depth, camera notes and more. Kova swaps the tiles and keeps the
 * rest as it is.
 */
class HeifPhoto(private val b: ByteArray) {
    private class Box(val type: String, val start: Int, val at: Int, val end: Int)
    private class Place(val method: Int, val base: Long, val extents: List<Pair<Long, Long>>)
    private class Item(val id: Int, val type: String, val entry: Box)
    private class Link(val type: String, val from: Int, val to: List<Int>)
    /** Which property applies to an item, and whether a reader must understand it. */
    private class Use(val essential: Boolean, val index: Int)

    private val boxes: List<Box>
    /** Some makers put their own data behind the last box. */
    private val tail: Int
    private val meta: Box
    private val metaBoxes: List<Box>
    private val items: Map<Int, Item>
    private val places: Map<Int, Place>
    private val properties: List<Box>
    private val uses: Map<Int, List<Use>>
    private val links: List<Link>
    private val primary: Int
    private val tiles: List<Int>
    private val idat: Box?
    private var exifItem = -1; private var exifSkip = 0

    /** Size of the stored picture, before it is turned upright. */
    val storedWidth: Int; val storedHeight: Int
    val columns: Int; val rows: Int
    val tileWidth: Int; val tileHeight: Int
    val turns: Int
    val mirrored: Boolean
    val width: Int; val height: Int
    val bits: Int
    val tileCount get() = tiles.size
    val exif: Exif?
    val xmp: ByteArray?
    val icc: ByteArray?
    /** Colour numbers of the standard: primaries, transfer, matrix. */
    val colors: List<Int>?
    /** Cut to a smaller window by the camera. Such a picture keeps its size. */
    val windowed: Boolean
    val seeThrough: Boolean

    init {
        try {
            val found = mutableListOf<Box>()
            var p = 0
            while (p < b.size) { val x = box(p, b.size) ?: break; found += x; p = x.end }
            boxes = found; tail = p
            if (found.isEmpty() || found[0].type != "ftyp") throw PhotoFormatException("Not a HEIC photo")
            meta = found.firstOrNull { it.type == "meta" } ?: throw PhotoFormatException("No picture inside")
            if (found.any { it.type == "moov" || it.type == "moof" }) throw PhotoFormatException("An animated photo")
            metaBoxes = inside(meta.at + 4, meta.end)
            fun part(t: String) = metaBoxes.firstOrNull { it.type == t }
            idat = part("idat")
            val pitm = part("pitm") ?: throw PhotoFormatException("No picture inside")
            primary = if (u8(pitm.at) == 0) u16(pitm.at + 4) else u32(pitm.at + 4).toInt()
            items = part("iinf")!!.let { x -> inside(x.at + if (u8(x.at) == 0) 6 else 8, x.end) }.filter { it.type == "infe" && u8(it.at) >= 2 }.map { e ->
                val wide = u8(e.at) >= 3
                Item(if (wide) u32(e.at + 4).toInt() else u16(e.at + 4), name(e.at + if (wide) 10 else 8), e)
            }.associateBy { it.id }
            places = readPlaces(part("iloc")!!)
            links = part("iref")?.let { x ->
                val wide = u8(x.at) != 0; val n = if (wide) 4 else 2
                fun id(i: Int) = if (wide) u32(i).toInt() else u16(i)
                inside(x.at + 4, x.end).map { r -> Link(r.type, id(r.at), List(u16(r.at + n)) { id(r.at + n + 2 + n * it) }) }
            }.orEmpty()
            val iprp = part("iprp")!!
            val parts = inside(iprp.at, iprp.end)
            properties = parts.first { it.type == "ipco" }.let { inside(it.at, it.end) }
            uses = buildMap { parts.filter { it.type == "ipma" }.forEach { putAll(readUses(it)) } }

            val mine = propertiesOf(primary)
            val size = mine.firstOrNull { it.type == "ispe" } ?: throw PhotoFormatException("No size given")
            when (items[primary]?.type) {
                "hvc1" -> { tiles = listOf(primary); columns = 1; rows = 1; storedWidth = u32(size.at + 4).toInt(); storedHeight = u32(size.at + 8).toInt() }
                "grid" -> {
                    val g = data(primary)
                    rows = (g[2].toInt() and 255) + 1; columns = (g[3].toInt() and 255) + 1
                    val wide = g[1].toInt() and 1 == 1
                    fun n(i: Int) = (g[i].toInt() and 255 shl 8) or (g[i + 1].toInt() and 255)
                    storedWidth = if (wide) n(4) shl 16 or n(6) else n(4); storedHeight = if (wide) n(8) shl 16 or n(10) else n(6)
                    tiles = links.first { it.type == "dimg" && it.from == primary }.to
                    if (tiles.size != rows * columns || tiles.any { items[it]?.type != "hvc1" }) throw PhotoFormatException("An unusual kind of HEIC")
                }
                else -> throw PhotoFormatException("An unusual kind of HEIC")
            }
            val sizes = tiles.map { t -> propertiesOf(t).first { it.type == "ispe" }.let { u32(it.at + 4).toInt() to u32(it.at + 8).toInt() } }.distinct()
            if (sizes.size != 1) throw PhotoFormatException("An unusual kind of HEIC")
            tileWidth = sizes[0].first; tileHeight = sizes[0].second
            if (storedWidth <= 0 || storedHeight <= 0 || tileWidth * columns < storedWidth || tileHeight * rows < storedHeight) throw PhotoFormatException("Damaged header")
            turns = mine.firstOrNull { it.type == "irot" }?.let { u8(it.at) and 3 } ?: 0
            mirrored = mine.any { it.type == "imir" }
            seeThrough = links.any { l -> l.type == "auxl" && primary in l.to && propertiesOf(l.from).any { it.type == "auxC" && b.decodeToString(it.at + 4, it.end).let { t -> "auxid:1" in t || "alpha" in t } } }
            val window = mine.firstOrNull { it.type == "clap" }
            windowed = window != null
            fun cut(i: Int, whole: Int) = window?.let { (u32(it.at + i) / max(1, u32(it.at + i + 4))).toInt() }?.takeIf { it in 1..whole } ?: whole
            val w = cut(0, storedWidth); val h = cut(8, storedHeight)
            width = if (turns % 2 == 0) w else h; height = if (turns % 2 == 0) h else w
            val codec = propertiesOf(tiles[0]).firstOrNull { it.type == "hvcC" } ?: throw PhotoFormatException("An unusual kind of HEIC")
            bits = (u8(codec.at + 17) and 7) + 8

            val notes = links.filter { it.type == "cdsc" && primary in it.to }.map { it.from }
            exif = notes.firstOrNull { items[it]?.type == "Exif" }?.let { exifItem = it; data(it) }?.let { d ->
                if (d.size < 8) return@let null
                val skip = 4 + ((d[2].toInt() and 255 shl 8) or (d[3].toInt() and 255))
                exifSkip = skip
                d.copyOfRange(minOf(skip, d.size), d.size).takeIf(Exif::looksRight)?.let(::Exif)
            }
            xmp = notes.firstOrNull { items[it]?.type == "mime" }?.let { data(it) }
            val colr = (mine + propertiesOf(tiles[0])).filter { it.type == "colr" }
            icc = colr.firstOrNull { name(it.at) in setOf("prof", "rICC") }?.let { b.copyOfRange(it.at + 4, it.end) }?.takeIf { it.size > 128 }
            colors = colr.firstOrNull { name(it.at) == "nclx" }?.let { listOf(u16(it.at + 4), u16(it.at + 6), u16(it.at + 8)) }
        } catch (e: PhotoFormatException) { throw e
        } catch (e: Exception) { throw PhotoFormatException("This photo is damaged or incomplete") }
    }

    private fun u8(i: Int) = b[i].toInt() and 255
    private fun u16(i: Int) = u8(i) shl 8 or u8(i + 1)
    private fun u32(i: Int) = u16(i).toLong() shl 16 or u16(i + 2).toLong()
    private fun number(i: Int, n: Int) = when (n) { 0 -> 0L; 4 -> u32(i); 8 -> u32(i) shl 32 or u32(i + 4); 2 -> u16(i).toLong(); else -> throw PhotoFormatException("Damaged header") }
    private fun name(i: Int) = CharArray(4) { u8(i + it).toChar() }.concatToString()

    private fun box(p: Int, limit: Int): Box? {
        if (p + 8 > limit) return null
        var size = u32(p); var head = 8
        if (size == 1L) { if (p + 16 > limit) return null; size = number(p + 8, 8); head = 16 } else if (size == 0L) size = (limit - p).toLong()
        val t = name(p + 4)
        if (t == "uuid") head += 16
        if (size < head || p + size > limit || t.any { it.code !in 32..126 && it.code != 169 }) return null
        return Box(t, p, p + head, (p + size).toInt())
    }
    private fun inside(from: Int, to: Int) = buildList { var p = from; while (p < to) { val x = box(p, to) ?: break; add(x); p = x.end } }

    private fun propertiesOf(id: Int) = uses[id].orEmpty().mapNotNull { properties.getOrNull(it.index - 1) }

    private fun readPlaces(x: Box): Map<Int, Place> {
        val v = u8(x.at); var p = x.at + 4
        val o = u8(p) shr 4; val l = u8(p) and 15; val base = u8(p + 1) shr 4; val index = if (v > 0) u8(p + 1) and 15 else 0; p += 2
        val n = if (v < 2) u16(p).also { p += 2 } else u32(p).toInt().also { p += 4 }
        return buildMap { repeat(n) {
            val id = if (v < 2) u16(p).also { p += 2 } else u32(p).toInt().also { p += 4 }
            val method = if (v > 0) (u16(p) and 15).also { p += 2 } else 0
            if (u16(p) != 0 || method > 1) throw PhotoFormatException("An unusual kind of HEIC")
            p += 2
            val from = number(p, base); p += base
            val count = u16(p); p += 2
            put(id, Place(method, from, List(count) { p += index; val a = number(p, o); p += o; val s = number(p, l); p += l; a to s }))
        } }
    }

    private fun readUses(x: Box): Map<Int, List<Use>> {
        val v = u8(x.at); val wide = u8(x.at + 3) and 1 == 1
        var p = x.at + 8
        return buildMap { repeat(u32(x.at + 4).toInt()) {
            val id = if (v < 1) u16(p).also { p += 2 } else u32(p).toInt().also { p += 4 }
            put(id, List(u8(p++)) { if (wide) u16(p).let { p += 2; Use(it shr 15 == 1, it and 0x7FFF) } else u8(p++).let { Use(it shr 7 == 1, it and 127) } })
        } }
    }

    private fun data(id: Int): ByteArray {
        val l = places[id] ?: throw PhotoFormatException("This photo is damaged or incomplete")
        val start = if (l.method == 1) idat!!.at else 0
        val out = Bytes(l.extents.sumOf { it.second }.toInt().coerceIn(16, b.size))
        for ((o, n) in l.extents) {
            val from = start + l.base + o
            if (from < 0 || from + n > b.size) throw PhotoFormatException("This photo is damaged or incomplete")
            out.put(b, from.toInt(), if (n == 0L && l.method == 0 && l.extents.size == 1) b.size else (from + n).toInt())
        }
        return out.done()
    }

    /** All tiles one after the other as a plain H.265 stream, which any decoder reads like a video. */
    fun stream(): ByteArray {
        val out = Bytes(b.size)
        for (t in tiles) {
            val c = propertiesOf(t).firstOrNull { it.type == "hvcC" } ?: throw PhotoFormatException("An unusual kind of HEIC")
            var p = c.at + 23
            repeat(u8(c.at + 22)) { p++; val n = u16(p); p += 2; repeat(n) { val s = u16(p); out.put32(1); out.put(b, p + 2, p + 2 + s); p += 2 + s } }
            val size = (u8(c.at + 21) and 3) + 1
            val d = data(t); var q = 0
            while (q + size <= d.size) {
                var n = 0; for (i in 0 until size) n = n shl 8 or (d[q + i].toInt() and 255)
                q += size
                if (n < 0 || q + n > d.size) throw PhotoFormatException("This photo is damaged or incomplete")
                out.put32(1); out.put(d, q, q + n); q += n
            }
        }
        return out.done()
    }

    /** Tiles have a smallest size, so a photo with many of them has one too. */
    val smallestSide get() = if (tiles.size == 1) 0 else (max(64.0 * columns / storedWidth, 64.0 * rows / storedHeight) * max(storedWidth, storedHeight)).toInt() + 2

    /** Size for smaller tiles, so that the same grid covers a picture of [w] by [h]. */
    fun tileFor(w: Int, h: Int): Pair<Int, Int> {
        fun fit(side: Int, n: Int) = max(64, ((side + n - 1) / n + 15) / 16 * 16)
        return if (tiles.size == 1) w to h else fit(w, columns) to fit(h, rows)
    }

    /**
     * Puts a freshly encoded [stream] with one picture per tile in the place of the old tiles.
     * @param size new width and height of the stored picture when it was made smaller
     */
    fun rebuild(stream: ByteArray, size: Pair<Int, Int>?, keepNotes: Boolean): ByteArray {
        val new = Tiles(stream)
        if (new.pictures.size != tiles.size) throw PhotoFormatException("The result is incomplete")
        val old = propertiesOf(tiles[0]).first { it.type == "hvcC" }

        // Notes about the picture live in items of their own.
        val gone = if (keepNotes) emptySet() else items.values.filter { it.type in setOf("Exif", "mime", "uri ") }.map { it.id }.toSet()
        val fresh = properties.map { b.copyOfRange(it.start, it.end) }.toMutableList()
        val swap = mutableMapOf<Int, Map<String, Int>>()
        /** Changes a property of these [owners]. In its place when nobody else uses it, otherwise as a new one. */
        fun change(owners: List<Int>, type: String, content: ByteArray) {
            val now = owners.mapNotNull { o -> uses[o]?.firstOrNull { properties.getOrNull(it.index - 1)?.type == type }?.index }.toSet()
            val shared = uses.any { (id, list) -> id !in owners && list.any { it.index in now } }
            val index = if (now.size == 1 && !shared) now.first().also { fresh[it - 1] = wrap(type, content) } else { fresh += wrap(type, content); fresh.size }
            for (o in owners) swap[o] = swap[o].orEmpty() + (type to index)
        }
        change(tiles, "hvcC", new.header(b.copyOfRange(old.at, old.end)))
        size?.let { (w, h) ->
            val (tw, th) = tileFor(w, h)
            change(tiles, "ispe", ByteArray(4) + be(tw) + be(th))
            if (tiles[0] != primary) change(listOf(primary), "ispe", ByteArray(4) + be(w) + be(h))
        }
        val used = uses.filterKeys { it !in gone }.mapValues { (id, list) -> list.map { u -> val n = swap[id]?.get(properties.getOrNull(u.index - 1)?.type); if (n != null) Use(u.essential, n) else u } }

        val grid = if (size != null && tiles[0] != primary) data(primary).also { g ->
            val wide = g[1].toInt() and 1 == 1; val n = if (wide) 4 else 2
            for (i in 0 until n) { g[4 + i] = (size.first shr 8 * (n - 1 - i)).toByte(); g[4 + n + i] = (size.second shr 8 * (n - 1 - i)).toByte() }
        } else null

        // Everything that lives outside the header goes into one block, in the old order.
        val content = tiles.withIndex().associate { (i, t) -> t to new.pictures[i] }
        val outside = places.filter { it.value.method == 0 && it.key !in gone }.entries.sortedBy { it.value.base + (it.value.extents.firstOrNull()?.first ?: 0) }.map { it.key }
        val inner = places.filter { it.value.method == 1 && it.key !in gone }.keys
        val chunks = outside.map { id -> id to (content[id] ?: grid.takeIf { id == primary } ?: if (id == exifItem && size != null) resizedNotes(size) else data(id)) }

        fun header(blockAt: Long): ByteArray {
            val out = Bytes(meta.end - meta.start + 1024)
            out.put(b, meta.at, meta.at + 4)
            for (x in metaBoxes) when (x.type) {
                "iloc" -> out.put(wrap("iloc", Bytes().run {
                    put32(0x02000000); put(0x44); put(0); put32((outside.size + inner.size).toLong())
                    fun entry(id: Int, method: Int, extents: List<Pair<Long, Long>>) { put32(id.toLong()); put16(method); put16(0); put16(extents.size); extents.forEach { put32(it.first); put32(it.second) } }
                    var at = blockAt
                    for ((id, d) in chunks) { entry(id, 0, listOf(at to d.size.toLong())); at += d.size }
                    for (id in inner) places[id]!!.let { l -> entry(id, 1, l.extents.map { it.first + l.base to it.second }) }
                    done()
                }))
                "iinf" -> { val v = u8(x.at); val left = items.values.filter { it.id !in gone }.map { it.entry }
                    out.put(wrap("iinf", Bytes().run { put(b, x.at, x.at + 4); if (v == 0) put16(left.size) else put32(left.size.toLong()); left.forEach { put(b, it.start, it.end) }; done() })) }
                "iref" -> {
                    out.put(wrap("iref", Bytes().run { put(b, x.at, x.at + 4); inside(x.at + 4, x.end).forEachIndexed { i, r -> if (links[i].from !in gone) put(b, r.start, r.end) }; done() })) }
                "iprp" -> out.put(wrap("iprp", Bytes().run {
                    var written = false
                    for (y in inside(x.at, x.end)) when (y.type) {
                        "ipco" -> put(wrap("ipco", Bytes().run { fresh.forEach { put(it) }; done() }))
                        "ipma" -> if (!written) { written = true; put(wrap("ipma", writeUses(used))) }
                        else -> put(b, y.start, y.end)
                    }
                    done()
                }))
                "idat" -> { val at = out.size + 8; out.put(b, x.start, x.end)
                    if (grid != null) places[primary]!!.takeIf { it.method == 1 }?.let { l -> grid.copyInto(out.data, at + (l.base + l.extents[0].first).toInt()) } }
                else -> out.put(b, x.start, x.end)
            }
            return wrap("meta", out.done())
        }

        val headerSize = header(0).size
        val block = chunks.sumOf { it.second.size }
        var before = 0L; var seen = false
        for (x in boxes) { if (x.type == "mdat") { if (!seen) break }; before += if (x === meta) headerSize else x.end - x.start }
        val hasBlock = boxes.any { it.type == "mdat" }
        val out = Bytes(b.size)
        for (x in boxes) when {
            x === meta -> out.put(header(before + 8))
            x.type == "mdat" -> if (!seen) { seen = true; out.put32(block + 8L); out.text("mdat"); chunks.forEach { out.put(it.second) } }
            else -> out.put(b, x.start, x.end)
        }
        if (!hasBlock) throw PhotoFormatException("An unusual kind of HEIC")
        if (keepNotes) out.put(b, tail, b.size)
        return out.done()
    }

    private fun resizedNotes(size: Pair<Int, Int>): ByteArray {
        val all = data(exifItem); val e = exif ?: return all
        return all.copyOf(exifSkip) + Exif(e.tiff.copyOf()).also { it.resized(size.first, size.second) }.tiff
    }

    private fun writeUses(all: Map<Int, List<Use>>) = Bytes().run {
        val big = all.keys.any { it > 0xFFFF }; val wide = all.values.any { l -> l.any { it.index > 127 } }
        put(if (big) 1 else 0); put(0); put(0); put(if (wide) 1 else 0); put32(all.size.toLong())
        for ((id, list) in all.entries.sortedBy { it.key }) {
            if (big) put32(id.toLong()) else put16(id)
            put(list.size)
            for (u in list) { val e = if (u.essential) 1 else 0; if (wide) put16(e shl 15 or u.index) else put(e shl 7 or u.index) }
        }
        done()
    }

    private fun wrap(type: String, content: ByteArray) = Bytes(content.size + 8).run { put32(content.size + 8L); text(type); put(content); done() }
    private fun be(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    /** Takes a plain H.265 stream apart into its settings and its pictures. */
    private class Tiles(s: ByteArray) {
        val settings = mutableMapOf<Int, ByteArray>()
        val pictures = mutableListOf<ByteArray>()

        init {
            val starts = mutableListOf<Int>()
            var i = 0
            while (i + 3 < s.size) { if (s[i].toInt() == 0 && s[i + 1].toInt() == 0 && s[i + 2].toInt() == 1) { starts += i + 3; i += 3 } else i++ }
            var now = Bytes(1024)
            starts.forEachIndexed { n, from ->
                var to = if (n + 1 < starts.size) starts[n + 1] - 3 else s.size
                while (to > from && s[to - 1].toInt() == 0) to--
                val type = s[from].toInt() shr 1 and 63
                when {
                    type in 32..34 -> if (type !in settings) settings[type] = s.copyOfRange(from, to)
                    type < 32 -> {
                        // The first slice of a picture says so in its first bit.
                        if (s[from + 2].toInt() and 128 != 0 && now.size > 0) { pictures += now.done(); now = Bytes(1024) }
                        now.put32((to - from).toLong()); now.put(s, from, to)
                    }
                }
            }
            if (now.size > 0) pictures += now.done()
            if (settings.size != 3) throw PhotoFormatException("The result is incomplete")
        }

        fun header(old: ByteArray): ByteArray = Bytes(256).run {
            // Inside the stream a 3 follows every pair of zeros. The header wants the plain values.
            val sps = settings[33]!!; val plain = Bytes(32); var zeros = 0
            for (x in sps) { if (zeros >= 2 && x.toInt() == 3) { zeros = 0; continue }; plain.put(x.toInt()); zeros = if (x.toInt() == 0) zeros + 1 else 0; if (plain.size == 15) break }
            put(1); put(plain.data, 3, 15)
            put16(0xF000); put(0xFC)
            put(old, 16, 19) // colour layout and bits per colour stay the same
            put16(0); put(0x0F); put(3)
            for (t in 32..34) { put(0x80 or t); put16(1); put16(settings[t]!!.size); put(settings[t]!!) }
            done()
        }
    }
}
