package app.kova.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Placeholder arguments that the platform's engine replaces when it starts ffmpeg. */
object Tokens {
    /** Becomes `-i <source>`, in whatever form the platform can open the source. */
    const val INPUT = "{input}"
}

/** One run of ffmpeg. File names are relative to the job's working directory. */
data class Pass(val args: List<String>, val weight: Double)

data class Plan(
    val passes: List<Pass>,
    /** Output name, or the pattern when splitting. */
    val output: String,
    val container: Container,
    val width: Int,
    val height: Int,
    val fps: Double,
    val outputSeconds: Double,
    /** Best guess at the final size. */
    val estimatedBytes: Long,
    /** Bytes that no output file may pass, when the user set a limit. */
    val limitBytes: Long?,
    val usesHardware: Boolean,
    val videoKbps: Int,
    val codec: VideoCodec,
    /** The kind of HDR the result has, or null for ordinary colours. */
    val hdr: String?,
    /** Which of the original's sound tracks the result has, in order. */
    val audioTracks: List<Int> = emptyList(),
    /** Kova itself copies the camera's notes afterwards, and puts the index first when that is wanted. */
    val copyNotes: Boolean = false,
    val indexFirst: Boolean = false,
    /** The video chip reads the original. */
    val usesDecoder: Boolean = false,
) {
    val keepsHdr get() = hdr != null
}

/** One encoder in the device's video chip. [name] is what ffmpeg calls it. Limits differ per codec. */
data class ChipEncoder(val name: String, val maxLongSide: Int = 4096, val maxKbps: Int = 100_000, val tenBit: Boolean = false)

/** @param playsDeep whether this device shows ordinary H.265 videos with 10 bits per colour */
data class Hardware(
    val encoders: Map<VideoCodec, ChipEncoder> = emptyMap(), val playsDeep: Boolean = true,
    /** ffmpeg's names for the chip's decoders, by the codec they read. */
    val decoders: Map<String, String> = emptyMap(),
    /** This device's chip plays AV1. Without that, Kova doesn't pick it by itself. */
    val playsAv1: Boolean = false,
)

/**
 * Turns settings into ffmpeg arguments. No I/O and no platform code, so every platform
 * compresses the same way and all of it can be tested on a computer.
 */
class Planner(private val hardware: Hardware = Hardware()) {

    /** Fills in the codec when the choice is left to the app. */
    fun resolve(info: MediaInfo, settings: Settings, finding: Finding? = null): Settings {
        val s = settings.normalized().let { if (it.mode == SizeMode.QUICK && it.shortSide == 0) it.copy(shortSide = quickSide(info.shortSide, it.playsEverywhere)) else it }
        if (!s.autoCodec || s.container == Container.WEBM) return s
        val hdr = info.hdrTransfer != null && s.keepHdr
        // At the same look, AV1 needs far less than the others. HDR stays with H.265, which more players show correctly.
        val av1 = hardware.playsAv1 && !s.playsEverywhere && !hdr && VideoCodec.AV1 in s.container.codecs && info.shortSide >= 128
        if (s.mode == SizeMode.QUICK) return s.copy(codec = finding?.codec ?: if (s.playsEverywhere) VideoCodec.H264 else if (hdr) VideoCodec.H265 else if (av1) VideoCodec.AV1 else VideoCodec.H264)
        if (av1 && s.mode != SizeMode.TARGET_SIZE && s.mode != SizeMode.BITRATE) return s.copy(codec = VideoCodec.AV1)
        return s.copy(codec = if (s.playsEverywhere) VideoCodec.H264 else VideoCodec.H265)
    }

