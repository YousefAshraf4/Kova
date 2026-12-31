package app.kova

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.kova.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object Native {
    init { System.loadLibrary("launcher") }
    external fun start(args: Array<String>, env: Array<String>, dir: String, fds: IntArray): IntArray
    external fun waitFor(pid: Int): Int
    external fun kill(pid: Int)
    /** Freezes a process where it is, or lets it go on. */
    external fun hold(pid: Int, on: Boolean)
    const val FIRST_FD = 10
}

class AndroidEngine(private val context: Context, private val copies: File, private val originals: Originals) : Engine {
    private val program = context.applicationInfo.nativeLibraryDir + "/libffmpeg.so"
    private val copied = ConcurrentHashMap<String, File>()

    init { copies.deleteRecursively(); copies.mkdirs() }

    override val hardware: Hardware by lazy {
        val found = mutableMapOf<VideoCodec, ChipEncoder>()
        for ((codec, mime, name) in listOf(
            Triple(VideoCodec.H264, "video/avc", "h264_mediacodec"),
            Triple(VideoCodec.H265, "video/hevc", "hevc_mediacodec"),
            Triple(VideoCodec.AV1, "video/av01", "av1_mediacodec"),
        )) {
            val abilities = encoder(mime)?.getCapabilitiesForType(mime) ?: continue
            val limits = abilities.videoCapabilities ?: continue
            // HEVC and AV1 both number their 10-bit profile 2.
            val tenBit = codec != VideoCodec.H264 && MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 in abilities.profileLevels.map { it.profile } &&
                COLOR_P010 in abilities.colorFormats
            // Generous on purpose: a chip that refuses a shape fails at once, and software takes over.
            found[codec] = ChipEncoder(name, maxOf(limits.supportedWidths.upper, limits.supportedHeights.upper), limits.bitrateRange.upper / 1000, tenBit)
        }
        Hardware(found, playsDeep = playsDeep(), decoders = decoders(), playsAv1 = playsAv1())
    }

    /** Only counts the chip. Software players manage AV1 too, but warm up the phone and stutter. */
    private fun playsAv1() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c -> !c.isEncoder && (c.isHardwareAccelerated || BuildConfig.DEBUG) && c.supportedTypes.any { it.equals("video/av01", true) } }

    /** Only a decoder in the chip plays large videos with 10 bits per colour smoothly. Nearly every phone since 2017 has one. */
    private fun playsDeep() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
        !c.isEncoder && (c.isHardwareAccelerated || BuildConfig.DEBUG) && c.supportedTypes.any { it.equals("video/hevc", true) } &&
            c.getCapabilitiesForType("video/hevc").profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
    }

    /** Reading the original is a quarter to a third of the work, and the chip does it for next to nothing. */
    private fun decoders() = listOf("h264" to "video/avc", "hevc" to "video/hevc", "vp9" to "video/x-vnd.on2.vp9", "av1" to "video/av01").filter { (_, mime) ->
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c -> !c.isEncoder && !c.isAlias && (c.isHardwareAccelerated || BuildConfig.DEBUG) && c.supportedTypes.any { it.equals(mime, true) } }
    }.associate { (codec, _) -> codec to "${codec}_mediacodec" }

    private companion object { const val COLOR_P010 = 54 }

    /** Debug builds accept a software MediaCodec, so the emulator exercises the same path. */
    private fun encoder(mime: String): MediaCodecInfo? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { c ->
        c.isEncoder && !c.isAlias && (c.isHardwareAccelerated || BuildConfig.DEBUG) && c.supportedTypes.any { it.equals(mime, true) }
    }

    override suspend fun read(source: String): ByteArray = withContext(Dispatchers.IO) {
        try {
            if (source.startsWith("/")) File(source).readBytes()
            else ParcelFileDescriptor.AutoCloseInputStream(originals.open(source)).use { it.readBytes() }
        } catch (e: SecurityException) { throw CompressionException("The app can't open this file any more. Add it again.")
        } catch (e: java.io.FileNotFoundException) { throw CompressionException("This file was moved or deleted") }
    }

    override suspend fun open(source: String): Reader = withContext(Dispatchers.IO) {
        val path = if (source.startsWith("/")) source else copied[source]?.path
        if (path != null) return@withContext ChannelReader(java.io.FileInputStream(path).channel)
        val fd = originals.open(source)
        if (seekable(fd)) ChannelReader(java.io.FileInputStream(fd.fileDescriptor).channel) { fd.close() }
        else ChannelReader(java.io.FileInputStream(copy(source, fd)).channel)
    }

    override suspend fun run(source: String, args: List<String>, workDir: String, stallSeconds: Int, onLine: (String) -> Unit): RunResult = withContext(Dispatchers.IO) {
        currentCoroutineContext()[Gate]?.pass()
        val open = mutableListOf<ParcelFileDescriptor>()
        try {
            val command = mutableListOf(program)
            for (a in args) {
                if (a != Tokens.INPUT) { command += a; continue }
                val path = if (source.startsWith("/")) source else copied[source]?.path
                if (path != null) { command += listOf("-i", path); continue }
                val fd = originals.open(source)
                if (seekable(fd)) {
                    // One per input: two inputs sharing a descriptor would share its position too.
                    command += listOf("-fd", "${Native.FIRST_FD + open.size}", "-i", "fd:")
                    open += fd
                } else command += listOf("-i", copy(source, fd).path)
            }
            val started = Native.start(command.toTypedArray(), arrayOf("TMPDIR=$workDir", "HOME=$workDir"), workDir, open.map { it.fd }.toIntArray())
            val pid = started[0]
            if (pid <= 0) throw CompressionException("Couldn't start the compression engine (error ${-pid})")
            followChild(
                ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(started[1])),
                ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(started[2])),
                stallSeconds, { Native.kill(pid) }, { Native.hold(pid, it) }, { Native.waitFor(pid) }, onLine,
            )
        } catch (e: SecurityException) { throw CompressionException("The app can't open this file any more. Add it again.")
        } catch (e: java.io.FileNotFoundException) { throw CompressionException("This file was moved or deleted")
        } finally { open.forEach { runCatching { it.close() } } }
    }

    private fun seekable(fd: ParcelFileDescriptor) = try { Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET); true } catch (e: ErrnoException) { false }

    /** Some cloud apps only stream. MP4 needs jumping around, so those are copied once. */
    private fun copy(source: String, fd: ParcelFileDescriptor): File {
        val file = File.createTempFile("source", null, copies)
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { i -> file.outputStream().use { i.copyTo(it, 1 shl 20) } }
        copied[source] = file
        return file
    }

    fun forget(source: String) { copied.remove(source)?.delete() }
}
