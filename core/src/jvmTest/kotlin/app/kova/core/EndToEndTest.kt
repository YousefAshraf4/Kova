package app.kova.core

import kotlinx.coroutines.*
import java.io.File
import kotlin.math.abs
import kotlin.test.*

/**
 * Runs the real ffmpeg on real files. Skipped unless KOVA_MEDIA names a folder made by
 * engine/make-test-media.sh. KOVA_FFMPEG picks another ffmpeg.
 */
class EndToEndTest {
    private val media = System.getenv("KOVA_MEDIA")?.let(::File)
    private val ffmpeg = System.getenv("KOVA_FFMPEG") ?: "ffmpeg"
    private val root = java.nio.file.Files.createTempDirectory("e2e").toFile()
    private val files = JvmFiles(root)
    private val engine = ProcessEngine(ffmpeg)
    private val compressor = Compressor(engine, files)

    @AfterTest fun clean() { root.deleteRecursively() }

    private fun check(name: String, settings: Settings, edit: Edit = Edit(), verify: (MediaInfo, Compressed, List<MediaInfo>) -> Unit) {
        val file = File(media ?: return println("skipped"), name)
        runBlocking {
            val info = compressor.probe(file.path, file.length())
            val fractions = mutableListOf<Double>()
            val r = compressor.compress(file.path, info, settings, edit) { if (it.note == null) fractions += it.fraction }
            val outs = r.files.map { compressor.probe(it, File(it).length()) }
            println("$name ${settings.codec} ${settings.mode}: ${bytes(info.sizeBytes)} -> ${bytes(r.bytes)} (estimate ${bytes(r.plan.estimatedBytes)}) ${outs[0].width}x${outs[0].height}")
            assertEquals(fractions.sorted(), fractions, "progress went backwards")
            assertTrue(outs.all { it.width == r.plan.width && it.height == r.plan.height }, "planned ${r.plan.width}x${r.plan.height}, got ${outs[0].width}x${outs[0].height}")
            verify(info, r, outs)
            files.delete(r.workDir)
        }
        assertEquals(0, root.list()?.size ?: 0, "left files behind")
    }

    private fun near(a: Double, b: Double, by: Double = 0.25) = assertTrue(abs(a - b) <= by, "$a is not near $b")

    @Test fun presets() { for (p in listOf(Preset.SMALL, Preset.BALANCED, Preset.SAME)) check("bbb.mp4", p.applyTo(Settings())) { i, r, o ->
        assertTrue(r.bytes < i.sizeBytes); assertFalse(r.pointless); near(o[0].durationSec, i.durationSec) } }

    @Test fun h265() = check("bbb.mp4", Settings(autoCodec = false, codec = VideoCodec.H265)) { _, _, o -> assertEquals("hevc", o[0].videoCodec) }
    @Test fun vp9() = check("bbb.mp4", Settings(autoCodec = false, codec = VideoCodec.VP9, container = Container.WEBM)) { _, _, o -> assertEquals("vp9", o[0].videoCodec); assertEquals("opus", o[0].audio[0].codec) }
    @Test fun av1() = check("bbb.mp4", Settings(autoCodec = false, codec = VideoCodec.AV1)) { _, _, o -> assertEquals("av1", o[0].videoCodec) }

    @Test fun fitsUnderTheLimit() { for (e in Effort.entries) for (mb in listOf(1.0, 0.5)) check("bbb.mp4", Settings(mode = SizeMode.TARGET_SIZE, targetMb = mb, effort = e)) { _, r, _ ->
        assertTrue(r.bytes <= mb * 1e6, "${r.bytes}"); assertTrue(r.bytes > mb * 1e6 * 0.7, "wasted: ${r.bytes}") } }
    @Test fun fitsUnderTheLimitH265() = check("bbb.mp4", Settings(mode = SizeMode.TARGET_SIZE, targetMb = 0.7, effort = Effort.BALANCED, autoCodec = false, codec = VideoCodec.H265)) { _, r, _ -> assertTrue(r.bytes <= 700_000) }
    @Test fun fitsUnderTheLimitVp9() = check("bbb.mp4", Settings(mode = SizeMode.TARGET_SIZE, targetMb = 0.7, effort = Effort.BALANCED, autoCodec = false, codec = VideoCodec.VP9)) { _, r, _ -> assertTrue(r.bytes <= 700_000) }