    /**
     * @param range overrides the trimmed range, for a preview sample
     * @param allowHardware false after the video chip failed on this file
     * @param rateScale below 1 after an attempt came out over the limit
     * @param finding what a trial on this very video showed, if there was one
     * @param copySound false after copying the sound as it is failed
     * @param decoder the chip's decoder, once it proved to read this video correctly
     */
    fun plan(
        info: MediaInfo,
        settings: Settings,
        edit: Edit = Edit(),
        range: ClosedFloatingPointRange<Double>? = null,
        allowHardware: Boolean = true,
        rateScale: Double = 1.0,
        finding: Finding? = null,
        copySound: Boolean = true,
        decoder: String? = null,
    ): Plan {
        val s = resolve(info, settings, finding)
        // Its colours only make sense to a licensed decoder. Anything else shows green and purple.
        if (info.dolbyBase == 0 && info.dolbyProfile in setOf(5, 10)) throw CompressionException("This kind of Dolby Vision (profile ${info.dolbyProfile}) can't be compressed. Its colours can only be read by licensed players.")
        val sample = range != null
        val keepHdr = info.hdrTransfer != null && s.keepHdr && s.codec in HDR_CODECS
        val segments = if (range != null) listOf(range) else segments(info, s, edit)
        val sourceSeconds = segments.sumOf { it.endInclusive - it.start }
        val seconds = sourceSeconds / s.playbackSpeed
        val split = if (sample || s.splitSeconds >= seconds) 0 else s.splitSeconds
        // A size limit applies to each part when splitting.
        val fileSeconds = if (split > 0) split.toDouble() else seconds

        val audio = pickAudio(info, s, segments.size > 1)
        val fps = if (s.maxFps in 1 until ceil(info.fps * s.playbackSpeed - 0.5).toInt()) s.maxFps.toDouble()
        else info.fps * s.playbackSpeed
        val effectiveFps = min(fps, MAX_FPS)

        var audioKbps = if (audio.isEmpty()) 0 else s.audioKbps
        audio.mapNotNull { info.audio[it].kbps }.maxOrNull()?.let { audioKbps = if (s.mode == SizeMode.SAME) it else min(audioKbps, max(it, 32)) }

        val cropped = croppedSize(info, edit.crop)
        var size = fit(cropped, s.shortSide)
        val limit = if (s.mode == SizeMode.TARGET_SIZE) (s.targetMb * 1_000_000).toLong() else null
        var budget = 0
        if (limit != null) {
            // 2% covers the container and the encoder's drift.
            val total = limit * 8 / 1000.0 / fileSeconds.coerceAtLeast(0.1) * 0.98 * rateScale
            if (audio.isNotEmpty()) audioKbps = min(audioKbps, max(24, (total * 0.2 / audio.size).toInt()))
            budget = (total - audioKbps * audio.size).toInt()
            if (budget < MIN_VIDEO_KBPS) throw CompressionException(
                "${trimNumber(s.targetMb)} MB is too small for a ${clock(fileSeconds)} video. Raise the limit, trim it, or split it into parts."
            )
            // Never spend more than the original did, or more than anyone could see.
            budget = minOf(budget, sourceCeiling(info, size, effectiveFps, s.codec), kbpsFor(80, size, effectiveFps, s.codec))
            if (s.shortSide == 0) size = sizeForBudget(cropped, budget, effectiveFps, s.codec)
        }

        // x265 crashes on pictures smaller than one of its blocks.
        if (s.codec == VideoCodec.H265 && min(size.first, size.second) < 64)
            return plan(info, s.copy(autoCodec = false, codec = VideoCodec.H264), edit, range, allowHardware, rateScale, finding, copySound, decoder)

        val encoder = hardware.encoders[s.codec]
        val useHardware = allowHardware && encoder != null &&
            // Only after a trial showed that software would take far too long. Chips keep a steady rate, so hard scenes turn blocky.
            finding?.useChip == true && (s.effort == Effort.FAST || s.effort == Effort.BALANCED && s.mode == SizeMode.SAME) &&
            max(size.first, size.second) <= encoder.maxLongSide && min(size.first, size.second) >= 144 &&
            // ffmpeg can't write a Matroska header for Android's encoder.
            (s.container.isMov || !encoder.name.endsWith("_mediacodec")) &&
            (!keepHdr && !(s.mode == SizeMode.SAME && info.deep) || encoder.tenBit) &&
            split == 0 // cutting needs exact keyframes, which video chips don't promise

        val ceiling = sourceCeiling(info, size, effectiveFps, s.codec)
        val wanted = kbpsFor(when (s.mode) { SizeMode.SAME -> 78; SizeMode.QUICK -> 38; else -> s.quality }, size, effectiveFps, s.codec)
        val videoKbps = min(when (s.mode) {
            SizeMode.TARGET_SIZE -> budget
            SizeMode.BITRATE -> s.videoKbps
            SizeMode.QUALITY -> min(finding?.chipKbps.takeIf { useHardware } ?: wanted, ceiling)
            SizeMode.SAME, SizeMode.QUICK -> if (useHardware) finding?.chipKbps ?: min(wanted, ceiling) else finding?.kbps?.takeIf { it > 0 } ?: min(wanted, ceiling)
        }, if (useHardware) encoder!!.maxKbps else Int.MAX_VALUE)

        val container = s.container
        val copyNotes = s.keepMetadata && container.isMov && !sample
        val output = if (split > 0) "out_%03d.${container.extension}" else "out.${container.extension}"

        val input = buildList {
            addAll(listOf("-hide_banner", "-nostdin", "-y", "-nostats", "-progress", "pipe:1"))
            // At the chip's first mistake, software takes over.
            if (decoder != null) add("-xerror")
            for (seg in segments) {
                if (seg.start > 0.0) addAll(listOf("-ss", num(seg.start)))
                if (seg.endInclusive < info.durationSec || sample) addAll(listOf("-to", num(seg.endInclusive)))
                if (decoder != null) addAll(listOf("-c:v", decoder))
                add(Tokens.INPUT)
            }
        }
        val videoChain = videoFilters(info, s, edit, size, fps, keepHdr, pixels(useHardware, keepHdr, deep(info, s, useHardware))) + if (useHardware) emptyList() else cuts(s.codec)
        val audioChain = audioFilters(s)

        fun graph(withAudio: Boolean): List<String> = buildList {
            val tracks = if (withAudio) audio else emptyList()
            if (segments.size == 1) {
                addAll(listOf("-map", "0:v:${info.videoIndex}", "-vf", videoChain.joinToString(",")))
                tracks.forEach { addAll(listOf("-map", "0:a:$it")) }
                if (tracks.isNotEmpty() && audioChain.isNotEmpty()) addAll(listOf("-af", audioChain.joinToString(",")))
            } else {
                val g = StringBuilder()
                segments.indices.forEach { i ->
                    g.append("[$i:v:${info.videoIndex}]")
                    if (tracks.isNotEmpty()) g.append("[$i:a:${tracks[0]}]")
                }
                g.append("concat=n=${segments.size}:v=1:a=${if (tracks.isNotEmpty()) 1 else 0}[cv]")
                if (tracks.isNotEmpty()) g.append("[ca]")
                g.append(";[cv]${videoChain.joinToString(",")}[v]")
                if (tracks.isNotEmpty()) g.append(";[ca]${audioChain.ifEmpty { listOf("anull") }.joinToString(",")}[a]")
                addAll(listOf("-filter_complex", g.toString(), "-map", "[v]"))
                if (tracks.isNotEmpty()) addAll(listOf("-map", "[a]"))
            }
        }

        val twoPass = s.mode == SizeMode.TARGET_SIZE && !useHardware && !sample && s.effort != Effort.FAST &&
            s.codec in setOf(VideoCodec.H264, VideoCodec.H265, VideoCodec.VP9)

        fun video(pass: Int): List<String> = videoArgs(s, encoder?.name.takeIf { useHardware }, videoKbps, ceiling, fps, pass, split > 0, finding?.crf, finding?.pace ?: Pace.USUAL)

        val tail = buildList {
            if (audio.isEmpty()) add("-an") else addAll(audioArgs(info, s, audio, audioKbps, audioChain, segments, container, copySound))
            addAll(subtitleArgs(info, s, container, segments.size == 1 && !sample && s.playbackSpeed == 1.0 && split == 0))
            // Dolby's extra layer is carried along by the software encoders. Without it the picture is plain HLG or HDR10.
            if (info.dolbyProfile != null && !useHardware && s.codec in HDR_CODECS) addAll(if (keepHdr && carriesDolby(info, container)) listOf("-dolbyvision", "1", "-strict", "unofficial") else listOf("-dolbyvision", "0"))
            if (keepHdr) addAll(listOf("-color_primaries", "bt2020", "-color_trc", info.hdrTransfer!!, "-colorspace", "bt2020nc"))
            else if (info.hdrTransfer != null) addAll(listOf("-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709"))
            addAll(listOf("-map_metadata", if (s.keepMetadata) "0" else "-1", "-map_chapters", if (s.keepMetadata && segments.size == 1 && !sample && s.playbackSpeed == 1.0) "0" else "-1"))
            val movflags = if (container.isMov && s.webOptimized && !copyNotes) "+faststart" else null
            if (split > 0) {
                addAll(listOf("-force_key_frames", "expr:gte(t,n_forced*$split)", "-f", "segment", "-segment_time", "$split",
                    "-segment_time_delta", "0.05", "-reset_timestamps", "1", "-segment_start_number", "1",
                    "-segment_format", if (container == Container.MKV) "matroska" else container.extension))
                if (movflags != null) addAll(listOf("-segment_format_options", "movflags=$movflags"))
            } else if (movflags != null) addAll(listOf("-movflags", movflags))
            // Written out as it comes, so the size on screen keeps moving.
            addAll(listOf("-flush_packets", "1", "-max_muxing_queue_size", "4096", output))
        }

        val passes = if (twoPass) listOf(
            Pass(input + graph(false) + video(1) + listOf("-an", "-sn", "-f", "null", "-"), 0.4),
            Pass(input + graph(true) + video(2) + tail, 0.6),
        ) else listOf(Pass(input + graph(true) + video(0) + tail, 1.0))

        // Quality mode spends what the picture needs. In our test clips that was a bit over half of the general formula.
        val likely = if (s.mode == SizeMode.QUALITY && !(useHardware && finding != null) || (s.mode == SizeMode.SAME || s.mode == SizeMode.QUICK) && finding == null) (videoKbps * if (s.mode == SizeMode.QUICK) 0.75 else 0.55).roundToInt() else videoKbps
        val estimate = ((likely + audioKbps * audio.size) * 1000.0 / 8 * seconds * 1.01).toLong()

        return Plan(
            passes = passes, output = output, container = container,
            width = if (s.rotation % 180 == 0) size.first else size.second,
            height = if (s.rotation % 180 == 0) size.second else size.first,
            fps = fps, outputSeconds = seconds, estimatedBytes = estimate, limitBytes = limit,
            usesHardware = useHardware, videoKbps = videoKbps, codec = s.codec, hdr = if (keepHdr) keptHdr(info, useHardware, container) else null,
            audioTracks = audio, copyNotes = copyNotes, indexFirst = s.webOptimized, usesDecoder = decoder != null,
        )
    }

    /** The slowest one is for videos that are done soon anyway, the quickest one for devices that would take long. */
    enum class Pace { CAREFUL, USUAL, SWIFT }

