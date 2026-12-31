package app.kova.core

import kotlinx.coroutines.CancellationException
import kotlin.math.max
import kotlin.math.pow

data class RunResult(val exitCode: Int, val log: String)

/** Runs the ffmpeg program. Each platform has its own way to start it and to open the source. */
interface Engine {
    /** The whole file, for photos. */
    suspend fun read(source: String): ByteArray
    suspend fun open(source: String): Reader

    val hardware: Hardware

    /**
     * Replaces [Tokens.INPUT], runs in [workDir], and reports each stdout line.
     * Cancelling the coroutine must stop ffmpeg. [stallSeconds] ends a run that prints nothing for that long.
     */
    suspend fun run(source: String, args: List<String>, workDir: String, stallSeconds: Int, onLine: (String) -> Unit): RunResult
}

interface Files {
    /** Creates an empty private directory for one job. */
    fun newWorkDir(): String
    fun list(dir: String): List<String>
    fun size(path: String): Long
    fun read(path: String): ByteArray
    fun write(path: String, bytes: ByteArray)
    fun open(path: String): Reader
    /** Writes [target] from parts of [source] and new bytes. */
    fun assemble(target: String, source: String, pieces: List<Piece>)
    fun rename(from: String, to: String)
    /** Unpacks zlib data, or returns null when it is damaged. */
    fun inflate(bytes: ByteArray): ByteArray?
    fun delete(path: String)
    fun freeBytes(dir: String): Long
}

data class Progress(
    val fraction: Double, val speed: Double = 0.0, val etaSeconds: Double? = null,
    /** What has been written to the new file by now. */
    val bytesSoFar: Long = 0,
    /** The first estimate, replaced bit by bit with what was really written. */
    val bytesExpected: Long? = null,
    val note: String? = null,
)

data class Compressed(
    val workDir: String,
    val files: List<String>,
    val bytes: Long,
    val plan: Plan,
    /** True when the result isn't smaller, so the original is the better file. */
    val pointless: Boolean,
    /** The original has a hole where the place would be. */
    val placeBlanked: Boolean = false,
    /** Set when the original is damaged and nothing could be read after this second. */
    val endsAt: Double? = null,
    /** How alike the original and this look, out of 100, where that was measured. */
    val likeness: Double? = null,
)

/** The caller owns [workDir], which holds [video], and must delete it. */
class Sample(val before: ByteArray, val after: ByteArray, val estimatedBytes: Long, val workDir: String, val video: String, val match: Match)

/** @param patience seconds that software may take before the chip gets a chance, for tests */
class Compressor(private val engine: Engine, private val files: Files, private val patience: Double? = null) {
    val hardware get() = engine.hardware
    private val planner = Planner(engine.hardware)

    suspend fun probe(source: String, sizeBytes: Long): MediaInfo = inWorkDir { dir ->
        // Exits with an error by design, because no output was asked for.
        val r = engine.run(source, Probe.args(), dir, 90) {}
        if (r.exitCode == STALLED) throw CompressionException("This video took too long to open. Add it again to retry.", r.log)
        val info = Probe.parse(r.log, sizeBytes)
        if (info.hdrTransfer != "smpte2084") info
        else info.copy(hdr10Plus = Probe.hasHdr10Plus(engine.run(source, Probe.frameArgs(info.videoIndex), dir, 60) {}.log))
    }

    fun resolve(info: MediaInfo, settings: Settings) = planner.resolve(info, settings)

    /** The last few answers, because comparing and then compressing asks the same question twice. */
    private val learned = mutableMapOf<List<Any>, Planner.Finding?>()

    /** Null means there is nothing to learn or the trial failed. The usual settings work without it. */
    private suspend fun learn(source: String, info: MediaInfo, settings: Settings, edit: Edit, onProgress: (Progress) -> Unit = {}): Planner.Finding? {
        val key = listOf(source, settings, edit)
        if (key in learned) return learned[key]
        val quick = planner.quickTrial(info, settings, edit)
        if (quick != null) {
            onProgress(Progress(0.0, note = "Trying a few seconds first to find what suits this video"))
            return remember(key, inWorkDir { quickLook(source, quick, it) })
        }
        val trial = planner.trial(info, settings, edit) ?: return null
        onProgress(Progress(0.0, note = if (trial.sameLook) "Testing short pieces to see how small this video can get without looking different" else "Trying a few seconds first to find what suits this video"))
        val answer = inWorkDir { dir ->
            if (trial.sameLook) sameLook(source, trial, dir) else {
                val clock = clock(); val start = clock()
                val soft = engine.run(source, trial.software(), dir, 60) {}
                val seconds = clock() - start
                if (soft.exitCode != 0 || engine.run(source, trial.chip(), dir, 30) {}.exitCode == STALLED) null
                else planner.conclude(trial, engine.run(source, trial.compare(), dir, 60) {}.log, sizeOf(dir, trial.chipFile), seconds)
            }
        }
        return remember(key, answer)
    }

