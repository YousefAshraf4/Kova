package app.kova.core

import app.kova.core.photo.*
import java.io.File

/** For experiments. Arguments: folder for results, qualities, price of a bit, files. */
object PhotoLab {
    @JvmStatic fun main(a: Array<String>) {
        for (q in a[1].split(",")) for (t in a[2].split(",")) for (f in a.drop(3)) try {
            val n = System.nanoTime()
            val out = JpegPhoto(File(f).readBytes()).squeeze(Strength(q.toDouble(), t.toDouble()), true)
            File(a[0], File(f).nameWithoutExtension + "-k$q-$t.jpg").writeBytes(out)
            println("${File(f).name} $q $t ${File(f).length()} ${out.size} ${(System.nanoTime() - n) / 1000000} ms")
        } catch (e: PhotoFormatException) { println("${File(f).name} REFUSED ${e.message}") }
    }
}

/** For experiments. Arguments: folder for results, crf, preset, longest side, files. */
object HeifLab {
    private fun ff(vararg a: String) { val p = ProcessBuilder(System.getenv("KOVA_FFMPEG"), "-v", "error", "-nostdin", "-y", *a).inheritIO().start(); check(p.waitFor() == 0) }
    @JvmStatic fun main(a: Array<String>) {
        for (crf in a[1].split(",")) for (f in a.drop(4)) try {
            val n = System.nanoTime()
            val h = HeifPhoto(File(f).readBytes())
            val t = File.createTempFile("tiles", ".hevc"); val o = File.createTempFile("out", ".hevc")
            t.writeBytes(h.stream())
            val side = a[3].toInt(); val big = maxOf(h.storedWidth, h.storedHeight)
            val size = if (side == 0 || side >= big) null else (h.storedWidth * side / big / 2 * 2) to (h.storedHeight * side / big / 2 * 2)
            val vf = size?.let { (w, x) -> val (tw, th) = h.tileFor(w, x); listOf("-vf", "tile=${h.columns}x${h.rows},crop=${h.storedWidth}:${h.storedHeight}:0:0,scale=$w:$x:flags=lanczos,pad=${tw * h.columns}:${th * h.rows}:0:0,untile=${h.columns}x${h.rows}") }.orEmpty()
            ff("-f", "hevc", "-i", t.path, *vf.toTypedArray(), "-c:v", "libx265", "-preset", a[2], "-crf", crf, "-x265-params", "log-level=error:keyint=1:" + (System.getenv("XP") ?: "aq-mode=2:aq-strength=0.3"), "-f", "hevc", o.path)
            val out = h.rebuild(o.readBytes(), size, true)
            File(a[0], File(f).nameWithoutExtension + "-c$crf.heic").writeBytes(out)
            println("${File(f).name} ${h.width}x${h.height} ${h.columns}x${h.rows} turns ${h.turns} crf $crf ${File(f).length()} ${out.size} ${(System.nanoTime() - n) / 1000000} ms")
        } catch (e: Exception) { println("${File(f).name} REFUSED ${e.message}") }
    }
}

/** Compares two raw RGB files. Arguments: width, height, first, second, tile side or 0 for the whole picture. */
object LookLab {
    @JvmStatic fun main(a: Array<String>) {
        val w = a[0].toInt(); val h = a[1].toInt(); val x = File(a[2]).readBytes(); val y = File(a[3]).readBytes()
        for (t in a.drop(4).map { it.toInt() }) repeat(3) {
            val n = System.nanoTime()
            val tw = if (t == 0) w else t; val th = if (t == 0) h else t
            val s = (0 until h / th).flatMap { r -> (0 until w / tw).map { c -> val at = 3 * (r * th * w + c * tw); Look(x, at, 3 * w, tw, th).score(y, at, 3 * w) } }
            println("$t mean ${s.average()} low ${s.min()} high ${s.max()} ${(System.nanoTime() - n) / 1000000} ms")
        }
    }
}