    /** Marks where one scene ends and the next begins. AV1 needs to be told, or the first pictures of the new scene come out in blocks. */
    private fun cuts(c: VideoCodec) = if (c == VideoCodec.AV1) listOf("scdet=t=12") else emptyList()

    /** What a trial taught about one video. */
    data class Finding(
        /** Bitrate at which the video chip looks as good as Kova's software method. */
        val chipKbps: Int? = null,
        /** False when software serves this video better. */
        val useChip: Boolean = false,
        /** Strength for the software method. */
        val crf: Double? = null,
        /** What the picture will take, as far as the samples tell. */
        val kbps: Int = 0,
        /** How alike original and result look, out of 100. */
        val likeness: Double? = null,
        /** The codec that made this video smallest, or null when that wasn't tried. */
        val codec: VideoCodec? = null,
        /** The chip's decoder, when it read the pieces exactly like software does and no slower. */
        val reader: String? = null,
        /** How much work AV1 puts in. */
        val pace: Pace = Pace.USUAL,
    )

    /** What is left of the short side in [SizeMode.QUICK]. On a phone's screen the rest can't be seen. */
    private fun quickSide(side: Int, tiny: Boolean) = when {
        tiny -> min(side, if (side >= 1080) 480 else max(360, even(side / 2)))
        side >= 1440 -> even(side / 2)
        side > 540 -> even(max(540, side * 2 / 3))
        else -> 0
    }

    /** A few short pieces, spread over the part that is kept. */
    private fun pieces(info: MediaInfo, s: Settings, edit: Edit, count: Int, length: Double): List<ClosedFloatingPointRange<Double>> {
        val kept = Match(segments(info, s, edit), 1.0)
        val total = kept.pieces.sumOf { it.endInclusive - it.start }
        val each = min(length, total)
        return (0 until count).map { i ->
            val a = kept.sourceAt((total * (i + 0.5) / count - each / 2).coerceAtLeast(0.0))
            a..min(a + each, kept.pieces.first { a <= it.endInclusive }.endInclusive)
        }
    }

    /**
     * The chip's decoder for [info], or null when there is no point in trying it.
     * The extra data of HDR10 and Dolby Vision would get lost on that way, so those are left to software. So is
     * everything where pictures are left out on purpose, because then nobody could tell when the chip loses some.
     */
    fun chipReader(info: MediaInfo, s: Settings, edit: Edit): String? = hardware.decoders[info.videoCodec]
        ?.takeIf { info.durationSec >= 5 && info.shortSide >= 480 && info.dolbyProfile == null && info.hdrTransfer != "smpte2084" &&
            !edit.hasTrim && s.cutStart <= 0 && s.cutEnd <= 0 && s.playbackSpeed == 1.0 && s.maxFps == 0 && info.fps <= MAX_FPS }

    /** Tries on short pieces of a video which way makes it smallest, and how long each takes. */
    inner class QuickTrial internal constructor(
        private val info: MediaInfo, private val s: Settings, private val plan: Plan, private val edit: Edit,
        private val windows: List<ClosedFloatingPointRange<Double>>, private val ceiling: Int,
        /** The chip's decoder, still to be proven. */
        val reader: String?,
        /** Software encoders worth trying, the first one is the usual choice. */
        val codecs: List<VideoCodec>,
        val chip: VideoCodec?,
        private val yardSize: Pair<Int, Int>,
    ) {
        val seconds = windows.sumOf { it.endInclusive - it.start } / s.playbackSpeed
        val pieces = windows.size
        val chipFile = "chip.${s.container.extension}"
        private fun inputs(decoder: String? = null) = listOf("-hide_banner", "-nostdin", "-y", "-nostats", "-progress", "pipe:1") + (if (decoder != null) listOf("-xerror") else emptyList()) +
            windows.flatMap { listOf("-ss", num(it.start), "-to", num(it.endInclusive)) + (if (decoder != null) listOf("-c:v", decoder) else emptyList()) + Tokens.INPUT }

        private fun joined(pixels: String, given: Pair<Int, Int>? = null): String {
            val size = given ?: if (s.rotation % 180 == 0) plan.width to plan.height else plan.height to plan.width
            val chain = videoFilters(info, s, edit, size, plan.fps, plan.keepsHdr, pixels)
            return windows.indices.joinToString("") { "[$it:v:${info.videoIndex}]" } + "concat=n=${windows.size}:v=1:a=0,${chain.joinToString(",")}"
        }

        /**
         * What people get from an ordinary compressor: plain x264 at half the width and height, or a third for tiny files.
         * Its size on this very video is the one to beat.
         */
        fun yardstick(decoder: String? = null) = inputs(decoder) + listOf("-filter_complex", "${joined("yuv420p", yardSize).replace(":flags=lanczos", "")}[r]", "-map", "[r]", "-fps_mode", "vfr",
            "-c:v", "libx264", "-preset", "medium", "-crf", if (s.playsEverywhere) "30" else "28", "-fflags", "+bitexact", YARD_FILE) // or the file would hold a random number

        /** The strength at which a file of [bytes] comes out clearly below [yard], and the size to expect then. */
        fun fit(c: VideoCodec, pace: Pace, bytes: Long, yard: Long): Pair<Double, Long> {
            val start = quickCrf(c, pace)
            val over = kotlin.math.log2(bytes / (yard * BELOW_YARD))
            if (yard <= 0 || over <= 0) return start to bytes
            if (c == VideoCodec.AV1) {
                // Each further step saves more than the one before it. Measured on six kinds of video.
                val a = 0.03; val b = 0.006
                val steps = (kotlin.math.sqrt(a * a + 4 * b * over) - a) / (2 * b)
                val crf = ceil(start + steps).coerceAtMost(if (min(plan.width, plan.height) > 540) 59.0 else 60.0)
                val d = crf - start
                return crf to (bytes * 2.0.pow(-(a * d + b * d * d))).toLong()
            }
            val (step, last) = if (c == VideoCodec.VP9) 10.0 to 58.0 else 5.5 to start + 6
            val crf = tenth(start + over * step).coerceAtMost(last).let { if (step > 6) ceil(it) else it }
            return crf to (bytes * 2.0.pow((start - crf) / step)).toLong()
        }

        fun file(c: VideoCodec) = "${c.name.lowercase()}.mkv"
        fun software(c: VideoCodec, decoder: String? = null, pace: Pace = Pace.USUAL) = inputs(decoder) + listOf("-filter_complex", "${(listOf(joined(pixels(false, plan.keepsHdr, deep(info, s.copy(codec = c), false)))) + cuts(c)).joinToString(",")}[r]", "-map", "[r]") +
            videoArgs(s.copy(codec = c, container = Container.MKV), null, plan.videoKbps, ceiling, plan.fps, 0, false, pace = pace) + file(c)
        fun chip(kbps: Int) = inputs() + listOf("-filter_complex", "${joined(pixels(true, plan.keepsHdr, false))}[r]", "-map", "[r]") +
            videoArgs(s.copy(codec = chip!!), hardware.encoders.getValue(chip).name, kbps, ceiling, plan.fps, 0, false) + chipFile
        fun compare(c: VideoCodec): List<String> {
            val soft = pixels(false, plan.keepsHdr, false)
            return inputs() + listOf("-i", file(c), "-i", chipFile, "-filter_complex",
                "${joined(soft)},$EVEN,split[a][b];[${windows.size}:v]$EVEN,format=$soft[y];[${windows.size + 1}:v]$EVEN,format=$soft[z];[a][y]xpsnr@software[o1];[b][z]xpsnr@chip[o2]",
                "-map", "[o1]", "-map", "[o2]", "-f", "null", "-")
        }
        fun kbps(bytes: Long) = (bytes * 8 / 1000 / seconds.coerceAtLeast(0.1)).roundToInt()

        /** Whether software would keep people waiting, when the pieces took it [time] seconds. */
        fun slow(time: Double) = whole(time) > max(QUICK_SECONDS, plan.outputSeconds * QUICK_SHARE)
        private fun whole(time: Double) = plan.outputSeconds / seconds.coerceAtLeast(0.1) * time

        /** Whether AV1 can take twice the usual time and still be done in half a minute. */
        fun roomForCare(time: Double) = s.effort == Effort.FAST && whole(time) * 2 <= CARE_SECONDS

        /** Whether only the chip can still do it in reasonable time. */
        fun hopeless(time: Double) = whole(time) > max(CARE_SECONDS * 3, plan.outputSeconds * 3)

        /** H.265 has to win by a margin, and by more where it would make people wait. */
        fun better(old: Long, oldTime: Double, new: Long, newTime: Double) = new > 0 && new < old * if (slow(newTime) && !slow(oldTime)) 0.65 else WORTH_IT

        fun software(codec: VideoCodec, bytes: Long, reads: Boolean, crf: Double, pace: Pace) =
            Finding(crf = crf, pace = pace, kbps = (kbps(bytes) * SAMPLE_BIAS).roundToInt().coerceAtLeast(1), codec = codec, reader = reader.takeIf { reads })

        /** Compares the chip's file with the one from software. Only asked when software is slow. */
        fun conclude(soft: Finding, yardBytes: Long, asked: Int, chipBytes: Long, log: String): Finding {
            val gap = (score(log, "software") ?: return soft) - (score(log, "chip") ?: return soft)
            if (chip == null || chipBytes == 0L) return soft
            val alike = asked * 2.0.pow(gap / DB_PER_DOUBLING).coerceIn(0.35, 2.5)
            // Some chips write much more than they were asked to.
            val real = alike * max(1.0, kbps(chipBytes).toDouble() / asked / 1.2)
            if (real > kbps(yardBytes) * CHIP_PRICE) return soft
            // Pieces take more than the same seconds in a whole video, on the chip as well.
            val whole = (alike * SAMPLE_BIAS).roundToInt()
            return soft.copy(chipKbps = whole, useChip = true, kbps = whole, codec = chip)
        }
    }