    private fun remember(key: List<Any>, answer: Planner.Finding?): Planner.Finding? {
        if (learned.size > 20) learned.clear()
        learned[key] = answer
        return answer
    }

    /** Which encoder makes this video smallest, whether the chip can read it, and whether the chip should write it too. */
    private suspend fun quickLook(source: String, trial: Planner.QuickTrial, dir: String): Planner.Finding? {
        val clock = clock()
        suspend fun time(args: List<String>, patience: Int): Double? { val start = clock(); return if (engine.run(source, args, dir, patience) {}.exitCode == 0) clock() - start else null }
        val yardTime = time(trial.yardstick(), 60) ?: return null
        val yard = sizeOf(dir, Planner.YARD_FILE)
        if (yard == 0L) return null
        var reads = false
        if (trial.reader != null) {
            fun written() = files.list(dir).first { it.endsWith(Planner.YARD_FILE) }.let(files::read)
            val before = written()
            val t = time(trial.yardstick(trial.reader), 15)
            // Starting the chip takes a moment for every piece, but only once for the whole video.
            // The encoder makes the same file from the same pictures, so a single wrong pixel would show here.
            reads = t != null && (patience != null || t <= yardTime * 1.05 + trial.pieces * 0.1) && written().contentEquals(before)
        }
        class Look(val codec: VideoCodec, val pace: Planner.Pace, val time: Double, val crf: Double, val size: Long, /** Before the strength was raised to stay small. */ val raw: Long)
        suspend fun look(c: VideoCodec, pace: Planner.Pace = Planner.Pace.USUAL): Look? {
            val t = time(trial.software(c, trial.reader.takeIf { reads }, pace), 60) ?: return null
            val raw = sizeOf(dir, trial.file(c)).takeIf { it > 0 } ?: return null
            val (crf, size) = trial.fit(c, pace, raw, yard)
            return Look(c, pace, t, crf, size, raw)
        }
        var best: Look? = null
        for (c in trial.codecs) {
            var l = look(c) ?: continue
            if (c == VideoCodec.AV1) {
                if (trial.slow(l.time)) look(c, Planner.Pace.SWIFT)?.let { l = it }
                else if (trial.roomForCare(l.time)) look(c, Planner.Pace.CAREFUL)?.let { l = it }
                best = l
                // Nothing else gets this small. The others are only for devices that can't keep up.
                if (l.pace == Planner.Pace.CAREFUL || !trial.slow(l.time)) break
            } else if (best.let { it == null || trial.better(it.raw, it.time, l.raw, l.time) || trial.slow(it.time) && !trial.slow(l.time) && it.codec == VideoCodec.AV1 }) best = l
        }
        val found = best ?: return null
        val soft = trial.software(found.codec, found.size, reads, found.crf, found.pace)
        if (trial.chip == null || patience == null && !trial.hopeless(found.time)) return soft
        val asked = (trial.kbps(found.raw) * 1.2).toInt().coerceAtLeast(Planner.MIN_VIDEO_KBPS)
        if (engine.run(source, trial.chip(asked), dir, 20) {}.exitCode == STALLED) return soft
        return trial.conclude(soft, yard, asked, sizeOf(dir, trial.chipFile), engine.run(source, trial.compare(found.codec), dir, 60) {}.log)
    }

    private fun sizeOf(dir: String, name: String) = files.list(dir).firstOrNull { it.endsWith(name) }?.let { files.size(it) } ?: 0

    /** One setting that was tried. [excess] above 0 means that the difference could be seen. */
    private class Try(val dial: Double, val excess: Double, val kbps: Int, val score: Double)