    @Test fun rotatedPhoneVideoStaysUpright() = check("rot.mp4", Settings(shortSide = 360)) { _, _, o -> assertEquals(360, o[0].width); assertTrue(o[0].height > 600) }
    @Test fun cropAndTurn() = check("rot.mp4", Settings(rotation = 90), Edit(crop = Crop(0f, .25f, 1f, .75f))) { i, _, o ->
        near(o[0].width.toDouble(), i.height / 2.0, 2.0); near(o[0].height.toDouble(), i.width.toDouble(), 2.0) }
    @Test fun trim() = check("bbb.mp4", Settings(), Edit(start = 2.0, end = 5.0)) { _, _, o -> near(o[0].durationSec, 3.0) }
    @Test fun cutOutTheMiddle() = check("bbb.mp4", Settings(), Edit(start = 2.0, end = 5.0, removeSelection = true)) { i, _, o -> near(o[0].durationSec, i.durationSec - 3); assertEquals(1, o[0].audio.size) }
    @Test fun batchCut() = check("bbb.mp4", Settings(cutStart = 1.0, cutEnd = 2.0)) { i, _, o -> near(o[0].durationSec, i.durationSec - 3) }
    @Test fun speedUpAndSlowDown() { for (v in listOf(4.0, 0.25)) check("bbb.mp4", Settings(playbackSpeed = v, shortSide = 240), Edit(end = 4.0)) { _, _, o -> near(o[0].durationSec, 4.0 / v, 0.4) } }
    @Test fun split() = check("bbb.mp4", Settings(splitSeconds = 3)) { i, r, o -> assertEquals(3, r.files.size); near(o[0].durationSec, 3.0); near(o.sumOf { it.durationSec }, i.durationSec, 0.5) }
    @Test fun splitWithLimitAppliesToEachPart() = check("bbb.mp4", Settings(splitSeconds = 3, mode = SizeMode.TARGET_SIZE, targetMb = 0.5)) { _, r, _ -> assertTrue(r.files.all { File(it).length() <= 500_000 }) }

    /** What each kind of HDR turns into. The Dolby and HDR10+ clips are optional, see make-test-media.sh. */
    @Test fun hdrIsKept() {
        for ((name, kind) in listOf("hdr" to "HLG", "hlg" to "HLG", "hdr10plus" to "HDR10+", "dolby81" to "Dolby Vision", "dolby84" to "Dolby Vision")) {
            if (!File(media ?: return, "$name.mp4").exists()) continue
            for (codec in listOf(null, VideoCodec.AV1)) for (effort in listOf(Effort.FAST, Effort.BALANCED)) {
                val s = Settings(shortSide = 480, effort = effort).let { if (codec == null) it else it.copy(autoCodec = false, codec = codec) }
                check("$name.mp4", s) { i, r, o ->
                    println("  $kind, $codec, $effort -> ${o[0].hdrName}")
                    assertEquals(kind, i.hdrName); assertEquals(r.plan.hdr, o[0].hdrName); assertEquals(kind, o[0].hdrName); assertEquals(i.hdrTransfer, o[0].hdrTransfer)
                    if (kind == "Dolby Vision") assertEquals(i.dolbyBase, o[0].dolbyBase)
                }
            }
        }
    }
    @Test fun hdrKeepsItsBaseInMkv() {
        if (File(media ?: return, "dolby84.mp4").exists()) check("dolby84.mp4", Settings(container = Container.MKV)) { _, r, o -> assertEquals("HLG", o[0].hdrName); assertEquals("HLG", r.plan.hdr) }
    }
    @Test fun dolbyWithoutABaseIsRefused() {
        val f = File(media ?: return, "dolby5.mp4").takeIf { it.exists() } ?: return
        runBlocking { val i = compressor.probe(f.path, f.length()); assertFailsWith<CompressionException> { compressor.plan(i, Settings(), Edit()) } }
    }