    /** Null when the mode asks for something else. */
    fun quickTrial(info: MediaInfo, settings: Settings, edit: Edit): QuickTrial? {
        val s = resolve(info, settings)
        if (s.mode != SizeMode.QUICK) return null
        val plan = plan(info, settings, edit)
        val total = plan.outputSeconds * s.playbackSpeed
        val large = min(plan.width, plan.height) > 720
        val windows = pieces(info, s, edit, if (total < 6) 1 else if (total < 20) 2 else 3, if (large) 0.8 else if (total < 6) 4.0 else 1.4)
        val chip = if (s.effort != Effort.FAST) null else (if (s.autoCodec && s.container != Container.WEBM) (if (plan.keepsHdr) listOf(VideoCodec.H265) else listOf(VideoCodec.H265, VideoCodec.H264)) else listOf(s.codec))
            .firstOrNull { plan(info, settings, edit, finding = Finding(useChip = true, codec = it)).usesHardware }
        val whole = croppedSize(info, edit.crop)
        val yard = fit(whole, if (settings.shortSide > 0) min(plan.width, plan.height) else min(whole.first, whole.second) / if (s.playsEverywhere) 3 else 2)
        val free = s.autoCodec && !s.playsEverywhere && s.container != Container.WEBM && !plan.keepsHdr && min(plan.width, plan.height) >= 64
        val size = if (s.rotation % 180 == 0) plan.width to plan.height else plan.height to plan.width
        return QuickTrial(info, s, plan, edit, windows, sourceCeiling(info, size, plan.fps, plan.codec), chipReader(info, s, edit), if (!free) listOf(plan.codec) else listOf(VideoCodec.H264, VideoCodec.H265).let { if (plan.codec == VideoCodec.AV1) listOf(VideoCodec.AV1) + it else it }, chip, yard)
    }

    private fun score(log: String, name: String) = Regex("""\[xpsnr@$name @ [^]]*] XPSNR\s+y: ([\d.]+)""").find(log)?.groupValues?.get(1)?.toDoubleOrNull()

    /**
     * No setting gives every video the same look, so Kova compresses a few short pieces of the video
     * itself, compares them with the original, and only then does the whole.
     */
    inner class Trial internal constructor(
        info: MediaInfo, private val s: Settings, private val plan: Plan, edit: Edit,
        windows: List<ClosedFloatingPointRange<Double>>, private val ceiling: Int,
        /** False when only software can do this one. */
        val chipPossible: Boolean,
    ) {
        val seconds = windows.sumOf { it.endInclusive - it.start } / s.playbackSpeed
        val shortSide = min(plan.width, plan.height)
        val chipKbps = plan.videoKbps
        val outputSeconds = plan.outputSeconds
        val sameLook = s.mode == SizeMode.SAME
        /** Seconds that software may take for the whole video before the chip gets a chance. */
        val patience = max(if (s.effort == Effort.FAST) 900.0 else 1800.0, plan.outputSeconds * 5)
        /** What the original spends on the picture, or 0 when the result can't be compared with that. */
        val sourceKbps = if (s.playbackSpeed == 1.0 && s.maxFps == 0 && s.shortSide == 0 && (edit.crop == null || edit.crop.isFull)) info.videoKbps else 0
        val chipFile = "chip.${s.container.extension}"
        val dial = dial(s.codec)
        private val soft = pixels(false, plan.keepsHdr, deep(info, s, false))
        private val inputs = listOf("-hide_banner", "-nostdin", "-y", "-nostats", "-progress", "pipe:1") +
            windows.flatMap { listOf("-ss", num(it.start), "-to", num(it.endInclusive), Tokens.INPUT) }
        private val count = windows.size
        private val framesEach = max(1, (plan.fps * seconds / count).roundToInt())
        private val joined = run {
            val size = if (s.rotation % 180 == 0) plan.width to plan.height else plan.height to plan.width
            val chain = videoFilters(info, s, edit, size, info.fps * s.playbackSpeed, plan.keepsHdr, soft).toMutableList()
            if (plan.fps < info.fps * s.playbackSpeed - 0.01) chain.add(0, "fps=${num(plan.fps)}")
            windows.indices.joinToString("") { "[$it:v:${info.videoIndex}]" } + "concat=n=$count:v=1:a=0,${chain.joinToString(",")}"
        }

        /** What Kova would do without a chip, minus the cap that keeps files below the source. */
        fun software(crf: Double? = null) = inputs + listOf("-filter_complex", "${(listOf(joined) + cuts(s.codec)).joinToString(",")}[r]", "-map", "[r]") +
            videoArgs(s.copy(container = Container.MKV), null, plan.videoKbps, 200_000, plan.fps, 0, false, crf) + SOFT_FILE

        /** An ordinary compressor's best at the same size. */
        fun yardstick() = inputs + listOf("-filter_complex", "$joined,format=yuv420p[r]", "-map", "[r]", "-fps_mode", "vfr", "-c:v", "libx264", "-preset", "medium", "-crf", "25", YARD_FILE)

        fun chip(kbps: Int = plan.videoKbps) = inputs + listOf("-filter_complex", "$joined,format=${pixels(true, plan.keepsHdr, false)}[r]", "-map", "[r]") +
            videoArgs(s, hardware.encoders.getValue(s.codec).name, kbps, ceiling, plan.fps, 0, false) + chipFile

        /** Scores both against the original. */
        fun compare(): List<String> = inputs + listOf("-i", SOFT_FILE, "-i", chipFile, "-filter_complex",
            "$joined,$EVEN,split[a][b];[$count:v]$EVEN,format=$soft[y];[${count + 1}:v]$EVEN,format=$soft[z];[a][y]xpsnr@software[o1];[b][z]xpsnr@chip[o2]",
            "-map", "[o1]", "-map", "[o2]", "-f", "null", "-")

        /**
         * Rates every few frames of [file] against the original with VMAF v1, the way it looks from up close.
         * Without a file the original is compared with itself: flaws that it already has cost points too.
         * Large pictures are judged by one part of them, a different one in each piece of the video.
         */
        fun rate(file: String?): List<String> {
            fun spot(axis: List<Double>) = (0 until count).joinToString("+") { "${axis[it % axis.size]}*eq(min(floor(n/$framesEach)\\,${count - 1})\\,$it)" }
            val part = if (plan.width.toLong() * plan.height <= 2_500_000) "" else
                "crop=w='min(iw,1920)':h='min(ih,1920)':x='(iw-ow)*(${spot(listOf(0.5, 0.0, 1.0, 0.0, 1.0))})':y='(ih-oh)*(${spot(listOf(0.5, 0.0, 1.0, 1.0, 0.0))})',"
            val same = "$EVEN,${part}format=yuv420p10le"
            // One pixel of a 4K picture is half as wide as in 1080p, so there the same model stands for a larger distance.
            val model = "vmaf_v1.0.16${if (plan.fps > 45) "_hfr" else ""}_${if (shortSide > 1440) "5d0h" else "3d0h"}"
            // Odd, because encoders give every second picture fewer bits and an even step could miss all of those.
            val step = max(1, (plan.fps / if (file == null) 3 else 10).roundToInt()) or 1
            val end = "libvmaf=model=version=$model:n_threads=8:n_subsample=$step:log_path=$RATING_FILE:log_fmt=csv[o]"
            return if (file == null) inputs + listOf("-filter_complex", "$joined,$same,split[a][b];[a][b]$end", "-map", "[o]", "-f", "null", "-")
            else inputs + listOf("-i", file, "-filter_complex", "$joined,$same[a];[$count:v]$same[b];[b][a]$end", "-map", "[o]", "-f", "null", "-")
        }

        /** Reads what [rate] wrote. Null when it is unusable. */
        fun rating(csv: String): Rating? {
            val lines = csv.lines().filter { it.isNotBlank() }
            val names = lines.firstOrNull()?.split(',') ?: return null
            val frame = names.indexOf("Frame"); val score = names.indexOfFirst { it.startsWith("vmaf") }
            if (frame < 0 || score < 0) return null
            val all = lines.drop(1).mapNotNull { l -> l.split(',').let { v -> (v.getOrNull(frame)?.toIntOrNull() ?: return@let null) to (v.getOrNull(score)?.toDoubleOrNull() ?: return@let null) } }
            if (all.isEmpty()) return null
            val sorted = all.map { it.second }.sorted()
            return Rating(sorted.average(), all.groupBy { min(it.first / framesEach, count - 1) }.minOf { (_, v) -> v.sumOf { it.second } / v.size }, sorted[sorted.size / 20])
        }
    }