    /** Finds the strongest compression that still looks like the original. */
    private suspend fun sameLook(source: String, trial: Planner.Trial, dir: String): Planner.Finding? {
        suspend fun rate(file: String?): Planner.Rating? {
            val r = engine.run(source, trial.rate(file), dir, 180) {}
            val path = files.list(dir).firstOrNull { it.endsWith(Planner.RATING_FILE) } ?: return null
            return (if (r.exitCode == 0) trial.rating(files.read(path).decodeToString()) else null).also { files.delete(path) }
        }
        fun kbps(name: String) = (sizeOf(dir, name) * 8 / 1000 / max(0.1, trial.seconds)).toInt()
        val original = rate(null) ?: return null

        /** Two results predict the next one, as strength and score are close to a straight line here. */
        suspend fun search(start: Double, range: ClosedFloatingPointRange<Double>, perPoint: Double, step: Double, tries: Int, attempt: suspend (Double) -> Try?): Try? {
            val all = mutableListOf<Try>()
            var at = start
            repeat(tries) {
                val t = attempt(at) ?: return@repeat
                all += t
                // Even gentler settings would only make it larger than it already was.
                if (t.excess > 0 && trial.sourceKbps > 0 && t.kbps > trial.sourceKbps * 1.3) return all.filter { it.excess <= 0 }.minByOrNull { it.kbps } ?: t
                if (t.excess in -0.6..0.0) return t
                val other = all.dropLast(1).minByOrNull { kotlin.math.abs(it.excess) }
                val slope = other?.let { (t.dial - it.dial) / (t.excess - it.excess) }?.takeIf { it * perPoint > 0 && kotlin.math.abs(it / perPoint) in 0.2..4.0 } ?: perPoint
                val low = if (perPoint > 0) all.filter { it.excess <= 0 }.maxOfOrNull { it.dial } else all.filter { it.excess > 0 }.maxOfOrNull { it.dial }
                val high = if (perPoint > 0) all.filter { it.excess > 0 }.minOfOrNull { it.dial } else all.filter { it.excess <= 0 }.minOfOrNull { it.dial }
                // Aims a little to the safe side.
                var next = t.dial - (t.excess + 0.25) * slope
                if (low != null && next <= low || high != null && next >= high) next = if (low != null && high != null) (low + high) / 2 else next
                next = (kotlin.math.round(next / step) * step).coerceIn(range)
                if (all.any { kotlin.math.abs(it.dial - next) < step / 2 }) return all.filter { it.excess <= 0 }.minByOrNull { it.kbps } ?: t
                at = next
            }
            return all.filter { it.excess <= 0 }.minByOrNull { it.kbps } ?: all.minByOrNull { it.excess }
        }

        val clock = clock()
        var seconds = 0.0
        suspend fun attempt(crf: Double): Try? {
            val began = clock()
            if (engine.run(source, trial.software(crf), dir, 180) {}.exitCode != 0) return null
            seconds = clock() - began
            return rate(Planner.SOFT_FILE)?.let { Try(crf, it.excess(original), kbps(Planner.SOFT_FILE), 100 - (original.mean - it.mean).coerceAtLeast(0.0)) }
        }
        val soft = search(trial.dial.start, trial.dial.range, trial.dial.perPoint, 0.5, 4, ::attempt) ?: return null
        // Whatever the search says, it has to come out below what an ordinary compressor makes at full size. That one looks worse at it.
        val limit = if (engine.run(source, trial.yardstick(), dir, 120) {}.exitCode == 0) (kbps(Planner.YARD_FILE) * Planner.SAME_BELOW_YARD).toInt() else 0
        var picked = soft
        if (limit in 1 until soft.kbps) {
            val dial = kotlin.math.ceil(soft.dial + kotlin.math.log2(soft.kbps.toDouble() / limit) * trial.dial.halves)
            // The look comes first. Where that much can be seen, half the way has to do.
            for (d in listOf(dial, soft.dial + (dial - soft.dial) * 0.6)) {
                val t = attempt(d.coerceAtMost(trial.dial.range.endInclusive)) ?: continue
                if (t.excess <= Planner.SAME_SLACK) { picked = t; break }
            }
        }
        val software = Planner.Finding(crf = picked.dial, kbps = picked.kbps, likeness = picked.score)
        // Short videos are done in a moment either way, and software makes the smaller file.
        if (!trial.chipPossible || trial.outputSeconds / max(0.1, trial.seconds) * seconds <= (patience ?: trial.patience)) return software
        val chip = search(kotlin.math.log2(soft.kbps * 1.4), kotlin.math.log2(soft.kbps * 0.7)..kotlin.math.log2(soft.kbps * 5.0), -0.35, 0.05, 3) { power ->
            if (engine.run(source, trial.chip(2.0.pow(power).toInt()), dir, 30) {}.exitCode == STALLED || sizeOf(dir, trial.chipFile) == 0L) return@search null
            rate(trial.chipFile)?.let { Try(power, it.excess(original), kbps(trial.chipFile), 100 - (original.mean - it.mean).coerceAtLeast(0.0)) }
        }
        // The chip is only worth its speed when it can hold the look and still save something.
        return if (chip == null || chip.excess > 0 || limit > 0 && chip.kbps > limit * 1.1 || trial.sourceKbps > 0 && chip.kbps > trial.sourceKbps * 0.85) software
        else software.copy(chipKbps = 2.0.pow(chip.dial).toInt(), useChip = true, likeness = chip.score)
    }

