package app.kova.core

import app.kova.core.photo.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.coroutines.coroutineContext
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class PhotoKind(val label: String, val extension: String, val mime: String) {
    JPEG("JPEG", "jpg", "image/jpeg"), HEIC("HEIC", "heic", "image/heic"), PNG("PNG", "png", "image/png"), WEBP("WebP", "webp", "image/webp"), BMP("BMP", "bmp", "image/bmp"),
}

data class PhotoInfo(val kind: PhotoKind, val width: Int, val height: Int, val sizeBytes: Long, val hasPlace: Boolean)

@Serializable
data class PhotoSettings(
    val mode: SizeMode = SizeMode.QUALITY,
    /** 1 to 100, on the scale that photo programs share. */
    val quality: Int = 80,
    val targetMb: Double = 1.0,
    /** Longest allowed side in pixels. 0 keeps the original size. */
    val longSide: Int = 0,
    /** Turns every photo into a JPEG, which opens everywhere. */
    val toJpeg: Boolean = false,
    val keepMetadata: Boolean = true,
    val suffix: String = "_small",
) {
    fun normalized() = copy(
        mode = if (mode == SizeMode.BITRATE) SizeMode.QUALITY else mode, quality = quality.coerceIn(10, 97),
        targetMb = targetMb.coerceIn(0.05, 200.0), longSide = if (longSide <= 0) 0 else longSide.coerceIn(200, 20_000),
    )
}

enum class PhotoPreset(val label: String, val hint: String) {
    SAME("Same quality", "As small as possible without looking any different, even up close"),
    BALANCED("Balanced", "Much smaller, still good. Keeps the full size"),
    SMALL("Small", "Good for chat"),
    FIT("Fit to size", "Hit an exact limit"),
    CUSTOM("Custom", "Your own settings");

    fun applyTo(s: PhotoSettings) = when (this) {
        SMALL -> s.copy(mode = SizeMode.QUALITY, quality = 70, longSide = 2048)
        BALANCED -> s.copy(mode = SizeMode.QUALITY, quality = 80, longSide = 0)
        SAME -> s.copy(mode = SizeMode.SAME, longSide = 0)
        FIT -> s.copy(mode = SizeMode.TARGET_SIZE, longSide = 0)
        CUSTOM -> s
    }

    companion object {
        fun of(s: PhotoSettings) = if (s.mode == SizeMode.TARGET_SIZE) FIT else listOf(SAME, BALANCED, SMALL).firstOrNull { it.applyTo(s) == s } ?: CUSTOM
    }
}

/** Seconds without a sign of life. One picture gives none until it is done, and a large one is slow on an old phone. */
private const val PATIENCE = 300

val PHOTO_LIMITS = listOf(0.2, 0.5, 1.0, 2.0, 5.0)

/** The caller owns [workDir], which holds [file], and must delete it. */
class PhotoResult(val workDir: String, val file: String, val bytes: Long, val width: Int, val height: Int, val kind: PhotoKind, val pointless: Boolean, val note: String?,
    /** How alike the original and this look, out of 100, where that was measured. */
    val likeness: Double? = null)

/** Compresses photos. The original is only ever read. */
class PhotoCompressor(private val engine: Engine, private val files: Files) {
    suspend fun probe(source: String): PhotoInfo = guarded { info(engine.read(source)) }

    private fun info(b: ByteArray): PhotoInfo {
        fun of(kind: PhotoKind, w: Int, h: Int, exif: Exif?, turned: Boolean = false) = PhotoInfo(kind, if (turned) h else w, if (turned) w else h, b.size.toLong(), exif?.hasPlace == true)
        fun turned(e: Exif?) = (e?.orientation ?: 1) > 4
        return when (val k = kind(b)) {
            PhotoKind.JPEG -> JpegPhoto(b).let { of(k, it.width, it.height, it.exif, turned(it.exif)) }
            PhotoKind.HEIC -> HeifPhoto(b).let { of(k, it.width, it.height, it.exif) }
            PhotoKind.PNG -> PngFile(b).let { if (it.animated) throw PhotoFormatException(MOVING); of(k, it.width, it.height, it.exif?.let(::Exif)) }
            PhotoKind.WEBP -> WebpFile(b).let { if (it.animated) throw PhotoFormatException(MOVING); val e = it.exif?.let(::Exif); of(k, it.width, it.height, e, turned(e)) }
            PhotoKind.BMP -> of(k, number(b, 18), kotlin.math.abs(number(b, 22)), null)
        }
    }