    /** VMAF points: on average, in the weakest piece, and for the weakest pictures. */
    data class Rating(val mean: Double, val piece: Double, val low: Double) {
        /** Above 0 when this looks worse than [original] by more than nobody would notice. */
        fun excess(original: Rating) = maxOf(original.mean - mean - LOSS, original.mean - piece - LOSS * 2, original.mean - low - LOSS * 3)
    }

    /** Where the search for the right strength starts, how far it may go, and how much one point of VMAF moves it. */
    class Dial(val start: Double, val range: ClosedFloatingPointRange<Double>, val perPoint: Double, /** How far to turn it for half the size. */ val halves: Double)
    private fun dial(c: VideoCodec) = when (c) {
        VideoCodec.H264 -> Dial(19.0, 8.0..28.0, 1.2, 5.5)
        VideoCodec.H265 -> Dial(20.0, 8.0..30.0, 1.3, 5.5)
        VideoCodec.AV1 -> Dial(28.0, 8.0..50.0, 3.0, 13.0)
        VideoCodec.VP9 -> Dial(24.0, 6.0..45.0, 2.5, 10.0)
    }

    /** Null when there is nothing to find out, because the bitrate or strength is already decided. */
    fun trial(info: MediaInfo, settings: Settings, edit: Edit): Trial? {
        val plan = plan(info, settings, edit)
        val s = resolve(info, settings)
        val same = s.mode == SizeMode.SAME
        val chipPossible = plan(info, settings, edit, finding = Finding(useChip = true)).usesHardware
        if (!same && (!chipPossible || s.mode != SizeMode.QUALITY)) return null
        val kept = Match(segments(info, s, edit), 1.0)
        val total = kept.pieces.sumOf { it.endInclusive - it.start }
        // 4K takes a phone's processor long enough that fewer looks have to do.
        val large = min(plan.width, plan.height) > 1440
        val count = if (total < 8) (if (same && total > 3) 2 else 1) else if (same) (if (large || total < 25) 3 else 5) else if (large) 1 else if (total < 25) 2 else 3
        val length = min(if (!same) TRIAL_SECONDS else if (large) 0.8 else 1.2, total)
        val windows = pieces(info, s, edit, count, length)
        val size = if (s.rotation % 180 == 0) plan.width to plan.height else plan.height to plan.width
        return Trial(info, s, plan, edit, windows, sourceCeiling(info, size, plan.fps, s.codec), chipPossible)
    }

    /** @param softSeconds how long the software method took for the trial */
    fun conclude(trial: Trial, log: String, chipBytes: Long, softSeconds: Double): Finding? {
        val gap = (score(log, "software") ?: return null) - (score(log, "chip") ?: return null)
        // A few decibels per doubling holds near the starting point. Further out it is a guess, so the step is limited.
        val kbps = (trial.chipKbps * 2.0.pow(gap / DB_PER_DOUBLING).coerceIn(0.35, 2.5)).roundToInt()
        fun kbps(bytes: Long) = bytes * 8 / 1000 / trial.seconds
        // Many chips refuse to go below a quality of their own and write files several times too big.
        val refuses = kbps(chipBytes) > trial.chipKbps * 1.6 && gap < -1.5
        // Software makes the better picture and the smaller file. It only gives way when that takes far too long.
        val soon = trial.outputSeconds / trial.seconds * softSeconds <= max(PATIENCE_SECONDS, trial.outputSeconds * 3)
        return Finding(kbps, useChip = !(refuses && trial.shortSide <= 720 || soon))
    }

    /** The source ranges that end up in the output, in order. */
    fun segments(info: MediaInfo, s: Settings, edit: Edit): List<ClosedFloatingPointRange<Double>> {
        val end = info.durationSec
        if (end <= 0) throw CompressionException("Can't tell how long this video is")
        if (edit.hasTrim) {
            val a = (edit.start ?: 0.0).coerceIn(0.0, end)
            val b = (edit.end ?: end).coerceIn(a, end)
            val kept = if (edit.removeSelection) listOf(0.0..a, b..end) else listOf(a..b)
            return kept.filter { it.endInclusive - it.start >= MIN_SECONDS }
                .ifEmpty { throw CompressionException("The trim leaves nothing to keep") }
        }
        val a = s.cutStart
        val b = end - s.cutEnd
        if (a <= 0 && s.cutEnd <= 0) return listOf(0.0..end) // a single picture is fine too
        if (b - a < MIN_SECONDS) throw CompressionException("The start and end cuts are longer than this video")
        return listOf(a..b)
    }