    fun plan(info: MediaInfo, settings: Settings, edit: Edit) = planner.plan(info, settings, edit)

    suspend fun frame(source: String, info: MediaInfo, at: Double, maxSide: Int): ByteArray = inWorkDir { dir ->
        grab(source, planner.frame(info, at, maxSide), dir, "frame.jpg")
    }

    /**
     * Compresses [source]. The caller owns the returned work directory and must delete it.
     * Falls back to software when the video chip fails, and retries when the size limit is missed.
     */
    suspend fun compress(source: String, info: MediaInfo, settings: Settings, edit: Edit = Edit(), onProgress: (Progress) -> Unit = {}): Compressed {
        var picture = info
        var scale = 1.0
        var attempt = 0
        var note: String? = null
        var placeBlanked = false
        var endsAt: Double? = null
        var copySound = true
        onProgress(Progress(0.0))
        val finding = learn(source, info, settings, edit, onProgress)
        val changed = !edit.isEmpty || settings.normalized().changesContent()
        // The samples came out no smaller than the original, so the whole won't be either.
        if (settings.mode == SizeMode.SAME && !changed && settings.shortSide == 0 && settings.maxFps == 0 && finding?.kbps != null && !finding.useChip && finding.kbps * SAMPLE_BIAS > info.videoKbps && info.videoKbps > 0)
            return Compressed(files.newWorkDir(), emptyList(), info.sizeBytes, planner.plan(info, settings, edit, finding = finding), pointless = true)
        var hardware = finding?.useChip ?: true
        var reader = finding?.reader
        val measured = settings.mode != SizeMode.TARGET_SIZE && settings.mode != SizeMode.BITRATE
        while (true) {
            attempt++
            val plan = planner.plan(picture, settings, edit, allowHardware = hardware, rateScale = scale, finding = finding, copySound = copySound, decoder = reader)
            val dir = files.newWorkDir()
            var keep = false
            try {
                // faststart rewrites in place, so one copy plus a margin is enough.
                val needed = (if (measured) plan.estimatedBytes * 2 else plan.estimatedBytes) + 50_000_000
                if (files.freeBytes(dir) < needed) throw CompressionException("Not enough free space. This video needs about ${bytes(needed)}.")

                var pictures = 0
                val failure = runPasses(source, plan, dir, note, onProgress) { pictures = it }
                val outputs = files.list(dir).filter { it.substringAfterLast('/').substringAfterLast('\\').startsWith("out") }.sorted()
                if (failure == null && plan.copyNotes) placeBlanked = copyNotes(source, outputs, plan)
                var broken = failure ?: verify(outputs, plan)
                if (broken == null && reader != null && pictures < picturesIn(source, info, dir) * 0.99 - 2) broken = RunResult(-1, "The chip lost pictures while reading")
                if (broken != null && reader != null) {
                    // Software reads anything the chip trips over. What writes the file stays the same.
                    reader = null
                    note = "The video chip couldn't read all of this one. Using software."
                    continue
                }
                if (broken != null && failure == null && !plan.usesHardware && outputs.isNotEmpty()) {
                    // A cut-off download still says how long it once was. Keeping all that is left of it is a success.
                    val left = readableSeconds(source, info, dir)
                    if (left < info.durationSec - 0.5) {
                        val rest = runCatching { planner.plan(info.copy(durationSec = left), settings, edit).outputSeconds }.getOrNull()
                        if (rest != null && verify(outputs, plan.copy(outputSeconds = rest)) == null) { broken = null; endsAt = left }
                    }
                }
                if (broken != null) {
                    if (plan.usesHardware) {
                        hardware = false
                        note = "The video chip couldn't handle this one. Using software."
                        continue
                    }
                    if (settings.mode == SizeMode.SAME && copySound && plan.audioTracks.isNotEmpty()) {
                        // Rarely, sound from an odd source doesn't fit into the new file as it is.
                        copySound = false
                        continue
                    }
                    if (plan.hdr == DOLBY) {
                        // The encoders are strict about Dolby's data. The HDR picture underneath is fine without it.
                        picture = info.copy(dolbyProfile = null)
                        note = "Dolby Vision data couldn't be copied. Keeping plain HDR."
                        continue
                    }
                    throw CompressionException(explain(broken.log), broken.log)
                }

                if (settings.mode == SizeMode.SAME && plan.usesHardware && !changed && outputs.sumOf { files.size(it) } > info.sizeBytes * 0.9) {
                    hardware = false
                    note = "The video chip couldn't make this much smaller. Using software."
                    continue
                }

                val largest = outputs.maxOf { files.size(it) }
                if (plan.limitBytes != null && largest > plan.limitBytes) {
                    if (attempt >= 4) throw CompressionException("Couldn't get this video under ${bytes(plan.limitBytes)}. Try a higher limit or trim it.")
                    scale *= plan.limitBytes.toDouble() / largest * 0.96
                    note = "Slightly over the limit. Trying again."
                    continue
                }
                keep = true
                val total = outputs.sumOf { files.size(it) }
                return Compressed(dir, outputs, total, plan, pointless = !changed && total > info.sizeBytes * 0.98, placeBlanked = placeBlanked, endsAt = endsAt, likeness = finding?.likeness)
            } finally {
                if (!keep) files.delete(dir)
            }
        }
    }

