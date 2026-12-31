package app.kova.core

import kotlinx.serialization.Serializable

enum class VideoCodec(val label: String, val hint: String) {
    H264("H.264", "Plays everywhere"),
    H265("H.265", "Smaller files, keeps HDR, plays on most devices"),
    AV1("AV1", "Smallest files, keeps HDR, plays on newer devices only"),
    VP9("VP9", "Good for the web"),
}

enum class Container(val label: String, val extension: String, val mime: String, val codecs: Set<VideoCodec>) {
    MP4("MP4", "mp4", "video/mp4", setOf(VideoCodec.H264, VideoCodec.H265, VideoCodec.AV1, VideoCodec.VP9)),
    MKV("MKV", "mkv", "video/x-matroska", VideoCodec.entries.toSet()),
    MOV("MOV", "mov", "video/quicktime", setOf(VideoCodec.H264, VideoCodec.H265)),
    WEBM("WebM", "webm", "video/webm", setOf(VideoCodec.AV1, VideoCodec.VP9));

    val isMov get() = this == MP4 || this == MOV
}

/** How much time to spend. FAST uses the device's video chip when it has one. */
enum class Effort(val label: String, val hint: String) {
    FAST("Fast", "Quick, and already small. The video chip only helps when your device is slow"),
    BALANCED("Balanced", "Smaller files. Very long videos may still use the video chip"),
    SMALLEST("Best", "The smallest files. Takes about three times as long as Balanced"),
}

enum class SizeMode {
    QUALITY, TARGET_SIZE, BITRATE,
    /**
     * Small and quick, and good to look at on a phone. Lowers the resolution by a third to a half, and tries on
     * the video itself which encoder makes it smallest and whether the video chip can help.
     */
    QUICK,
    /** As small as it gets without looking any different. Kova measures each file to find out how small that is. */
    SAME,
}

enum class AudioCodec(val label: String) { AUTO("Auto"), AAC("AAC"), OPUS("Opus") }

@Serializable
data class Settings(
    val mode: SizeMode = SizeMode.QUALITY,
    /** 0 (tiny) to 100 (nearly lossless). */
    val quality: Int = 50,
    val targetMb: Double = 16.0,
    val videoKbps: Int = 2500,
    /** Used as it is when [autoCodec] is off. */
    val codec: VideoCodec = VideoCodec.H264,
    /** Lets the planner pick: H.265 for size and HDR, H.264 when it has to play everywhere. */
    val autoCodec: Boolean = true,
    /** The result must play on anything, even if it gets larger. */
    val playsEverywhere: Boolean = false,
    val container: Container = Container.MP4,
    val effort: Effort = Effort.FAST,
    /** Longest allowed short side in pixels (1080 means 1080p). 0 keeps the original, or in [SizeMode.QUICK] leaves it to the app. */
    val shortSide: Int = 0,
    /** Frame rate cap. 0 keeps the original. */
    val maxFps: Int = 0,
    val removeAudio: Boolean = false,
    val audioCodec: AudioCodec = AudioCodec.AUTO,
    val audioKbps: Int = 128,
    /** 0 keeps the original layout, 1 mono, 2 stereo. */
    val audioChannels: Int = 0,
    /** -1 keeps every track. */
    val audioTrack: Int = -1,
    val normalizeLoudness: Boolean = false,
    val targetLufs: Int = -16,
    val evenOutVolume: Boolean = false,
    val playbackSpeed: Double = 1.0,
    /** Clockwise: 0, 90, 180 or 270. */
    val rotation: Int = 0,
    /** Keeps HDR where the codec can hold it. Otherwise colours are converted for ordinary screens. */
    val keepHdr: Boolean = true,
    val keepSubtitles: Boolean = true,
    val keepMetadata: Boolean = true,
    val webOptimized: Boolean = true,
    /** 0 writes a single file. */
    val splitSeconds: Int = 0,
    /** Cut from every video that has no trim of its own. */
    val cutStart: Double = 0.0,
    val cutEnd: Double = 0.0,
    val suffix: String = "_small",
) {
    /** Resolves choices that can't go together, so the UI and the engine always agree. */
    fun normalized(): Settings {
        // The container leads while the codec is automatic, and follows once it was picked by hand.
        val c = if (autoCodec || codec in container.codecs) container else Container.MP4
        return copy(
            container = c,
            codec = if (codec in c.codecs) codec else VideoCodec.AV1,
            quality = quality.coerceIn(0, 100),
            targetMb = targetMb.coerceIn(0.5, 100_000.0),
            videoKbps = videoKbps.coerceIn(50, 200_000),
            audioKbps = audioKbps.coerceIn(24, 512),
            playbackSpeed = playbackSpeed.coerceIn(0.25, 4.0),
            targetLufs = targetLufs.coerceIn(-30, -5),
            shortSide = if (shortSide <= 0) 0 else shortSide.coerceIn(120, 4320),
            splitSeconds = splitSeconds.coerceAtLeast(0),
            cutStart = cutStart.coerceAtLeast(0.0),
            cutEnd = cutEnd.coerceAtLeast(0.0),
        )
    }
}