    /** Still frame for the editor. With [settings] it shows the output's framing. */
    fun frame(info: MediaInfo, atSecond: Double, maxSide: Int, settings: Settings? = null, edit: Edit? = null): List<String> {
        val chain = buildList {
            if (settings != null) addAll(geometry(info, settings.normalized(), edit ?: Edit(), null))
            add("scale=w='min($maxSide,iw)':h='min($maxSide,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2")
            if (!info.squarePixels) add(0, "scale=w=${even(info.width)}:h=${even(info.height)},setsar=1")
            if (info.hdrTransfer != null) add(tonemap(info.hdrTransfer))
            add("format=yuvj420p")
        }
        // Stepping back from the very end, where there is no frame to decode.
        val at = atSecond.coerceIn(0.0, max(0.0, info.durationSec - 0.2))
        return listOf("-hide_banner", "-nostdin", "-y", "-ss", num(at), Tokens.INPUT, "-map", "0:v:${info.videoIndex}",
            "-frames:v", "1", "-vf", chain.joinToString(","), "-q:v", "3", "-f", "image2", "-update", "1")
    }

    // --- picture -----------------------------------------------------------------

    private fun croppedSize(info: MediaInfo, crop: Crop?): Pair<Int, Int> {
        if (crop == null || crop.isFull) return info.width to info.height
        val w = ((crop.right - crop.left) * info.width).toInt().coerceIn(16, info.width)
        val h = ((crop.bottom - crop.top) * info.height).toInt().coerceIn(16, info.height)
        return even(w) to even(h)
    }

    private fun fit(size: Pair<Int, Int>, shortSide: Int): Pair<Int, Int> {
        val (w, h) = size
        val short = min(w, h)
        if (shortSide <= 0 || shortSide >= short) return even(w) to even(h)
        val k = shortSide.toDouble() / short
        return even((w * k).roundToInt()) to even((h * k).roundToInt())
    }

    /** Picks the largest size the bitrate can feed, because a sharp small picture beats a blocky big one. */
    private fun sizeForBudget(size: Pair<Int, Int>, kbps: Int, fps: Double, codec: VideoCodec): Pair<Int, Int> {
        val ladder = listOf(0) + LADDER.filter { it < min(size.first, size.second) }
        return ladder.map { fit(size, it) }.firstOrNull { kbpsFor(22, it, fps, codec) <= kbps } ?: fit(size, ladder.last())
    }

    private fun geometry(info: MediaInfo, s: Settings, edit: Edit, size: Pair<Int, Int>?): List<String> = buildList {
        val crop = edit.crop
        if (crop != null && !crop.isFull) {
            val (w, h) = croppedSize(info, crop)
            // Fractions, because non-square pixels make the stored width differ from info.width.
            val fw = if (info.squarePixels) "$w" else "trunc(iw*${num(w.toDouble() / info.width)}/2)*2"
            add("crop=w=$fw:h=$h:x='min(iw*${num(crop.left.toDouble())},iw-ow)':y='min(ih*${num(crop.top.toDouble())},ih-oh)'")
        }
        val unscaled = croppedSize(info, crop)
        if (size != null && (size != unscaled || !info.squarePixels)) add("scale=${size.first}:${size.second}:flags=lanczos,setsar=1")
        when (((s.rotation % 360) + 360) % 360) {
            90 -> add("transpose=1")
            180 -> add("hflip,vflip")
            270 -> add("transpose=2")
        }
    }

    private fun videoFilters(info: MediaInfo, s: Settings, edit: Edit, size: Pair<Int, Int>, fps: Double, keepHdr: Boolean, pixels: String) = buildList {
        if (s.playbackSpeed != 1.0) add("setpts=PTS/${num(s.playbackSpeed)}")
        // Drop frames first, so the rest of the chain has less to do.
        val natural = info.fps * s.playbackSpeed
        if (fps < natural - 0.01) add("fps=${num(fps)}") else if (natural > MAX_FPS) add("fps=${num(MAX_FPS)}")
        addAll(geometry(info, s, edit, size))
        if (info.hdrTransfer != null && !keepHdr) add(tonemap(info.hdrTransfer))
        add("format=$pixels")
    }

    /** Chips drop the extra instructions of HDR10+ and Dolby Vision. The HDR picture underneath stays. */
    private fun keptHdr(info: MediaInfo, chip: Boolean, container: Container): String = when {
        !chip && info.dolbyProfile == null -> info.hdrName!!
        !chip && carriesDolby(info, container) -> info.hdrName!!
        else -> info.copy(dolbyProfile = null, hdr10Plus = info.hdr10Plus && !chip).hdrName!!
    }

    /** Profile 7 has a second video stream that nothing here can write. MKV and MOV lack the label. */
    private fun carriesDolby(info: MediaInfo, container: Container) = info.dolbyProfile in setOf(8, 10) && container == Container.MP4

    private fun pixels(chip: Boolean, hdr: Boolean, deep: Boolean) = if (chip) (if (hdr || deep) "p010le" else "nv12") else if (hdr || deep) "yuv420p10le" else "yuv420p"

    /**
     * Whether an ordinary video gets 10 bits per colour. That keeps skies and shadows smooth where 8 bits leave steps,
     * and at the same look it makes files smaller, also when the original has 8 bits.
     */
    private fun deep(info: MediaInfo, s: Settings, chip: Boolean) = if (s.mode == SizeMode.QUICK) s.codec == VideoCodec.AV1 && !chip && hardware.playsDeep else s.mode == SizeMode.SAME && s.codec in HDR_CODECS && (info.deep || !chip && hardware.playsDeep)

    /** HDR to ordinary BT.709. Runs after scaling because it works in floating point. */
    private fun tonemap(transfer: String) =
        "zscale=tin=$transfer:pin=bt2020:min=bt2020nc:rin=tv:t=linear:npl=203,format=gbrpf32le,zscale=p=bt709," +
            "tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv"

    // --- bitrate -----------------------------------------------------------------

    /** Bitrate at which [codec] gives roughly the chosen quality for ordinary footage. */
    fun kbpsFor(quality: Int, size: Pair<Int, Int>, fps: Double, codec: VideoCodec): Int {
        val pixels = size.first.toDouble() * size.second
        // 1080p30 H.264: about 1.6 Mbps at 20, 4.2 at 50, 11 at 80.
        val base = 4200 * 2.0.pow((quality - 50) / 21.5)
        // Bigger pictures and higher frame rates need fewer bits per pixel.
        return max(MIN_VIDEO_KBPS.toDouble(), base * (pixels / (1920 * 1080)).pow(0.8) * (fps / 30).pow(0.6) * weight(codec)).toInt()
    }

    /** What the source spends, carried over to the new size, rate and codec. Going above it only wastes space. */
    private fun sourceCeiling(info: MediaInfo, size: Pair<Int, Int>, fps: Double, codec: VideoCodec): Int {
        if (info.videoKbps <= 0) return Int.MAX_VALUE / 4000
        val source = when (info.videoCodec) {
            "h264" -> 1.0
            "hevc", "h265" -> weight(VideoCodec.H265)
            "av1" -> weight(VideoCodec.AV1)
            "vp9" -> weight(VideoCodec.VP9)
            else -> 1.6
        }
        val pixels = min(1.0, size.first.toDouble() * size.second / (info.width.toDouble() * info.height))
        val k = pixels.pow(0.8) * min(1.0, fps / info.fps).pow(0.6) * weight(codec) / source
        // Below the source even when the new codec is less efficient: the file has to shrink.
        return max(MIN_VIDEO_KBPS, (info.videoKbps * min(0.9, k)).toInt())
    }