    /** Compresses a few seconds, for a before and after picture and a measured size. */
    suspend fun sample(source: String, info: MediaInfo, settings: Settings, edit: Edit, onProgress: (Progress) -> Unit = {}): Sample {
        val full = planner.plan(info, settings, edit)
        val longest = planner.segments(info, settings.normalized(), edit).maxBy { it.endInclusive - it.start }
        val middle = (longest.start + longest.endInclusive) / 2
        val range = max(longest.start, middle - SAMPLE_SECONDS / 2)..minOf(longest.endInclusive, middle + SAMPLE_SECONDS / 2)
        // A limit describes the whole video, so the sample uses the bitrate it leads to.
        val s = settings.normalized().let {
            if (it.mode != SizeMode.TARGET_SIZE) it
            else it.copy(mode = SizeMode.BITRATE, videoKbps = full.videoKbps, shortSide = minOf(full.width, full.height))
        }
        val measured = s.mode != SizeMode.TARGET_SIZE && s.mode != SizeMode.BITRATE
        val finding = if (measured) learn(source, info, settings, edit) else null
        for ((picture, hardware) in listOf(info to (finding?.useChip ?: true), info to false, info.copy(dolbyProfile = null) to false)) {
            val plan = planner.plan(picture, s, edit, range = range, allowHardware = hardware, finding = finding)
            val dir = files.newWorkDir()
            var keep = false
            try {
                val failure = runPasses(source, plan, dir, null, onProgress)
                if (failure != null) {
                    if (plan.usesHardware || plan.hdr == DOLBY) continue
                    throw CompressionException(explain(failure.log), failure.log)
                }
                val out = files.list(dir).first { it.endsWith(plan.output) }
                val size = files.size(out)
                val outInfo = Probe.parse(engine.run(out, Probe.args(), dir, 60) {}.log, size)
                val offset = outInfo.durationSec / 2
                // Fixed bitrates are known. Quality mode is measured.
                val estimate = if (measured) (size / max(0.1, outInfo.durationSec) * full.outputSeconds).toLong() else full.estimatedBytes
                return Sample(
                    before = grab(source, planner.frame(info, range.start + offset * s.playbackSpeed, 1280, s, edit), dir, "before.jpg"),
                    after = grab(out, planner.frame(outInfo, offset, 1280), dir, "after.jpg"),
                    estimatedBytes = estimate, workDir = dir, video = out, match = Match(listOf(range), s.playbackSpeed),
                ).also { keep = true }
            } finally { if (!keep) files.delete(dir) }
        }
        error("unreachable")
    }

