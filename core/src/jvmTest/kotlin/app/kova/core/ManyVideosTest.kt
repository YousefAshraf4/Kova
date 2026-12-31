package app.kova.core

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/**
 * Compresses every video in the folder KOVA_MANY, made by engine/make-many-media.sh, with several settings.
 * Every result has to open, decode without errors from start to end, and have the promised size and length.
 * KOVA_MANY_LOG names a file that gets one line per result.
 */
class ManyVideosTest {
    private val ffmpeg = System.getenv("KOVA_FFMPEG") ?: "ffmpeg"
    /** Files without a usable picture. These have to be refused with a message. */
    private val hopeless = setOf("empty.mp4", "text.mp4", "only-sound.m4a")
    private val jobs = listOf(
        "quick" to Preset.BALANCED.applyTo(Settings()), "quick-chip" to Preset.BALANCED.applyTo(Settings()),
        "quality" to Settings(), "small" to Preset.SMALL.applyTo(Settings()), "same" to Preset.SAME.applyTo(Settings()),
        "slower" to Settings(effort = Effort.BALANCED), "best" to Settings(effort = Effort.SMALLEST),
        "limit" to Settings(mode = SizeMode.TARGET_SIZE, targetMb = 0.4), "av1" to Settings(autoCodec = false, codec = VideoCodec.AV1),
        "webm" to Settings(container = Container.WEBM, codec = VideoCodec.VP9, autoCodec = false), "mkv" to Settings(container = Container.MKV),
        // Software encoders that are told a bitrate, as video chips are.
        "chip" to Settings(), "same-chip" to Preset.SAME.applyTo(Settings()), "same-balanced" to Preset.SAME.applyTo(Settings(effort = Effort.BALANCED)),
        "same-h264" to Preset.SAME.applyTo(Settings(autoCodec = false, codec = VideoCodec.H264)), "same-best" to Preset.SAME.applyTo(Settings(effort = Effort.SMALLEST)),
    )

    @Test fun everyVideoWorks() {
        val all = File(System.getenv("KOVA_MANY") ?: return println("skipped")).listFiles()!!.filter { it.isFile }.sorted()
        val root = java.nio.file.Files.createTempDirectory("many").toFile()
        val log = System.getenv("KOVA_MANY_LOG")?.let(::File)?.also { it.delete() }
        val wanted = System.getenv("KOVA_MANY_JOBS")?.split(",")
        val problems = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val done = AtomicInteger()
        val turn = kotlinx.coroutines.sync.Semaphore(3)
        runBlocking(Dispatchers.IO) {
            for (f in all) for ((name, s) in jobs) if (wanted == null || name in wanted) launch { turn.withPermit {
                val files = JvmFiles(File(root, "${f.name}-$name").also { it.mkdirs() })
                val line = try {
                    val c = Compressor(ProcessEngine(ffmpeg, if (name.endsWith("chip")) Hardware(playsAv1 = true, decoders = mapOf("h264" to "h264", "hevc" to "hevc", "vp9" to "vp9"), encoders = mapOf(VideoCodec.H265 to ChipEncoder("libx265", tenBit = true), VideoCodec.H264 to ChipEncoder("libx264"))) else Hardware(playsAv1 = true)), files, if (name.endsWith("-chip")) 0.0 else null)
                    val info = c.probe(f.path, f.length())
                    val t = System.nanoTime()
                    val r = c.compress(f.path, info, s)
                    val seconds = (System.nanoTime() - t) / 1e9
                    if (r.files.isEmpty()) {
                        if (!r.pointless) problems += "${f.name} $name: no result"
                        synchronized(done) { log?.appendText("${f.name}\t$name\tkept\t${info.sizeBytes}\n") }
                        done.incrementAndGet(); return@withPermit
                    }
                    val out = c.probe(r.files[0], r.bytes)
                    val all = ProcessEngine(ffmpeg).run(r.files[0], listOf("-hide_banner", "-nostdin", "-xerror", "-v", "error", Tokens.INPUT, "-f", "null", "-"), r.workDir, 60) {}
                    if (all.exitCode != 0 || all.log.isNotBlank()) problems += "${f.name} $name: does not decode cleanly: ${all.log.take(300)}"
                    if (out.width != r.plan.width || out.height != r.plan.height) problems += "${f.name} $name: ${out.width}x${out.height}, planned ${r.plan.width}x${r.plan.height}"
                    val length = r.endsAt ?: r.plan.outputSeconds
                    if ((r.endsAt != null) != (f.name == "cut-off.mkv")) problems += "${f.name} $name: damage noticed: ${r.endsAt}"
                    if (kotlin.math.abs(out.durationSec - length) > maxOf(0.5, info.durationSec * 0.05)) problems += "${f.name} $name: ${out.durationSec} s, planned $length s"
                    if (r.plan.limitBytes?.let { r.bytes > it } == true) problems += "${f.name} $name: over the limit"
                    if (out.audio.size != info.audio.count { it.decodable }) problems += "${f.name} $name: ${out.audio.size} sound tracks of ${info.audio.size}"
                    if (f.name in hopeless) problems += "${f.name} $name: should have been refused"
                    "ok\t${info.sizeBytes}\t${r.bytes}\t${"%.1f".format(seconds)}\t${r.pointless}"
                } catch (e: CompressionException) {
                    if (f.name !in hopeless) problems += "${f.name} $name: ${e.message} ${e.log.takeLast(400)}"
                    "refused\t${e.message}"
                } catch (e: Exception) { problems += "${f.name} $name: $e"; "crashed\t$e" }
                synchronized(done) { log?.appendText("${f.name}\t$name\t$line\n") }
                done.incrementAndGet()
            } }
        }
        root.deleteRecursively()
        println("${done.get()} runs, ${problems.size} problems\n" + problems.sorted().joinToString("\n"))
        assertTrue(problems.isEmpty(), problems.sorted().joinToString("\n"))
    }
}
