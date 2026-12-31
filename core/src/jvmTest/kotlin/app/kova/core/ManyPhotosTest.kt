package app.kova.core

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs every photo below KOVA_PHOTOS through several settings. Files whose name starts with "bad" have to be refused.
 * With KOVA_PHOTOS_OUT set, results are kept there, one folder per setting.
 */
class ManyPhotosTest {
    private val ffmpeg = System.getenv("KOVA_FFMPEG"); private val root = System.getenv("KOVA_PHOTOS")
    private val all = mapOf(
        "small" to PhotoPreset.SMALL.applyTo(PhotoSettings()), "balanced" to PhotoPreset.BALANCED.applyTo(PhotoSettings()), "same" to PhotoPreset.SAME.applyTo(PhotoSettings()),
        "fit" to PhotoPreset.FIT.applyTo(PhotoSettings(targetMb = 0.15)), "jpeg" to PhotoSettings(toJpeg = true), "bare" to PhotoSettings(keepMetadata = false, longSide = 700),
    )

    @Test fun everyPhoto() = runBlocking {
        if (ffmpeg == null || root == null) { println("SKIPPED: set KOVA_FFMPEG and KOVA_PHOTOS"); return@runBlocking }
        val out = System.getenv("KOVA_PHOTOS_OUT")?.let(::File)
        val log = System.getenv("KOVA_PHOTOS_LOG")?.let { File(it).printWriter() }
        fun say(s: String) { println(s); log?.apply { println(s); flush() } }
        val temp = File.createTempFile("photos", "").apply { delete() }
        val tool = PhotoCompressor(ProcessEngine(ffmpeg), JvmFiles(temp))
        val wanted = System.getenv("KOVA_PHOTOS_SETTINGS")?.split(",") ?: all.keys.toList()
        val slots = Semaphore(3); val wrong = AtomicInteger()
        coroutineScope {
            for (f in File(root).walk().filter { it.isFile }.sortedBy { it.length() }) for (name in wanted) launch(Dispatchers.Default) { slots.withPermit {
                val before = f.readBytes(); val label = "${f.name} $name"
                val s = all.getValue(name)
                // JPEGs with unusual colours and see-through WebP always keep their size.
                val fixed = listOf("cmyk", "rgb", "webp-clear", "spatial", "xiaomi", "pug").any { it in f.name }
                try {
                    val start = System.nanoTime()
                    val info = tool.probe(f.path)
                    val r = tool.compress(f.path, s)
                    val ms = (System.nanoTime() - start) / 1_000_000
                    if (f.name.startsWith("bad")) { wrong.incrementAndGet(); say("WRONG $label: a damaged photo was accepted") }
                    val result = tool.probe(r.file)
                    assertEquals(r.width to r.height, result.width to result.height, "size")
                    assertEquals(r.kind, result.kind)
                    if (s.longSide == 0 && name != "fit") assertEquals(info.width to info.height, result.width to result.height, "kept size")
                    if (s.longSide > 0 && info.kind != PhotoKind.HEIC) assertTrue(maxOf(result.width, result.height) <= s.longSide || fixed, "too large")
                    if (name == "fit") assertTrue(r.bytes <= 150_000, "over the limit")
                    if (s.toJpeg) assertTrue(r.kind == PhotoKind.JPEG || r.note != null || "clear" in f.name, "not a JPEG")
                    if (s.keepMetadata) assertEquals(info.hasPlace, result.hasPlace, "place")
                    else assertTrue(!result.hasPlace, "place should be gone")
                    tool.picture(r.file, 300)
                    out?.let { File(it, name).apply { mkdirs() }.let { d -> File(r.file).copyTo(File(d, f.name + "." + r.kind.extension), true) } }
                    say("ok $label ${info.kind} ${info.width}x${info.height} -> ${r.kind} ${r.width}x${r.height} ${info.sizeBytes} ${r.bytes} $ms ms${if (r.pointless) " KEPT" else ""}")
                    File(r.workDir).deleteRecursively()
                } catch (e: CompressionException) {
                    if (f.name.startsWith("bad") || fixed && name == "fit" || listOf("moving", "gif", "tiff", "avif").any { it in f.name }) say("refused $label: ${e.message}")
                    else { wrong.incrementAndGet(); say("WRONG $label: ${e.message} ${e.log.takeLast(300)}") }
                } catch (e: Throwable) { if (e is CancellationException) throw e; wrong.incrementAndGet(); say("WRONG $label: $e ${e.stackTrace.firstOrNull { "kova" in it.className }}") }
                if (!before.contentEquals(f.readBytes())) { wrong.incrementAndGet(); say("WRONG $label: the original was changed") }
            } }
        }
        assertEquals(0, temp.listFiles()?.size ?: 0, "work folders left behind")
        temp.deleteRecursively()
        assertEquals(0, wrong.get())
    }
}