    private fun number(b: ByteArray, at: Int) = (3 downTo 0).fold(0) { a, j -> a shl 8 or (b[at + j].toInt() and 255) }

    private fun kind(b: ByteArray): PhotoKind {
        fun text(i: Int, n: Int) = if (b.size >= i + n) CharArray(n) { (b[i + it].toInt() and 255).toChar() }.concatToString() else ""
        return when {
            b.isEmpty() -> throw PhotoFormatException("This file is empty")
            b.size > 2 && b[0].toInt() == -1 && b[1].toInt() == -40 -> PhotoKind.JPEG
            b.startsWith(PngFile.SIGNATURE) -> PhotoKind.PNG
            text(0, 4) == "RIFF" && text(8, 4) == "WEBP" -> PhotoKind.WEBP
            text(4, 4) == "ftyp" -> {
                val brands = text(8, min(b.size - 8, max(8, (b[3].toInt() and 255) - 8)))
                if ("avi" in brands) throw PhotoFormatException("AVIF photos are already as compact as Kova could make them")
                if ("crx" in brands) throw PhotoFormatException(RAW)
                PhotoKind.HEIC
            }
            text(0, 3) == "GIF" -> throw PhotoFormatException(MOVING)
            text(0, 2) == "BM" && b.size > 54 -> PhotoKind.BMP
            text(0, 4) in setOf("II*\u0000", "MM\u0000*") || text(0, 8) == "FUJIFILM" || text(0, 4) == "IIU\u0000" -> throw PhotoFormatException(RAW)
            else -> throw PhotoFormatException("Kova can't read this kind of photo")
        }
    }

    /** A guess until the photo was really compressed. */
    fun guess(info: PhotoInfo, settings: PhotoSettings): Long {
        val s = settings.normalized()
        if (s.mode == SizeMode.TARGET_SIZE) return min(info.sizeBytes, (s.targetMb * 950_000).toLong())
        val (w, h) = fit(info.width, info.height, s.longSide)
        val area = w.toDouble() * h / (info.width.toDouble() * info.height)
        if (s.mode == SizeMode.SAME) return (info.sizeBytes * 0.65 * area.pow(0.8)).toLong()
        return (info.sizeBytes * min(0.97, 0.45 * (s.quality / 80.0).pow(2.2)) * area.pow(0.8)).toLong()
    }

    private class Made(val data: ByteArray, val kind: PhotoKind, val width: Int, val height: Int, val note: String? = null)

    suspend fun compress(source: String, settings: PhotoSettings, onProgress: (Progress) -> Unit = {}): PhotoResult = guarded {
        val s = settings.normalized()
        onProgress(Progress(0.0))
        val dir = files.newWorkDir()
        var keep = false
        try {
            val original = engine.read(source)
            val info = info(original)
            val job = Work(source, original, info, s, dir)
            val made = if (s.mode == SizeMode.TARGET_SIZE) search(job, (s.targetMb * 1_000_000).toLong(), onProgress)
            else {
                if (s.mode == SizeMode.SAME) onProgress(Progress(0.0, note = "Finding the smallest size that looks the same"))
                job.make(if (s.mode == SizeMode.SAME) 95 else s.quality, s.longSide) { f, n -> onProgress(live(f, n)) }
            }
            check(made, dir)
            val path = "$dir/out.${made.kind.extension}"
            files.write(path, made.data)
            keep = true
            val size = made.data.size.toLong()
            onProgress(Progress(1.0, bytesSoFar = size, bytesExpected = size))
            PhotoResult(dir, path, size, made.width, made.height, made.kind, size > original.size * 0.98 && !(s.toJpeg && made.kind != info.kind), made.note, job.likeness)
        } finally { if (!keep) files.delete(dir) }
    }

    private fun live(fraction: Double, size: Long, note: String? = null) =
        Progress(fraction, bytesSoFar = size, bytesExpected = if (fraction > 0.02) (size / min(1.0, fraction / 0.8)).toLong() else null, note = note)