    /** A software encoder stands in for the chip: it is told a bitrate, like a chip, and reaches the same code. */
    @Test fun chipBitrateFitsTheVideo() {
        for ((name, codec, encoder) in listOf(Triple("bbb.mp4", VideoCodec.H264, "libx264"), Triple("hdr.mp4", VideoCodec.H265, "libx265"))) {
            val f = File(media ?: return, name)
            val planner = Planner(Hardware(mapOf(codec to ChipEncoder(encoder, tenBit = true))))
            val c = Compressor(ProcessEngine(ffmpeg, Hardware(mapOf(codec to ChipEncoder(encoder, tenBit = true)))), files)
            runBlocking {
                val info = c.probe(f.path, f.length())
                val s = Settings(autoCodec = false, codec = codec)
                val guess = planner.plan(info, s).videoKbps
                val r = c.compress(f.path, info, s)
                println("$name guess $guess, used ${r.plan.videoKbps}, chip ${r.plan.usesHardware}")
                // The trial has to change something. The stand-in is as good as software, so it may lose to it.
                assertTrue(!r.plan.usesHardware || r.plan.videoKbps != guess)
                files.delete(r.workDir)
            }
        }
    }

    @Test fun hdrBecomesSdr() = check("hdr.mp4", Settings(playsEverywhere = true)) { i, _, o -> assertEquals("arib-std-b67", i.hdrTransfer); assertNull(o[0].hdrTransfer) }
    @Test fun wideningPixels() = check("sar.mp4", Settings()) { _, _, o -> assertEquals(768, o[0].width); assertTrue(o[0].squarePixels) }
    @Test fun tracksAndSubtitles() {
        check("multi.mkv", Settings()) { _, _, o -> assertEquals(2, o[0].audio.size); assertEquals("ara", o[0].audio[1].language); assertEquals("mov_text", o[0].subtitles.single().codec) }
        check("multi.mkv", Settings(audioTrack = 1, keepSubtitles = false, container = Container.MKV)) { _, _, o -> assertEquals("ara", o[0].audio.single().language); assertEquals(0, o[0].subtitles.size) }
    }
    @Test fun noSound() = check("bbb.mp4", Settings(removeAudio = true)) { _, _, o -> assertEquals(0, o[0].audio.size) }
    @Test fun soundTools() = check("bbb.mp4", Settings(normalizeLoudness = true, evenOutVolume = true, audioChannels = 1)) { _, _, o -> assertEquals(1, o[0].audio[0].channels) }

    @Test fun dateAndPlace() { for (keep in listOf(true, false)) check("bbb.mp4", Settings(keepMetadata = keep)) { _, r, _ ->
        val log = runBlocking { engine.run(r.files[0], Probe.args(), root.path, 30) {}.log }
        assertEquals(keep, "2024-05-06T07:08:09" in log, log); assertEquals(keep, "+30.0444+031.2357" in log, log) } }

    @Test fun beforeAndAfterSample() {
        val f = File(media ?: return, "bbb.mp4")
        runBlocking {
            val info = compressor.probe(f.path, f.length())
            for (s in listOf(Settings(), Settings(mode = SizeMode.TARGET_SIZE, targetMb = 1.0))) {
                val r = compressor.sample(f.path, info, s, Edit(crop = Crop(0f, 0f, .5f, 1f)))
                val a = javax.imageio.ImageIO.read(r.before.inputStream()); val b = javax.imageio.ImageIO.read(r.after.inputStream())
                near(a.width.toDouble() / a.height, b.width.toDouble() / b.height, 0.02)
                assertTrue(r.estimatedBytes in 10_000..f.length())
                assertTrue(File(r.video).length() > 0); files.delete(r.workDir)
            }
        }
    }

    @Test fun finishedVideoLinesUpWithTheOriginal() {
        val f = File(media ?: return, "bbb.mp4")
        runBlocking {
            val info = compressor.probe(f.path, f.length())
            val s = Settings(playbackSpeed = 2.0, rotation = 90, shortSide = 360)
            val e = Edit(start = 1.0, end = 3.0, removeSelection = true, crop = Crop(.25f, 0f, .75f, 1f))
            val r = compressor.compress(f.path, info, s, e)
            val (a, b) = compressor.stills(f.path, info, r.files[0], s, e)
            val x = javax.imageio.ImageIO.read(a.inputStream()); val y = javax.imageio.ImageIO.read(b.inputStream())
            // Average colour difference over a coarse grid. A wrong moment or framing is far above this.
            var sum = 0.0; val n = 24
            for (i in 0 until n) for (j in 0 until n) {
                val p = x.getRGB((i + .5).let { it * x.width / n }.toInt(), ((j + .5) * x.height / n).toInt()); val q = y.getRGB(((i + .5) * y.width / n).toInt(), ((j + .5) * y.height / n).toInt())
                for (k in listOf(0, 8, 16)) sum += abs((p shr k and 255) - (q shr k and 255))
            }
            assertTrue(sum / (n * n * 3) < 12, "pictures differ by ${sum / (n * n * 3)}")
            files.delete(r.workDir)
        }
    }