    /** How the finished video's clock relates to the original's. */
    fun match(info: MediaInfo, settings: Settings, edit: Edit) =
        settings.normalized().let { Match(planner.segments(info, it, edit), it.playbackSpeed) }

    /** The same moment from the original, framed like the result, and from the [result] itself. */
    suspend fun stills(source: String, info: MediaInfo, result: String, settings: Settings, edit: Edit): Pair<ByteArray, ByteArray> = inWorkDir { dir ->
        val made = Probe.parse(engine.run(result, Probe.args(), dir, 60) {}.log, 0)
        val at = made.durationSec / 2
        grab(source, planner.frame(info, match(info, settings, edit).sourceAt(at), 1280, settings, edit), dir, "before.jpg") to
            grab(result, planner.frame(made, at, 1280), dir, "after.jpg")
    }

    /**
     * Opens the result before anyone relies on it. Some video chips report success after writing
     * sound only, and the user may delete the original next.
     */
    internal suspend fun verify(outputs: List<String>, plan: Plan): RunResult? {
        var seconds = 0.0
        for (path in outputs) {
            val info = try { probe(path, files.size(path)) } catch (e: CompressionException) { return RunResult(-1, "Unreadable result\n${e.log}") }
            // A chip may quietly fall back to ordinary colours, and the user would only find out later.
            if (plan.keepsHdr && info.hdrTransfer == null) return RunResult(-1, "HDR got lost")
            if (plan.usesHardware) {
                // The length could come from the sound alone, so decode a picture near the end.
                var frames = 0
                val from = info.durationSec - maxOf(1.0, info.durationSec * 0.1)
                val args = listOf("-hide_banner", "-nostdin", "-nostats", "-progress", "pipe:1", "-ss", Planner.num(maxOf(0.0, from)), Tokens.INPUT, "-map", "0:v:0", "-frames:v", "1", "-f", "null", "-")
                engine.run(path, args, path.dropLastWhile { it != '/' && it != '\\' }, 60) { line -> if (line.startsWith("frame=")) frames = maxOf(frames, line.substringAfter('=').trim().toIntOrNull() ?: 0) }
                if (frames == 0) return RunResult(-1, "The picture stops early")
            }
            seconds += info.durationSec
        }
        val missing = plan.outputSeconds - seconds
        return if (outputs.isEmpty() || missing > maxOf(1.0, plan.outputSeconds * 0.05)) RunResult(-1, "The result stops ${Planner.num(missing)} s early") else null
    }