    /** Finds the best quality that stays under [limit]. Makes the photo smaller only when quality alone can't do it. */
    private suspend fun search(job: Work, limit: Long, onProgress: (Progress) -> Unit): Made {
        val full = max(job.info.width, job.info.height)
        var side = job.s.longSide.takeIf { it in 1 until full } ?: full
        var tries = 0; var last = 0
        suspend fun attempt(q: Int) = job.make(q, if (side == full) 0 else side) { f, n -> onProgress(live(f, n, if (tries > 0) "Finding the best quality under ${bytes(limit)}" else null)) }.also { tries++ }
        while (true) {
            var low = LOWEST; var high = 93; var best: Made? = null
            // Size grows about evenly on a logarithmic scale, so two results predict the next guess well.
            var guess = 75; var before: Pair<Int, Double>? = null
            while (low <= high) {
                val made = attempt(guess)
                val size = made.data.size.toLong(); last = max(made.width, made.height)
                if (size <= limit) { best = made; low = guess + 1 } else high = guess - 1
                if (size in (limit * 0.94).toLong()..limit || tries > 14 && best != null) break
                val now = guess to ln(size.toDouble())
                val slope = before?.takeIf { it.first != now.first }?.let { (now.second - it.second) / (now.first - it.first) }?.takeIf { it > 0.004 } ?: if (job.info.kind == PhotoKind.HEIC) 0.045 else 0.035
                before = now
                guess = (guess + (ln(limit * 0.98) - now.second) / slope).roundToInt()
                if (size > limit && guess < LOWEST - 12) break // hopeless at this size
                guess = guess.coerceIn(low, max(low, high))
            }
            best?.let { return it }
            side = (side * 0.75).toInt()
            // Some rare kinds always keep their size, and then a smaller one can't help.
            if (side < 200 || last > side / 0.75 + 2) throw CompressionException("Couldn't get this photo under ${bytes(limit)}. Try a higher limit.")
        }
    }

    private fun fit(w: Int, h: Int, longSide: Int): Pair<Int, Int> {
        val big = max(w, h)
        if (longSide == 0 || longSide >= big) return w to h
        fun part(x: Int) = max(2, (x.toDouble() * longSide / big / 2).roundToInt() * 2)
        return part(w) to part(h)
    }

