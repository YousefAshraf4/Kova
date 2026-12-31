package app.kova.core

import java.io.File

/** Compresses files with a preset and says how long it took. Run by hand: QuickLab BALANCED out-folder file... */
object QuickLab {
    @JvmStatic fun main(a: Array<String>) = kotlinx.coroutines.runBlocking {
        val root = java.nio.file.Files.createTempDirectory("quick").toFile()
        val c = Compressor(ProcessEngine(System.getenv("KOVA_FFMPEG") ?: "ffmpeg", Hardware(playsAv1 = System.getenv("NO_AV1") == null)), JvmFiles(root))
        for (f in a.drop(2).map(::File)) {
            val i = c.probe(f.path, f.length())
            val t = System.nanoTime(); var whole = 0L
            val r = c.compress(f.path, i, Preset.valueOf(a[0]).applyTo(Settings())) { if (whole == 0L && it.fraction > 0) whole = System.nanoTime() }
            val end = System.nanoTime()
            println("${f.name} ${r.plan.codec} ${r.plan.passes.last().args.let { v -> v.getOrNull(v.indexOf("-crf") + 1) }} ${r.plan.width}x${r.plan.height} ${r.bytes / 1000} KB in ${"%.1f".format((end - t) / 1e9)} s, trial ${"%.1f".format((whole - t) / 1e9)} s")
            r.files.firstOrNull()?.let { File(it).copyTo(File(a[1], f.nameWithoutExtension + "-kova.mp4"), true) }
        }
        root.deleteRecursively(); Unit
    }
}