    @Test fun brokenFileExplainsItself() {
        val f = File(media ?: return, "broken.mp4")
        val e = assertFailsWith<CompressionException> { runBlocking { compressor.probe(f.path, f.length()) } }
        assertTrue(e.message!!.isNotBlank())
    }

    /** The way Android's own encoder failed in testing: exit code 0, full length, no picture. */
    @Test fun resultsWithoutPictureAreRejected() {
        val f = File(media ?: return, "bbb.mp4")
        fun make(name: String, vararg args: String) = File(root, name).also { out ->
            assertEquals(0, ProcessBuilder(listOf(ffmpeg, "-v", "error", "-y", "-i", f.path) + args + out.path).inheritIO().start().waitFor())
        }.path
        runBlocking {
            val info = compressor.probe(f.path, f.length())
            val plan = Planner(Hardware(mapOf(VideoCodec.H264 to ChipEncoder("h264_nvenc")))).plan(info, Settings())
            assertNotNull(compressor.verify(listOf(make("sound.mp4", "-vn", "-c", "copy")), plan))
            assertNotNull(compressor.verify(listOf(make("stops.mp4", "-c:a", "copy", "-c:v", "libx264", "-preset", "ultrafast", "-frames:v", "60")), plan))
            assertNotNull(compressor.verify(listOf(make("short.mp4", "-t", "4", "-c", "copy")), plan))
            assertNotNull(compressor.verify(emptyList(), plan))
            assertNull(compressor.verify(listOf(make("good.mp4", "-c", "copy")), plan))
        }
    }

    @Test fun cancellingStopsFfmpeg() {
        val f = File(media ?: return, "bbb.mp4")
        runBlocking {
            val info = compressor.probe(f.path, f.length())
            val job = launch(Dispatchers.Default) { compressor.compress(f.path, info, Settings(autoCodec = false, codec = VideoCodec.H265, effort = Effort.SMALLEST)) }
            delay(1500); val t = System.nanoTime(); job.cancelAndJoin()
            assertTrue(System.nanoTime() - t < 2e9, "took too long to stop")
        }
        assertEquals(0, root.list()!!.size)
        assertFalse(ProcessHandle.current().children().anyMatch { it.isAlive && it.info().command().orElse("").endsWith("ffmpeg") })
    }

    @Test fun sizeGrowsWhileCompressing() {
        val f = File(media ?: return, "bbb.mp4")
        runBlocking {
            val info = compressor.probe(f.path, f.length())
            for (s in listOf(Settings(effort = Effort.SMALLEST), Settings(effort = Effort.SMALLEST, splitSeconds = 3))) {
                val seen = mutableListOf<Progress>()
                val r = compressor.compress(f.path, info, s) { seen += it }
                val sizes = seen.map { it.bytesSoFar }
                println("sizes $sizes expected ${seen.map { it.bytesExpected }} final ${r.bytes}")
                assertEquals(sizes.sorted(), sizes); assertTrue(sizes.distinct().size > 2, "$sizes")
                assertTrue(sizes.last() in (r.bytes * 9 / 10)..(r.bytes * 11 / 10), "${sizes.last()} of ${r.bytes}")
                files.delete(r.workDir)
            }
        }
    }

    /** Android has to collect its own children, which a desktop process handle would hide. */
    @Test fun cancelledChildIsCollected() {
        val p = ProcessBuilder("sleep", "30").start()
        var collected = false
        runBlocking {
            val job = launch(Dispatchers.Default) { followChild(p.inputStream, p.errorStream, 60, { p.destroyForcibly() }, {}, { p.waitFor().also { collected = true } }, {}) }
            delay(300); job.cancelAndJoin()
        }
        assertTrue(collected)
    }