    private fun weight(codec: VideoCodec) = when (codec) {
        VideoCodec.H264 -> 1.0
        VideoCodec.H265 -> 0.62
        VideoCodec.VP9 -> 0.7
        VideoCodec.AV1 -> 0.48
    }

    // --- encoders ----------------------------------------------------------------

    private fun videoArgs(s: Settings, hw: String?, kbps: Int, ceiling: Int, fps: Double, pass: Int, split: Boolean, found: Double? = null, pace: Pace = Pace.USUAL): List<String> = buildList {
        val gop = (fps * 5).roundToInt().coerceIn(30, 300)
        addAll(listOf("-fps_mode", "vfr"))
        val tag = s.container.isMov && s.codec == VideoCodec.H265
        if (hw != null) {
            // Chips handle long gaps between keyframes less well than software does.
            addAll(listOf("-c:v", hw, "-b:v", "${kbps}k", "-g", "${(fps * 2).roundToInt().coerceAtLeast(1)}"))
            if (hw.endsWith("_mediacodec")) {
                // Without async mode, ffmpeg asks the encoder for a trial frame, ends the stream and
                // flushes it. Some encoders never recover and write no picture at all.
                // The filter then takes the stream's header from the first real frame instead.
                addAll(listOf("-ndk_async", "1", "-bitrate_mode", "vbr", "-bsf:v", "extract_extradata"))
            }
            else if (!hw.endsWith("_videotoolbox")) addAll(listOf("-maxrate", "${kbps * 3 / 2}k", "-bufsize", "${kbps * 2}k"))
            if (tag) addAll(listOf("-tag:v", "hvc1"))
            return@buildList
        }
        val quick = s.mode == SizeMode.QUICK
        val crf = s.mode == SizeMode.QUALITY || s.mode == SizeMode.SAME || quick
        // In this mode the strength was measured, and a cap on the bitrate would only spoil the hard scenes.
        val exact = if (s.mode == SizeMode.SAME) found ?: dial(s.codec).start else null
        val strength = if (quick) found ?: quickCrf(s.codec, pace) else null
        val cap = if (exact != null) 400_000 else ceiling
        val peak = if (split && s.mode == SizeMode.TARGET_SIZE) kbps else kbps * 3 / 2
        when (s.codec) {
            VideoCodec.H264 -> {
                // Small pictures leave time for a better preset, which reaches the same quality at a higher number.
                val spare = s.effort == Effort.FAST && (s.shortSide in 1..720 || quick)
                addAll(listOf("-c:v", "libx264", "-preset", if (quick) pick(s.effort, if (s.playsEverywhere) "slow" else "medium", "slow", "slower") else if (spare) "fast" else pick(s.effort, "veryfast", "fast", "slow"), "-g", "$gop"))
                // The usual settings spend more on flat areas and on grain than the eye gives back.
                addAll(listOf("-x264-params", if (s.effort == Effort.FAST && !spare) "aq-strength=0.5" else if (quick) "aq-strength=0.2:psy-rd=0.6,0:bframes=6" else "aq-strength=0.4:psy-rd=0.6,0"))
                if (crf) addAll(listOf("-crf", num(tenth(exact ?: strength ?: (35.5 - s.quality * 0.17 + if (spare) 3 else 0)))) + if (exact != null) emptyList() else listOf("-maxrate", "${ceiling}k", "-bufsize", "${ceiling * 2}k"))
                else addAll(listOf("-b:v", "${kbps}k", "-maxrate", "${peak}k", "-bufsize", "${kbps * 2}k"))
                if (pass > 0) addAll(listOf("-pass", "$pass", "-passlogfile", "pass"))
            }
            VideoCodec.H265 -> {
                // At the higher quality that looking the same takes, the slower search pays off sooner.
                val careful = exact != null && s.effort == Effort.BALANCED
                val x = mutableListOf("log-level=error", recipe(if (careful) Effort.SMALLEST else s.effort))
                addAll(listOf("-c:v", "libx265", "-preset", if (careful) "medium" else pick(s.effort, "superfast", "superfast", "slow"), "-g", "$gop"))
                if (crf) {
                    // Each recipe reads this number its own way. These offsets come from measuring all three.
                    addAll(listOf("-crf", num(tenth(exact ?: strength ?: (pick(s.effort, "38.7", "36.7", "37.3").toDouble() - s.quality * 0.17)))))
                    if (exact == null) x += listOf("vbv-maxrate=$ceiling", "vbv-bufsize=${ceiling * 2}")
                } else {
                    addAll(listOf("-b:v", "${kbps}k"))
                    x += listOf("vbv-maxrate=$peak", "vbv-bufsize=${kbps * 2}")
                }
                if (pass > 0) x += listOf("pass=$pass", "stats=pass265.log")
                addAll(listOf("-x265-params", x.joinToString(":")))
                if (tag) addAll(listOf("-tag:v", "hvc1"))
            }
            VideoCodec.AV1 -> {
                // Short groups of pictures keep the quality steady from one picture to the next. With long ones, single pictures turn blocky in fast movement.
                // And dim, soft areas get a little more, or they would smear.
                addAll(listOf("-svtav1-params", "hierarchical-levels=3" + if (quick) ":enable-variance-boost=1:variance-boost-strength=1" else ""))
                if (!split) addAll(listOf("-force_key_frames", "scd_metadata"))
                addAll(listOf("-c:v", "libsvtav1", "-preset", if (pace == Pace.SWIFT) "9" else if (pace == Pace.CAREFUL) "6" else pick(s.effort, "8", "6", "4"), "-g", "$gop"))
                if (exact != null) addAll(listOf("-crf", "${exact.roundToInt()}"))
                else if (crf) addAll(listOf("-crf", "${strength?.roundToInt() ?: (67 + pick(s.effort, "0", "0", "1").toInt() - s.quality * 0.38).roundToInt().coerceIn(10, 63)}", "-maxrate", "${ceiling}k", "-bufsize", "${ceiling * 2}k"))
                else addAll(listOf("-b:v", "${kbps}k"))
            }
            VideoCodec.VP9 -> {
                addAll(listOf("-c:v", "libvpx-vp9", "-row-mt", "1", "-tile-columns", "2", "-deadline", if (s.effort == Effort.FAST) "realtime" else "good",
                    "-cpu-used", pick(s.effort, "7", "4", "2"), "-g", "$gop"))
                if (crf) addAll(listOf("-crf", "${exact?.roundToInt() ?: strength?.roundToInt() ?: (48 - s.quality * 0.3).roundToInt().coerceIn(10, 60)}", "-b:v", "${cap}k"))
                else addAll(listOf("-b:v", "${kbps}k", "-maxrate", "${peak}k", "-bufsize", "${kbps * 2}k"))
                if (pass > 0) addAll(listOf("-pass", "$pass", "-passlogfile", "pass"))
            }
        }
    }

    /** Where Balanced starts. Each looks better than x264 at half the size and strength 28, for less. */
    private fun quickCrf(c: VideoCodec, pace: Pace) = when (c) { VideoCodec.H264 -> 33.0; VideoCodec.H265 -> 31.0; VideoCodec.AV1 -> when (pace) { Pace.CAREFUL -> 45.0; Pace.USUAL -> 47.0; Pace.SWIFT -> 46.0 }; VideoCodec.VP9 -> 42.0 }

