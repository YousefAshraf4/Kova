package app.kova.core

import kotlin.math.abs
import kotlin.math.roundToInt

/** Reads what `ffmpeg -i <file>` prints. Using ffmpeg itself saves shipping ffprobe. */
object Probe {
    fun args(): List<String> = listOf("-hide_banner", "-nostdin", Tokens.INPUT)

    /** HDR10+ travels inside the frames, so finding it takes decoding one. */
    fun frameArgs(videoIndex: Int): List<String> =
        listOf("-hide_banner", "-nostdin", Tokens.INPUT, "-map", "0:v:$videoIndex", "-frames:v", "1", "-vf", "showinfo", "-f", "null", "-")
    fun hasHdr10Plus(log: String) = "SMPTE2094-40" in log

    private val duration = Regex("""Duration: (\d+):(\d+):(\d+(?:\.\d+)?)""")
    private val totalRate = Regex("""bitrate: (\d+) kb/s""")
    private val stream = Regex("""Stream #0:\d+(?:\[0x[0-9a-f]+])?(?:\((\w+)\))?: (Video|Audio|Subtitle): (.*)""")
    private val size = Regex(""", (\d{2,5})x(\d{2,5})(?: \[SAR (\d+):(\d+)[^]]*])?""")
    private val rate = Regex("""(\d+) kb/s""")
    private val fps = Regex("""([\d.]+)(k?) fps""")
    private val tbr = Regex("""([\d.]+)(k?) tbr""")
    private val dolby = Regex("""DOVI configuration record:.* profile: (\d+),.*compatibility id: (\d+)""")
    private val rotation = Regex("""rotation of (-?[\d.]+) degrees""")

    fun parse(log: String, sizeBytes: Long): MediaInfo {
        // Only the input section. A later "Output #0" repeats the same stream lines.
        val lines = log.substringBefore("Output #0").lines()
        val seconds = lines.firstNotNullOfOrNull { duration.find(it) }?.let { m ->
            val (h, min, s) = m.destructured
            h.toInt() * 3600 + min.toInt() * 60 + s.toDouble()
        } ?: 0.0

        val audio = mutableListOf<AudioStream>()
        val subs = mutableListOf<SubtitleStream>()
        var video: String? = null
        var videoSeen = 0
        var videoIndex = 0
        var turn = 0.0
        var inVideo = false
        var vision: Pair<Int, Int>? = null

        for (line in lines) {
            val m = stream.find(line)
            if (m != null) {
                val (lang, kind, rest) = m.destructured
                inVideo = false
                when (kind) {
                    "Video" -> {
                        if (video == null && "attached pic" !in rest && size.containsMatchIn(rest)) {
                            video = rest; videoIndex = videoSeen; inVideo = true
                        }
                        videoSeen++
                    }
                    "Audio" -> audio += AudioStream(
                        codec = codecName(rest),
                        kbps = rate.find(rest)?.groupValues?.get(1)?.toInt(),
                        channels = channels(rest),
                        language = lang.takeIf { it.isNotEmpty() && it != "und" },
                        decodable = codecName(rest) != "none",
                    )
                    "Subtitle" -> subs += SubtitleStream(codecName(rest), lang.takeIf { it.isNotEmpty() && it != "und" })
                }
            } else if (inVideo) {
                rotation.find(line)?.let { turn = it.groupValues[1].toDouble() }
                dolby.find(line)?.let { vision = it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            }
        }

        val v = video ?: throw CompressionException("No video found in this file", log)
        val dims = size.find(v)!!.groupValues
        var w = dims[1].toInt()
        var h = dims[2].toInt()
        val sarNum = dims[3].toIntOrNull() ?: 1
        val sarDen = dims[4].toIntOrNull() ?: 1
        val square = sarNum == sarDen || sarNum == 0 || sarDen == 0 ||
            // Rounding when the video was made smaller. Correcting that would blur every pixel to win or lose one column.
            kotlin.math.abs(w.toDouble() * sarNum / sarDen - w) < 2.0
        if (!square) w = (w.toDouble() * sarNum / sarDen).roundToInt()
        if (abs(turn) % 180 in 45.0..135.0) w = h.also { h = w }

        val frameRate = (number(fps, v) ?: number(tbr, v) ?: 30.0).let { if (it < 1 || it > 1000) 30.0 else it }
        val overall = lines.firstNotNullOfOrNull { totalRate.find(it) }?.groupValues?.get(1)?.toInt()
            ?: if (seconds > 0) (sizeBytes * 8 / 1000 / seconds).toInt() else 0
        val videoRate = rate.find(v)?.groupValues?.get(1)?.toInt()
            ?: (overall - audio.sumOf { it.kbps ?: 0 }).coerceAtLeast(overall / 2)

        return MediaInfo(
            durationSec = seconds, sizeBytes = sizeBytes, width = w, height = h, squarePixels = square,
            fps = frameRate, videoCodec = codecName(v), videoKbps = videoRate, videoIndex = videoIndex,
            hdrTransfer = listOf("smpte2084", "arib-std-b67").firstOrNull { it in v },
            audio = audio, subtitles = subs, dolbyProfile = vision?.first, dolbyBase = vision?.second ?: 0,
            deep = Regex("p1[0-6][lb]e").containsMatchIn(v),
        )
    }

    private fun codecName(rest: String) = rest.takeWhile { it.isLetterOrDigit() || it == '_' }.lowercase()
    private fun number(r: Regex, s: String) = r.find(s)?.let { it.groupValues[1].toDouble() * if (it.groupValues[2] == "k") 1000 else 1 }
    private fun channels(rest: String) = when {
        "mono" in rest -> 1
        "stereo" in rest -> 2
        "7.1" in rest -> 8
        "5.1" in rest -> 6
        else -> Regex("""(\d+) channels""").find(rest)?.groupValues?.get(1)?.toInt() ?: 2
    }
}