    /** A pause freezes ffmpeg where it is. The result is the same file, and the break counts neither as work nor as a stall. */
    @Test fun pausingLosesNothing() {
        val f = File(media ?: return, "bbb.mp4")
        val s = Settings(autoCodec = false, codec = VideoCodec.H265, effort = Effort.SMALLEST)
        runBlocking {
            val info = compressor.probe(f.path, f.length())
            val plain = compressor.compress(f.path, info, s)
            val gate = Gate(); val clock = clock(gate)
            var seen = 0; var last = Progress(0.0)
            val job = async(Dispatchers.Default + gate) { compressor.compress(f.path, info, s) { seen++; last = it } }
            while (last.fraction <= 0.05) delay(20)
            val before = clock(); gate.pause(); delay(700)
            val held = seen
            // Still possible while the queue rests: a preview, for example.
            assertEquals(info.width, compressor.probe(f.path, f.length()).width)
            delay(3000)
            assertTrue(seen - held <= 1, "kept working: ${seen - held}"); assertTrue(clock() - before < 0.3)
            gate.resume()
            val r = job.await()
            assertContentEquals(File(plain.files[0]).readBytes(), File(r.files[0]).readBytes())
            files.delete(r.workDir); files.delete(plain.workDir)
            // Stopping during a pause has to work too.
            val gate2 = Gate(); last = Progress(0.0)
            val other = launch(Dispatchers.Default + gate2) { compressor.compress(f.path, info, s) { last = it } }
            while (last.fraction <= 0.05) delay(20)
            gate2.pause(); delay(300); val t = System.nanoTime(); other.cancelAndJoin()
            assertTrue(System.nanoTime() - t < 2e9)
        }
        assertEquals(0, root.list()!!.size)
        assertFalse(ProcessHandle.current().children().anyMatch { it.isAlive && it.info().command().orElse("").endsWith("ffmpeg") })
    }

    @Test fun balancedPicksItsOwnTools() {
        val f = File(media ?: return, "bbb.mp4")
        fun run(h: Hardware, patience: Double? = null) = runBlocking {
            val c = Compressor(ProcessEngine(ffmpeg, h), files, patience); val notes = mutableSetOf<String?>()
            val i = c.probe(f.path, f.length())
            val r = c.compress(f.path, i, Preset.BALANCED.applyTo(Settings())) { notes += it.note }
            println("${r.plan.codec} ${r.plan.width}x${r.plan.height} chip=${r.plan.usesHardware} reads=${r.plan.usesDecoder} ${bytes(i.sizeBytes)} -> ${bytes(r.bytes)}, estimate ${bytes(r.plan.estimatedBytes)}")
            files.delete(r.workDir); r
        }
        val plain = run(Hardware())
        assertFalse(plain.plan.usesDecoder); assertFalse(plain.plan.usesHardware)
        assertTrue(plain.plan.estimatedBytes in plain.bytes / 2..plain.bytes * 2)
        // Whatever the speed of this computer, a decoder that isn't there must not be used.
        assertFalse(run(Hardware(decoders = mapOf("h264" to "h264_missing"))).plan.usesDecoder)
        val helped = run(Hardware(mapOf(VideoCodec.H265 to ChipEncoder("libx265")), decoders = mapOf("h264" to "h264")), 0.0)
        assertTrue(helped.plan.usesDecoder); assertTrue(helped.plan.usesHardware)
    }

    @Test fun brokenChipFallsBackToSoftware() {
        val f = File(media ?: return, "bbb.mp4")
        val c = Compressor(ProcessEngine(ffmpeg, Hardware(mapOf(VideoCodec.H264 to ChipEncoder("h264_nvenc")))), files)
        runBlocking {
            val notes = mutableSetOf<String?>()
            val r = c.compress(f.path, c.probe(f.path, f.length()), Settings()) { notes += it.note }
            // The trial already shows that this chip is no use, so nothing has to be done twice.
            assertFalse(r.plan.usesHardware); assertTrue(notes.none { it != null && "couldn't" in it }); assertTrue(r.bytes in 1 until f.length()); files.delete(r.workDir)
        }
    }
}