    /** One photo, compressed as often as needed. Steps that don't depend on the quality are done once. */
    private inner class Work(val source: String, val original: ByteArray, val info: PhotoInfo, val s: PhotoSettings, val dir: String) {
        private var planes: Triple<Pair<Int, Int>, List<Plane8>, List<Component>>? = null
        private var tiles: String? = null
        private var tidy: ByteArray? = null
        private var clear: Boolean? = null
        /** What [study] found. */
        private var found: Strength? = null
        private var crf: Double? = null
        var likeness: Double? = null; private set

        private fun strength(quality: Int) = found ?: if (s.mode == SizeMode.SAME) Strength.fine(quality.toDouble()) else Strength(quality.toDouble())

        /** Finds the strongest setting whose result nobody could tell from the original, by trying it on pieces of this photo. */
        private suspend fun study(pieces: () -> Mosaic?) {
            if (s.mode != SizeMode.SAME || found != null) return
            val mosaic = pieces() ?: return
            val alike = Alike(mosaic.width, mosaic.height, pixels(mosaic.original()))
            val best = search(93.0, 70.0..99.0, 1.2, 0.5) { alike.rate(pixels(mosaic.encode(Strength.fine(it)))) }
            // Where rounding can't be hidden, the photo is only packed better.
            found = if (best == null) Strength.EXACT else Strength.fine(best.first)
            likeness = best?.second ?: 100.0
        }

        /** Raises the strength step by step from both sides. Answers with setting and score, or null when none is good enough. */
        private suspend fun search(start: Double, range: ClosedFloatingPointRange<Double>, perPoint: Double, step: Double, rate: suspend (Double) -> Score): Pair<Double, Double>? {
            var good: Pair<Double, Score>? = null; var bad: Pair<Double, Score>? = null; var at = start
            repeat(7) {
                coroutineContext.ensureActive()
                val r = rate(at)
                if (r.margin >= 0) good = at to r else bad = at to r
                if (r.margin in 0.0..0.35) return at to r.mean
                val g = good; val b = bad
                var next = if (g != null && b != null) g.first + (b.first - g.first) * g.second.margin / (g.second.margin - b.second.margin) else at - r.margin * perPoint
                next = (kotlin.math.round(next / step) * step).coerceIn(range)
                if (g != null && b != null) {
                    if (kotlin.math.abs(g.first - b.first) <= step * 1.01) return g.first to g.second.mean
                    if (next == g.first) next += if (b.first > g.first) step else -step
                    if (next == b.first) next += if (g.first > b.first) step else -step
                } else if (next == at) return g?.let { it.first to it.second.mean }
                at = next
            }
            return good?.let { it.first to it.second.mean }
        }

        /** The mean decides, but no piece may stand out. */
        private inner class Score(val mean: Double, low: Double) { val margin = min(mean - ALIKE, low - (ALIKE - 3)) }

        private inner class Alike(private val w: Int, private val h: Int, original: ByteArray) {
            private val side = Mosaic.SIDE
            private val spots = (0 until max(1, (h + side / 2) / side)).flatMap { y -> (0 until max(1, (w + side / 2) / side)).map { x -> x * side to y * side } }
            private fun size(p: Pair<Int, Int>) = (if (p.first + side * 3 / 2 > w) w - p.first else side) to (if (p.second + side * 3 / 2 > h) h - p.second else side)
            private val looks = spots.map { p -> val (a, b) = size(p); Look(original, 3 * (p.second * w + p.first), 3 * w, a, b) }
            suspend fun rate(result: ByteArray): Score = coroutineScope {
                val all = looks.mapIndexed { i, l -> async(Dispatchers.Default) { l.score(result, 3 * (spots[i].second * w + spots[i].first), 3 * w) } }.awaitAll()
                Score(all.average(), all.min())
            }
        }

        private suspend fun pixels(jpeg: ByteArray): ByteArray {
            files.write("$dir/try.jpg", jpeg)
            return raw("$dir/try.jpg", listOf(Tokens.INPUT), null).also { files.delete("$dir/try.jpg") }
        }

        private suspend fun raw(from: String, input: List<String>, filter: String?): ByteArray {
            val out = "$dir/try.rgb"
            val chain = listOfNotNull(filter, "scale=flags=lanczos+accurate_rnd+full_chroma_int+full_chroma_inp").joinToString(",")
            val r = engine.run(from, listOf("-hide_banner", "-nostdin", "-y") + input + listOf("-vf", chain, "-fps_mode", "passthrough", "-pix_fmt", "rgb24", "-f", "rawvideo", out), dir, PATIENCE) {}
            if (r.exitCode != 0) throw CompressionException(Compressor.explain(r.log), r.log)
            return files.read(out).also { files.delete(out) }
        }

        private suspend fun studyHeic() {
            val photo = HeifPhoto(original)
            if (s.mode != SizeMode.SAME || crf != null) return
            val stream = tileStream(photo)
            // A few tiles from all over, or the middle of a photo that is in one piece.
            val most = 6; val n = photo.tileCount
            val some = if (n <= most) (0 until n).toList() else (0 until most).map { ((it + 0.5) * n / most).toInt() }
            val w = min(photo.tileWidth, 1536) / 2 * 2; val h = min(photo.tileHeight, 1024) / 2 * 2
            val cut = "select='${some.joinToString("+") { "eq(n,$it)" }}',crop=$w:$h"
            fun parts(all: ByteArray): List<ByteArray> = (0 until all.size / (3 * w * h)).map { all.copyOfRange(it * 3 * w * h, (it + 1) * 3 * w * h) }
            val alike = parts(raw(stream, listOf("-f", "hevc", Tokens.INPUT), cut)).map { Alike(w, h, it) }
            if (alike.isEmpty()) return
            val best = search(17.0, 6.0..32.0, -0.8, 0.5) { x ->
                val out = "$dir/try.hevc"
                val r = engine.run(stream, listOf("-hide_banner", "-nostdin", "-y", "-f", "hevc", Tokens.INPUT, "-vf", cut, "-fps_mode", "passthrough") + heicArgs(x) + out, dir, PATIENCE) {}
                if (r.exitCode != 0) throw CompressionException(Compressor.explain(r.log), r.log)
                val made = parts(raw(out, listOf("-f", "hevc", Tokens.INPUT), null)); files.delete(out)
                val scores = alike.indices.map { alike[it].rate(made[it]) }
                Score(scores.map { it.mean }.average(), scores.minOf { it.mean })
            }
            crf = best?.first ?: 6.0
            likeness = best?.second
        }

        private fun heicArgs(crf: Double) = listOf("-c:v", "libx265", "-preset", "slow", "-crf", Planner.num(crf), "-x265-params", "log-level=error:keyint=250:min-keyint=1:scenecut=0:bframes=0:ref=1:rc-lookahead=0:cutree=0:psy-rd=0:psy-rdoq=0:aq-mode=2:aq-strength=1.0:cbqpoffs=-5:crqpoffs=-5",
            // Every tile is a picture of its own. Saying so with keyint=1 would select a studio profile that phones may refuse.
            "-force_key_frames", "expr:1", "-forced-idr", "1", "-flush_packets", "1", "-f", "rawvideo")

        private fun tileStream(photo: HeifPhoto) = tiles ?: "$dir/tiles.hevc".also { files.write(it, photo.stream()); tiles = it }

        suspend fun make(quality: Int, longSide: Int, onProgress: (Double, Long) -> Unit): Made {
            coroutineContext.ensureActive()
            return when (info.kind) {
                PhotoKind.JPEG -> jpeg(quality, longSide, onProgress)
                PhotoKind.HEIC -> heic(quality, longSide, onProgress)
                else -> other(quality, longSide, onProgress)
            }
        }

        private suspend fun jpeg(quality: Int, longSide: Int, onProgress: (Double, Long) -> Unit): Made {
            val photo = JpegPhoto(original)
            val (w, h) = fit(photo.width, photo.height, longSide)
            if (w == photo.width && h == photo.height || !photo.ordinary) {
                study { JpegPhoto(original).mosaic().takeIf { photo.ordinary } }
                return Made(photo.squeeze(strength(quality), s.keepMetadata, onProgress), PhotoKind.JPEG, info.width, info.height)
            }
            val c = photo.components
            val shape = if (c.size == 1) "gray" else when (listOf(c[0].h, c[0].v, c[1].h, c[1].v, c[2].h, c[2].v)) {
                listOf(2, 2, 1, 1, 1, 1) -> "yuv420p"; listOf(2, 1, 1, 1, 1, 1) -> "yuv422p"; else -> "yuv444p"
            }
            val p = decode(source, listOf("-noautorotate", Tokens.INPUT), "", w, h, shape)
            study { JpegPhoto.mosaic(p, layout(shape, c)) }
            return Made(photo.replace(p, layout(shape, c), strength(quality), s.keepMetadata, onProgress), PhotoKind.JPEG, if (info.width == photo.width) w else h, if (info.width == photo.width) h else w)
        }

        private suspend fun heic(quality: Int, longSide: Int, onProgress: (Double, Long) -> Unit): Made {
            val photo = HeifPhoto(original)
            if (photo.bits > 10) throw PhotoFormatException("Photos with 12 bits per colour aren't supported yet")
            val stream = tileStream(photo)
            val (w, h) = if (photo.windowed) photo.storedWidth to photo.storedHeight else fit(photo.storedWidth, photo.storedHeight, if (longSide == 0) 0 else max(longSide, photo.smallestSide))
            val smaller = w != photo.storedWidth || h != photo.storedHeight
            val hdr = photo.colors?.getOrNull(1) in setOf(16, 18)
            val join = "tile=${photo.columns}x${photo.rows},crop=${photo.storedWidth}:${photo.storedHeight}:0:0"
            fun upright(a: Int, b: Int) = if (photo.turns % 2 == 0) a to b else b to a
            if (s.toJpeg && !hdr && !photo.mirrored && !photo.windowed && !photo.seeThrough && !(s.keepMetadata && (photo.exif?.tiff?.size ?: 0) > 65_000)) {
                val turn = intArrayOf(1, 8, 3, 6)[photo.turns]
                val exif = photo.exif?.let { Exif(it.tiff.copyOf()) }
                // Without a place to note the turn, the picture itself is turned.
                val fixed = exif != null && exif.orientation == null && turn != 1
                exif?.takeIf { it.orientation != null }?.orientation = turn
                val matrix = when (photo.colors?.getOrNull(2)) { 1 -> "bt709"; 9 -> "bt2020nc"; 5, 6 -> "smpte170m"; else -> null }
                val p = decode(stream, listOf("-f", "hevc", Tokens.INPUT), listOfNotNull(join, matrix?.let { "setparams=colorspace=$it" }).joinToString(","), w, h, "yuv420p")
                study { JpegPhoto.mosaic(p, layout("yuv420p", null)) }
                val (q, a) = if (fixed) p.map { turned(it, photo.turns) } to upright(w, h) else p to (w to h)
                val tiff = if (!s.keepMetadata) null else exif?.also { if (smaller || fixed) it.resized(a.first, a.second) }?.tiff
                val notes = JpegPhoto.notes(tiff ?: if (turn != 1) Exif.upright(turn).tiff else null, photo.xmp.takeIf { s.keepMetadata }, photo.icc, emptyList())
                val data = JpegPhoto.encode(q, layout("yuv420p", null), strength(quality), onProgress).write(notes) { f, n -> onProgress(0.8 + 0.2 * f, n.toLong()) }
                val o = upright(w, h)
                return Made(data, PhotoKind.JPEG, o.first, o.second)
            }
            val (tw, th) = if (smaller) photo.tileFor(w, h) else photo.tileWidth to photo.tileHeight
            studyHeic()
            val filter = if (!smaller) emptyList() else listOf("-vf", if (photo.tileCount == 1) "scale=$w:$h:flags=lanczos" else
                "$join,scale=$w:$h:flags=lanczos,pad=${tw * photo.columns}:${th * photo.rows}:0:0,fillborders=right=${tw * photo.columns - w}:bottom=${th * photo.rows - h}:mode=smear,untile=${photo.columns}x${photo.rows}")
            val out = "$dir/new.hevc"
            val args = listOf("-hide_banner", "-nostdin", "-y", "-nostats", "-progress", "pipe:1", "-stats_period", "0.1", "-f", "hevc", Tokens.INPUT) + filter +
                heicArgs(this.crf ?: crf(quality)) + out
            var frame = 0
            val r = engine.run(stream, args, dir, PATIENCE) { l ->
                if (l.startsWith("frame=")) frame = l.substringAfter('=').trim().toIntOrNull() ?: frame
                if (l.startsWith("total_size=")) l.substringAfter('=').trim().toLongOrNull()?.let { onProgress(0.8 * min(1.0, frame.toDouble() / photo.tileCount), it) }
            }
            if (r.exitCode != 0) throw CompressionException(Compressor.explain(r.log), r.log)
            val data = photo.rebuild(files.read(out), if (smaller) w to h else null, s.keepMetadata)
            files.delete(out)
            val o = if (photo.windowed) info.width to info.height else upright(w, h)
            return Made(data, PhotoKind.HEIC, o.first, o.second, if (s.toJpeg) "This one stays HEIC, because JPEG can't hold everything that is in it." else null)
        }

        /** PNG, WebP and BMP. Becomes a JPEG where that is smaller and nothing is see-through. */
        private suspend fun other(quality: Int, longSide: Int, onProgress: (Double, Long) -> Unit): Made {
            val png = if (info.kind == PhotoKind.PNG) PngFile(original) else null
            val webp = if (info.kind == PhotoKind.WEBP) WebpFile(original) else null
            val exif = (png?.exif ?: webp?.exif)?.let(::Exif)
            val turned = webp != null && (exif?.orientation ?: 1) > 4
            val stored = if (turned) info.height to info.width else info.width to info.height
            val (w, h) = fit(stored.first, stored.second, longSide)
            val shown = if (turned) h to w else w to h
            val seeThrough = clear ?: ((png?.mayBeClear ?: webp?.mayBeClear ?: false) && hasClearPixels()).also { clear = it }

            suspend fun exact() = if (png == null || s.toJpeg && !seeThrough) null else (if (longSide == 0) tidy else null) ?: run {
                val out = "$dir/new.png"
                val r = engine.run(source, listOf("-hide_banner", "-nostdin", "-y", "-noautorotate", Tokens.INPUT) + (if (w != stored.first || h != stored.second) listOf("-vf", (if (png.palette) "format=rgba," else "") + "scale=$w:$h:flags=lanczos") else emptyList()) +
                    listOf("-frames:v", "1", "-c:v", "png", "-compression_level", "9", "-pred", "mixed", out), dir, PATIENCE) {}
                val data = if (r.exitCode == 0) png.with(PngFile(files.read(out)), s.keepMetadata) else null
                files.delete(out)
                if (longSide == 0) tidy = data
                data
            }
            if (seeThrough) return exact()?.let { Made(it, info.kind, shown.first, shown.second) } ?: Made(original, info.kind, info.width, info.height)

            val shape = if (quality >= 75 && png != null) "yuv444p" else "yuv420p"
            val p = decode(source, listOf("-noautorotate", Tokens.INPUT), "", w, h, shape)
            study { JpegPhoto.mosaic(p, layout(shape, null)) }
            val texts = png?.texts(files::inflate).orEmpty()
            val xmp = texts.firstOrNull { it.first == "XML:com.adobe.xmp" }?.second ?: webp?.chunks?.get("XMP ")
            if (w != stored.first) exif?.resized(w, h)
            val notes = JpegPhoto.notes(if (s.keepMetadata) exif?.tiff else exif?.orientation?.takeIf { it > 1 }?.let { Exif.upright(it).tiff }, xmp.takeIf { s.keepMetadata },
                png?.icc(files::inflate) ?: webp?.chunks?.get("ICCP"), if (s.keepMetadata) texts.filter { it.first != "XML:com.adobe.xmp" }.map { "${it.first}: ${it.second.decodeToString()}" } else emptyList())
            val data = JpegPhoto.encode(p, layout(shape, null), strength(quality), onProgress).write(notes) { f, n -> onProgress(0.8 + 0.2 * f, n.toLong()) }
            // Drawings with few colours are smaller as PNG, and sharper too.
            val exact = if (data.size > original.size * 0.4) exact() else null
            if (exact != null && exact.size <= data.size) return Made(exact, PhotoKind.PNG, shown.first, shown.second)
            return Made(data, PhotoKind.JPEG, shown.first, shown.second, if (s.toJpeg) null else "Saved as JPEG, because that is smaller than ${info.kind.label} for this picture.")
        }

        private suspend fun hasClearPixels(): Boolean {
            val out = "$dir/alpha.raw"
            val r = engine.run(source, listOf("-hide_banner", "-nostdin", "-y", "-noautorotate", Tokens.INPUT, "-vf", "format=yuva444p,alphaextract,format=gray", "-frames:v", "1", "-f", "rawvideo", out), dir, PATIENCE) {}
            if (r.exitCode != 0) throw CompressionException(Compressor.explain(r.log), r.log)
            return files.read(out).also { files.delete(out) }.any { (it.toInt() and 255) < 254 }
        }

        /** Plain samples in the full range that JPEG uses. */
        private suspend fun decode(from: String, input: List<String>, filter: String, w: Int, h: Int, shape: String): List<Plane8> {
            planes?.takeIf { it.first == w to h && it.third.size == if (shape == "gray") 1 else 3 }?.let { return it.second }
            val out = "$dir/picture.raw"
            val scale = "scale=$w:$h:flags=lanczos+accurate_rnd+full_chroma_int:out_range=pc:out_color_matrix=smpte170m:out_chroma_loc=center,format=$shape"
            val r = engine.run(from, listOf("-hide_banner", "-nostdin", "-y") + input + listOf("-vf", if (filter.isEmpty()) scale else "$filter,$scale", "-frames:v", "1", "-f", "rawvideo", out), dir, PATIENCE) {}
            if (r.exitCode != 0) throw CompressionException(Compressor.explain(r.log), r.log)
            val data = files.read(out); files.delete(out)
            val cw = if (shape == "yuv444p") w else (w + 1) / 2; val ch = if (shape == "yuv420p") (h + 1) / 2 else h
            val list = if (shape == "gray") listOf(Plane8(data, 0, w, h)) else listOf(Plane8(data, 0, w, h), Plane8(data, w * h, cw, ch), Plane8(data, w * h + cw * ch, cw, ch))
            if (data.size < list.last().let { it.at + it.width * it.height }) throw PhotoFormatException("This photo is damaged or incomplete")
            planes = Triple(w to h, list, layout(shape, null))
            return list
        }
    }