    /**
     * Kova's H.265 recipes: the parts of the encoder's slower presets that pay for themselves, without the parts that
     * don't. Each part was measured alone and together with the others, see engine/README.md.
     * Large blocks and finer splits inside them save the most. Full cost comparison of modes comes next. Strong
     * adaptive quantisation and long runs of B-frames cost more than they gave at the qualities people pick here.
     */
    private fun recipe(e: Effort) = pick(e,
        "ctu=64:tu-inter-depth=2:tu-intra-depth=2",
        "ctu=64:tu-inter-depth=2:tu-intra-depth=2:rd=3:aq-mode=2:aq-strength=0.3",
        "bframes=3:b-adapt=0:psy-rdoq=0:aq-mode=2:aq-strength=0.3")

    private fun pick(e: Effort, fast: String, balanced: String, best: String) = when (e) {
        Effort.FAST -> fast
        Effort.BALANCED -> balanced
        Effort.SMALLEST -> best
    }

    // --- sound and subtitles -----------------------------------------------------

    private fun pickAudio(info: MediaInfo, s: Settings, joined: Boolean): List<Int> {
        if (s.removeAudio) return emptyList()
        val usable = info.audio.indices.filter { info.audio[it].decodable }
        if (usable.isEmpty()) return emptyList()
        if (s.audioTrack in usable) return listOf(s.audioTrack)
        // Joining two ranges carries one track.
        return if (s.audioTrack >= 0 || joined) usable.take(1) else usable
    }

    private fun audioFilters(s: Settings): List<String> = buildList {
        if (s.playbackSpeed != 1.0) {
            // One step of atempo only does half to double cleanly. Larger changes are shared out over equal steps.
            val steps = max(1, ceil(abs(log2(s.playbackSpeed))).toInt())
            repeat(steps) { add("atempo=${num(s.playbackSpeed.pow(1.0 / steps))}") }
        }
        if (s.evenOutVolume) add("acompressor=threshold=-24dB:ratio=2.5:knee=6:attack=10:release=300:makeup=2.5")
        // loudnorm works at 192 kHz, so bring it back down.
        if (s.normalizeLoudness) { add("loudnorm=I=${s.targetLufs}:TP=-1.5:LRA=11"); add("aresample=48000") }
    }

    private fun audioArgs(info: MediaInfo, s: Settings, tracks: List<Int>, kbps: Int, chain: List<String>,
                          segments: List<ClosedFloatingPointRange<Double>>, container: Container, copySound: Boolean): List<String> {
        val opus = container == Container.WEBM || s.audioCodec == AudioCodec.OPUS && container != Container.MOV
        val whole = segments.size == 1 && segments[0].start == 0.0 && segments[0].endInclusive >= info.durationSec
        val source = tracks.map { info.audio[it] }
        // Already small enough in the right codec: copying is instant and loses nothing.
        val copy = chain.isEmpty() && whole && s.audioChannels == 0 &&
            if (s.mode == SizeMode.SAME) copySound && source.all { it.codec in untouched(container) }
            else source.all { it.codec == (if (opus) "opus" else "aac") && it.kbps != null && it.kbps <= kbps * 1.05 }
        if (copy) return listOf("-c:a", "copy")
        return buildList {
            val same = s.mode == SizeMode.SAME
            val rate = if (same) max(kbps, 96 * source.maxOf { it.channels }).coerceAtMost(512) else kbps
            addAll(listOf("-c:a", if (opus) "libopus" else "aac", "-b:a", "${rate}k"))
            val channels = when {
                s.audioChannels in 1..2 -> s.audioChannels
                same -> 0
                // Surround at a stereo bitrate sounds poor.
                source.any { it.channels > 2 } && kbps < 256 -> 2
                else -> 0
            }
            if (channels > 0) addAll(listOf("-ac", "$channels"))
            else if (opus && source.any { it.channels > 2 }) addAll(listOf("-mapping_family", "1"))
        }
    }

    /** Sound that this container holds as it is. */
    private fun untouched(c: Container) = when (c) {
        Container.MP4 -> setOf("aac", "mp3", "ac3", "eac3", "opus")
        Container.MOV -> setOf("aac", "mp3", "ac3", "eac3", "pcm_s16le", "pcm_s16be", "pcm_s24le", "pcm_s24be")
        Container.MKV -> setOf("aac", "mp3", "ac3", "eac3", "opus", "vorbis", "flac", "dts", "truehd", "pcm_s16le", "pcm_s24le")
        Container.WEBM -> setOf("opus", "vorbis")
    }

    private fun subtitleArgs(info: MediaInfo, s: Settings, container: Container, possible: Boolean): List<String> {
        val keep = info.subtitles.indices.filter { info.subtitles[it].isText || container == Container.MKV }
        if (!possible || !s.keepSubtitles || keep.isEmpty()) return listOf("-sn")
        return keep.flatMap { listOf("-map", "0:s:$it") } + listOf("-c:s", when (container) {
            Container.MP4, Container.MOV -> "mov_text"
            Container.WEBM -> "webvtt"
            // Matroska can't hold mov_text as it is.
            Container.MKV -> if (keep.any { info.subtitles[it].codec == "mov_text" }) "srt" else "copy"
        })
    }

    companion object {
        const val MIN_VIDEO_KBPS = 60
        const val MAX_FPS = 120.0
        /** The codecs our engine can write with the 10 bits that HDR needs. */
        val HDR_CODECS = setOf(VideoCodec.H265, VideoCodec.AV1)
        const val MIN_SECONDS = 0.1
        const val TRIAL_SECONDS = 2.0
        const val SOFT_FILE = "soft.mkv"
        const val RATING_FILE = "rating.csv"
        private const val EVEN = "settb=AVTB,setpts=N*20000"
        /** Points of VMAF that a video may lose on average and still count as looking the same. */
        const val LOSS = 2.0
        /** How long software may take for a whole video before the chip gets it. */
        const val PATIENCE_SECONDS = 300.0
        const val DB_PER_DOUBLING = 3.0
        /** Quick mode turns to the chip, even at the price of a larger file, when software needs longer than this... */
        const val QUICK_SECONDS = 30.0
        const val CARE_SECONDS = 30.0
        /** ...and longer than this share of the video's own length. */
        const val QUICK_SHARE = 0.8
        /** Kova's file is meant to be this much of what an ordinary compressor makes of the same video, or less. */
        const val BELOW_YARD = 0.84
        /** The same for "Same quality", next to what an ordinary compressor makes at full size. */
        const val SAME_SLACK = 3.5
        const val SAME_BELOW_YARD = 0.92
        const val YARD_FILE = "yard.mkv"
        /** H.265 takes longer than H.264 and plays on fewer devices, so it has to win by a margin. */
        const val WORTH_IT = 0.85
        /** What the chip's file may take of an ordinary compressor's. */
        const val CHIP_PRICE = 0.95
        /** Short samples start with a costly full picture each, so they take more than the same seconds in a whole video. */
        const val SAMPLE_BIAS = 0.8
        val LADDER = listOf(2160, 1440, 1080, 720, 540, 480, 360, 240)

        fun even(v: Int) = max(2, v - v % 2)
        private fun tenth(v: Double) = kotlin.math.round(v * 10) / 10

        /** Plain decimal text. Kotlin switches to 1.0E-5 for small numbers, which ffmpeg filters reject. */
        fun num(v: Double): String {
            val micros = kotlin.math.round(v * 1_000_000).toLong()
            val sign = if (micros < 0) "-" else ""
            val a = kotlin.math.abs(micros)
            val frac = (a % 1_000_000).toString().padStart(6, '0').trimEnd('0')
            return sign + a / 1_000_000 + if (frac.isEmpty()) "" else ".$frac"
        }
    }
}