/** Size and likeness of whole photos. Arguments: qualities, prices of a bit, files. */
object CurveLab {
    private fun rgb(f: File): ByteArray { val p = ProcessBuilder(System.getenv("KOVA_FFMPEG"), "-v", "error", "-noautorotate", "-i", f.path, "-vf", "scale=flags=lanczos+accurate_rnd+full_chroma_int+full_chroma_inp", "-pix_fmt", "rgb24", "-f", "rawvideo", "-").redirectError(ProcessBuilder.Redirect.INHERIT).start(); return p.inputStream.readBytes() }
    @JvmStatic fun main(a: Array<String>) {
        val t = File.createTempFile("curve", ".jpg")
        for (f in a.drop(2).map(::File)) {
            val photo = JpegPhoto(f.readBytes()); val w = photo.width; val h = photo.height; val x = rgb(f)
            val tw = minOf(512, w); val th = minOf(512, h)
            val places = (0 until h / th).flatMap { r -> (0 until w / tw).map { 3 * (r * th * w + it * tw) } }.let { p -> if (p.size > 16) p.filterIndexed { i, _ -> i % (p.size / 16) == 0 } else p }
            val looks = places.map { Look(x, it, 3 * w, tw, th) }
            for (p in a[1].split(",")) for (q in a[0].split(",")) {
                val out = JpegPhoto(f.readBytes()).squeeze(Strength(q.toDouble(), p.toDouble(), System.getenv("OLD") == null), false); t.writeBytes(out)
                val y = rgb(t); val s = looks.mapIndexed { i, l -> l.score(y, places[i], 3 * w) }
                println("${f.name}\t$p\t$q\t${f.length()}\t${out.size}\t%.2f\t%.2f".format(s.average(), s.min()))
            }
        }
    }
}

/** Compresses videos so that they look the same, then rates every tenth frame of the whole result. Arguments: effort, files. */
object SameLab {
    @JvmStatic fun main(a: Array<String>) = kotlinx.coroutines.runBlocking {
        val tool = System.getenv("KOVA_FFMPEG"); val dir = java.nio.file.Files.createTempDirectory("same").toFile()
        for (f in a.drop(1).map(::File)) {
            val c = Compressor(ProcessEngine(tool), JvmFiles(dir)); val i = c.probe(f.path, f.length()); val t = System.nanoTime()
            val r = c.compress(f.path, i, Preset.SAME.applyTo(Settings(effort = Effort.valueOf(a[0])))) { }
            val s = (System.nanoTime() - t) / 1e9
            val out = r.files.firstOrNull()?.let { File(it) }
            val even = "settb=AVTB,setpts=N*20000,format=yuv420p10le"
            fun rate(x: File): String { val p = ProcessBuilder(tool, "-hide_banner", "-i", x.path, "-i", f.path, "-lavfi", "[0:v:0]$even[a];[1:v:${i.videoIndex}]$even[b];[a][b]libvmaf=model=version=vmaf_v1.0.16${if (i.fps > 45) "_hfr" else ""}_${if (i.shortSide > 1440) "5d0h" else "3d0h"}:n_threads=4:n_subsample=9:log_path=${dir.path}/v.json:log_fmt=json", "-f", "null", "-").redirectErrorStream(true).start(); p.inputStream.readBytes(); p.waitFor()
                val all = Regex("\"vmaf\": ([\\d.]+)").findAll(File(dir, "v.json").readText()).map { it.groupValues[1].toDouble() }.toList().sorted()
                return "mean %.1f p5 %.1f low %.1f".format(all.average(), all[all.size / 20], all[0]) }
            println("${f.name} ${i.width}x${i.height} %.0f s ${i.sizeBytes / 1000} -> ${r.bytes / 1000} KB (%.0f%%) ${r.plan.passes[0].args.let { it.getOrNull(it.indexOf("-crf") + 1) }} said ${r.likeness} in %.0f s".format(i.durationSec, 100.0 * r.bytes / i.sizeBytes, s) + if (out == null) " KEPT" else " | ${rate(out)} | self ${rate(f)}")
            out?.let { if (System.getenv("KEEP") != null) it.copyTo(File(System.getenv("KEEP"), f.nameWithoutExtension + "-${a[0]}.mp4"), true) }
            File(r.workDir).deleteRecursively()
        }
        dir.deleteRecursively(); Unit
    }
}

/** Compresses photos so that they look the same and prints what was measured. Arguments: folder for results, files. */
object SamePhotoLab {
    @JvmStatic fun main(a: Array<String>) = kotlinx.coroutines.runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("same").toFile()
        val c = PhotoCompressor(ProcessEngine(System.getenv("KOVA_FFMPEG")), JvmFiles(dir))
        for (f in a.drop(1).map(::File)) try {
            val t = System.nanoTime(); val r = c.compress(f.path, PhotoPreset.SAME.applyTo(PhotoSettings()))
            println("${f.name} ${r.width}x${r.height} ${f.length()} -> ${r.bytes} (${100 * r.bytes / f.length()}%) ${r.kind} alike ${r.likeness} ${(System.nanoTime() - t) / 1000000} ms${if (r.pointless) " KEPT" else ""}")
            File(r.file).copyTo(File(a[0], f.name + "." + r.kind.extension), true); File(r.workDir).deleteRecursively()
        } catch (e: CompressionException) { println("${f.name} REFUSED ${e.message} ${e.log.takeLast(200)}") }
        dir.deleteRecursively(); Unit
    }
}