    private fun layout(shape: String, like: List<Component>?): List<Component> {
        val ids = like?.map { it.id } ?: listOf(1, 2, 3)
        return if (shape == "gray") listOf(Component(ids[0], 1, 1, 0)) else listOf(Component(ids[0], if (shape == "yuv444p") 1 else 2, if (shape == "yuv420p") 2 else 1, 0), Component(ids[1], 1, 1, 1), Component(ids[2], 1, 1, 1))
    }

    private fun turned(p: Plane8, turns: Int): Plane8 {
        val w = p.width; val h = p.height
        val out = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) out[when (turns) { 1 -> (w - 1 - x) * h + y; 2 -> (h - 1 - y) * w + w - 1 - x; else -> x * h + h - 1 - y }] = p.data[p.at + y * w + x]
        return if (turns == 2) Plane8(out, 0, w, h) else Plane8(out, 0, h, w)
    }

    /** Opens the finished photo with a second decoder before anyone relies on it. */
    private suspend fun check(made: Made, dir: String) {
        val heic = if (made.kind == PhotoKind.HEIC) HeifPhoto(made.data) else null
        val path = "$dir/check"
        files.write(path, heic?.stream() ?: made.data)
        var frames = 0
        val r = engine.run(path, listOf("-hide_banner", "-nostdin", "-nostats", "-progress", "pipe:1") + listOf("-f", when (made.kind) { PhotoKind.HEIC -> "hevc"; PhotoKind.PNG -> "png_pipe"; PhotoKind.WEBP -> "webp_pipe"; PhotoKind.BMP -> "bmp_pipe"; else -> "jpeg_pipe" }) + listOf(Tokens.INPUT, "-f", "null", "-"), dir, PATIENCE) { l -> if (l.startsWith("frame=")) frames = l.substringAfter('=').trim().toIntOrNull() ?: frames }
        files.delete(path)
        if (r.exitCode != 0 || frames != (heic?.tileCount ?: 1)) throw CompressionException("Compression failed", "Check of the result: $frames pictures\n${r.log}")
    }

    /** An upright picture for the screen, at most [maxSide] pixels long. */
    suspend fun picture(source: String, maxSide: Int): ByteArray = guarded {
        val b = engine.read(source)
        val dir = files.newWorkDir()
        try {
            val scale = "scale=w='min(iw,$maxSide)':h='min(ih,$maxSide)':force_original_aspect_ratio=decrease:flags=lanczos"
            val end = listOf("-frames:v", "1", "-c:v", "mjpeg", "-pix_fmt", "yuvj444p", "-q:v", "2", "-f", "image2", "-update", "1", "$dir/view.jpg")
            val head = listOf("-hide_banner", "-nostdin", "-y")
            val r = if (kind(b) == PhotoKind.HEIC) {
                val p = HeifPhoto(b)
                files.write("$dir/tiles.hevc", p.stream())
                val turn = listOf(null, "transpose=cclock", "hflip,vflip", "transpose=clock")[p.turns]
                engine.run("$dir/tiles.hevc", head + listOf("-f", "hevc", Tokens.INPUT, "-vf", listOfNotNull("tile=${p.columns}x${p.rows}", "crop=${p.storedWidth}:${p.storedHeight}:0:0", scale, turn).joinToString(",")) + end, dir, PATIENCE) {}
            } else engine.run(source, head + listOf(Tokens.INPUT, "-vf", scale) + end, dir, PATIENCE) {}
            if (r.exitCode != 0) throw CompressionException("Can't read this photo", r.log)
            files.read("$dir/view.jpg")
        } finally { files.delete(dir) }
    }

    /** Runs away from the screen's thread, and puts what went wrong in words. */
    private suspend fun <T> guarded(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        try { block() } catch (e: PhotoFormatException) { throw CompressionException(e.message!!) }
        catch (e: OutOfMemoryError) { throw CompressionException("This photo is too large for this device's memory") }
    }

    private companion object {
        const val LOWEST = 45
        /** The score at which people can no longer tell two pictures apart, not even when they flicker back and forth. */
        const val ALIKE = 90.0
        const val MOVING = "This is an animation. Kova compresses still photos."
        const val RAW = "This is a RAW or TIFF file from a camera, meant for editing. Kova leaves those alone."
        /** H.265 setting that looks like a JPEG of the same [quality]. */
        fun crf(quality: Int) = (25 - 0.4 * (quality - 80)).coerceAtMost(39.0)
    }
}