    /** Gives every output the notes of the original. The video itself is fine without them, so trouble here never costs the result. */
    private suspend fun copyNotes(source: String, outputs: List<String>, plan: Plan): Boolean {
        val notes = try { engine.open(source).let { r -> try { Mp4Notes.read(r) } finally { r.close() } } } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        for (path in outputs) try {
            val r = files.open(path)
            val pieces = try { Mp4Notes.graft(r, notes, plan.indexFirst, plan.audioTracks) } finally { r.close() } ?: continue
            files.assemble("$path.new", path, pieces)
            files.rename("$path.new", path)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { files.delete("$path.new") }
        return notes?.placeBlanked == true
    }

    /** How far the picture of [source] can really be read. Copies without decoding, so it is quick. */
    private suspend fun readableSeconds(source: String, info: MediaInfo, dir: String): Double {
        var seconds = 0.0
        val args = listOf("-hide_banner", "-nostdin", "-nostats", "-progress", "pipe:1", Tokens.INPUT, "-map", "0:v:${info.videoIndex}", "-c", "copy", "-f", "null", "-")
        engine.run(source, args, dir, 60) { line -> if (line.startsWith("out_time_us=")) line.substringAfter('=').trim().toLongOrNull()?.let { seconds = maxOf(seconds, it / 1e6) } }
        return seconds
    }

    /** How many pictures [source] holds. Counts without decoding. */
    private suspend fun picturesIn(source: String, info: MediaInfo, dir: String): Int {
        var n = 0
        val args = listOf("-hide_banner", "-nostdin", "-nostats", "-progress", "pipe:1", Tokens.INPUT, "-map", "0:v:${info.videoIndex}", "-c", "copy", "-f", "null", "-")
        engine.run(source, args, dir, 60) { line -> if (line.startsWith("frame=")) n = line.substringAfter('=').trim().toIntOrNull() ?: n }
        return n
    }

    /** Null on success, otherwise the failed run. */
    private suspend fun runPasses(source: String, plan: Plan, dir: String, note: String?, onProgress: (Progress) -> Unit, onPictures: (Int) -> Unit = {}): RunResult? {
        val clock = clock()
        var done = 0.0
        // Subtitles can make ffmpeg report an earlier time than before.
        var shown = 0.0
        onProgress(Progress(0.0, note = note))
        for (pass in plan.passes) {
            val parser = ProgressParser(plan.outputSeconds, clock)
            var ended = false
            val result = engine.run(source, pass.args, dir, if (plan.usesHardware || plan.usesDecoder) 25 else 180) { line ->
                if (line.trim() == "progress=end") ended = true
                if (line.startsWith("frame=")) line.substringAfter('=').trim().toIntOrNull()?.let(onPictures)
                parser.accept(line)?.let { p ->
                    val fraction = (done + p.fraction * pass.weight).coerceIn(shown, 1.0)
                    shown = fraction
                    val last = pass === plan.passes.last()
                    // Split videos have no single size to report, so the parts are added up.
                    val size = if (!last) 0 else if (p.bytesSoFar > 0) p.bytesSoFar else files.list(dir).filter { it.substringAfterLast('/').substringAfterLast('\\').startsWith("out") }.sumOf { files.size(it) }
                    val expected = if (last) (size + plan.estimatedBytes * (1 - p.fraction)).toLong().coerceAtMost(plan.limitBytes ?: Long.MAX_VALUE) else null
                    // The first pass runs faster than the second, so only the last one gives a time.
                    onProgress(p.copy(fraction = fraction, etaSeconds = p.etaSeconds.takeIf { last }, bytesSoFar = size, bytesExpected = expected, note = note))
                }
            }
            // Android's encoder can crash ffmpeg on its way out, after the file is complete. verify() decides.
            if (result.exitCode != 0 && !(ended && plan.usesHardware)) return result
            done += pass.weight
        }
        return null
    }

    private suspend fun grab(source: String, args: List<String>, dir: String, name: String): ByteArray {
        val r = engine.run(source, args + name, dir, 60) {}
        val path = files.list(dir).firstOrNull { it.endsWith(name) } ?: throw CompressionException("Couldn't read a picture from this video", r.log)
        return files.read(path)
    }

    private suspend fun <T> inWorkDir(block: suspend (String) -> T): T {
        val dir = files.newWorkDir()
        try { return block(dir) } finally { files.delete(dir) }
    }

    private fun Settings.changesContent() = removeAudio || playbackSpeed != 1.0 || rotation != 0 ||
        splitSeconds != 0 || cutStart > 0 || cutEnd > 0 || normalizeLoudness || evenOutVolume

    companion object {
        /** Exit code of a run that was ended for making no progress. */
        const val STALLED = -2
        const val SAMPLE_SECONDS = 6.0
        /** Short samples start with a costly full picture each, so they take more than the same seconds in a whole video. */
        const val SAMPLE_BIAS = 0.8

        fun explain(log: String): String = when {
            "No space left" in log -> "The device ran out of space"
            "moov atom not found" in log || "Invalid data found" in log -> "This file is damaged or incomplete"
            "Permission denied" in log -> "The app can't open this file any more. Add it again."
            "Decoder (codec" in log || "no decoder" in log.lowercase() -> "This video uses a format the app can't read"
            else -> "Compression failed"
        }
    }
}

/** Reads the `key=value` blocks that `-progress` prints. */
class ProgressParser(private val totalSeconds: Double, private val clock: () -> Double = clock(null)) {
    private val began = clock()
    private var time = 0.0
    private var speed = 0.0
    private var size = 0L

    fun accept(line: String): Progress? {
        val key = line.substringBefore('=', "").trim()
        val value = line.substringAfter('=', "").trim()
        when (key) {
            "out_time_us" -> value.toLongOrNull()?.let { if (it > 0) time = it / 1e6 }
            // ffmpeg's own figure would count breaks as work.
            "speed" -> (clock() - began).let { speed = if (it > 0.5) time / it else 0.0 }
            "total_size" -> size = value.toLongOrNull() ?: size
            "progress" -> {
                val fraction = if (totalSeconds > 0) (time / totalSeconds).coerceIn(0.0, 1.0) else 0.0
                val left = if (speed > 0.01 && time > 0) (totalSeconds - time).coerceAtLeast(0.0) / speed else null
                return Progress(fraction, speed, left, size)
            }
        }
        return null
    }
}