enum class Preset(val label: String, val hint: String) {
    BALANCED("Balanced", "Fast and small, and still sharp on a phone. 1080p becomes 720p, 4K becomes 1080p"),
    SAME("Same quality", "Original resolution, no visible difference. Larger, and takes longer"),
    SMALL("Small", "Tiny files for chat that play on every phone, old ones too"),
    FIT("Fit to size", "Hit an exact limit"),
    CUSTOM("Custom", "Your own settings");

    fun applyTo(s: Settings): Settings = when (this) {
        SMALL -> s.copy(mode = SizeMode.QUICK, shortSide = 0, maxFps = 30, audioKbps = 96, playsEverywhere = true)
        BALANCED -> s.copy(mode = SizeMode.QUICK, shortSide = 0, maxFps = 0, audioKbps = 128, playsEverywhere = false)
        SAME -> s.copy(mode = SizeMode.SAME, shortSide = 0, maxFps = 0, audioKbps = 256, playsEverywhere = false)
        FIT -> s.copy(mode = SizeMode.TARGET_SIZE, shortSide = 0, maxFps = 0, audioKbps = 128, playsEverywhere = true)
        CUSTOM -> s
    }

    companion object {
        /** The preset that these settings correspond to, whatever was changed elsewhere. */
        fun of(s: Settings): Preset = when {
            s.mode == SizeMode.TARGET_SIZE -> FIT
            else -> listOf(SAME, BALANCED, SMALL).firstOrNull { it.applyTo(s) == s } ?: CUSTOM
        }
    }
}

data class SizeLimit(val label: String, val mb: Double)

val SIZE_LIMITS = listOf(
    SizeLimit("Discord", 10.0),
    SizeLimit("WhatsApp", 16.0),
    SizeLimit("Email", 20.0),
    SizeLimit("50 MB", 50.0),
    SizeLimit("100 MB", 100.0),
)

/** Fractions of the upright frame, before any rotation the user adds. */
@Serializable
data class Crop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val isFull get() = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f
}

/** Changes that belong to one video. */
@Serializable
data class Edit(
    val start: Double? = null,
    val end: Double? = null,
    /** false keeps start..end, true removes it. */
    val removeSelection: Boolean = false,
    val crop: Crop? = null,
) {
    val hasTrim get() = start != null || end != null
    val isEmpty get() = !hasTrim && (crop == null || crop.isFull)
}

data class AudioStream(val codec: String, val kbps: Int?, val channels: Int, val language: String?, val decodable: Boolean = true)
data class SubtitleStream(val codec: String, val language: String?) {
    val isText get() = codec in setOf("mov_text", "subrip", "srt", "ass", "ssa", "webvtt", "text")
}

const val DOLBY = "Dolby Vision"

data class MediaInfo(
    val durationSec: Double,
    val sizeBytes: Long,
    /** Upright size, with rotation and non-square pixels applied. */
    val width: Int,
    val height: Int,
    val squarePixels: Boolean,
    val fps: Double,
    val videoCodec: String,
    val videoKbps: Int,
    /** Position among the video streams, which skips cover art. */
    val videoIndex: Int,
    /** `smpte2084`, `arib-std-b67` or null. */
    val hdrTransfer: String?,
    val audio: List<AudioStream>,
    val subtitles: List<SubtitleStream>,
    val hdr10Plus: Boolean = false,
    /** Dolby Vision profile, and which ordinary format its picture also works as: 0 means none. */
    val dolbyProfile: Int? = null,
    val dolbyBase: Int = 0,
    /** More than 8 bits per colour. HDR always has them, and some ordinary videos do. */
    val deep: Boolean = false,
) {
    val hdrName get() = when {
        hdrTransfer == null -> null
        dolbyProfile != null -> DOLBY
        hdrTransfer == "arib-std-b67" -> "HLG"
        hdr10Plus -> "HDR10+"
        else -> "HDR10"
    }
    val shortSide get() = minOf(width, height)
}

class CompressionException(message: String, val log: String = "") : Exception(message)
