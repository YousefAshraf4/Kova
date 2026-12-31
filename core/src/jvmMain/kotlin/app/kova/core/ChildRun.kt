package app.kova.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * Follows a running ffmpeg: reads its output, stops it when the coroutine is cancelled,
 * stops it when it stalls, and holds it still while the [Gate] of the coroutine is closed.
 * Reads block, so [kill] is what ends them. [hold] freezes the process and lets it go on.
 */
suspend fun followChild(
    stdout: InputStream, stderr: InputStream, stallSeconds: Int,
    kill: () -> Unit, hold: (Boolean) -> Unit, waitFor: () -> Int, onLine: (String) -> Unit,
): RunResult = withContext(Dispatchers.IO) {
    coroutineScope {
        val finished = CompletableDeferred<Unit>()
        val gate = coroutineContext[Gate]
        var lastSign = System.nanoTime()
        var lastTime = ""
        var stalled = false
        // Kills on cancellation. Without this, the blocked reads below would never notice it.
        val guard = launch {
            try { awaitCancellation() } finally { if (!finished.isCompleted) kill() }
        }
        // Frozen where it is, so nothing that was done gets lost and no processor time is used.
        val holder = gate?.let { g -> launch {
            var held = false
            try { g.paused.collect { if (it != held) { held = it; lastSign = System.nanoTime(); hold(it) } } } finally { if (held) hold(false) }
        } }
        val watchdog = watchdog(stallSeconds, { if (gate?.paused?.value == true) System.nanoTime() else lastSign }) { stalled = true; kill() }
        val log = async {
            val kept = StringBuilder()
            stderr.bufferedReader().use { r ->
                val buffer = CharArray(4096)
                while (true) {
                    val n = r.read(buffer)
                    if (n < 0) break
                    kept.append(buffer, 0, n)
                    // Keep the start (stream list) and the end (the error).
                    if (kept.length > 200_000) kept.delete(60_000, kept.length - 60_000)
                }
            }
            kept.toString()
        }
        val (text, code) = try {
            stdout.bufferedReader().use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    // ffmpeg keeps reporting while stuck, so only an advancing clock or size counts.
                    if (line.startsWith("out_time_us=") || line.startsWith("total_size=")) {
                        if (line != lastTime) { lastTime = line; lastSign = System.nanoTime() }
                    }
                    if (isActive) onLine(line)
                }
            }
            log.await().let { text -> holder?.cancelAndJoin(); text to waitFor() }
        } catch (e: Throwable) {
            // Cancelled or failed. The child still has to be collected, or it lingers as a dead entry.
            finished.complete(Unit)
            kill()
            withContext(kotlinx.coroutines.NonCancellable) { holder?.cancelAndJoin() }
            waitFor()
            throw e
        }
        finished.complete(Unit)
        watchdog.cancel()
        guard.cancel()
        RunResult(if (stalled) Compressor.STALLED else code, if (stalled) "$text\nStopped: no progress for $stallSeconds s" else text)
    }
}

private fun CoroutineScope.watchdog(seconds: Int, last: () -> Long, onStall: () -> Unit) = launch {
    while (true) {
        delay(1000)
        if (System.nanoTime() - last() > seconds * 1_000_000_000L) { onStall(); break }
    }
}

/** Starts ffmpeg as an ordinary process and opens sources by path. For desktop platforms. */
class ProcessEngine(private val ffmpeg: String, override val hardware: Hardware = Hardware()) : Engine {
    override suspend fun read(source: String): ByteArray = withContext(Dispatchers.IO) { java.io.File(source).readBytes() }
    override suspend fun open(source: String): Reader = withContext(Dispatchers.IO) { ChannelReader(java.io.FileInputStream(source).channel) }

    override suspend fun run(source: String, args: List<String>, workDir: String, stallSeconds: Int, onLine: (String) -> Unit): RunResult {
        currentCoroutineContext()[Gate]?.pass()
        val command = listOf(ffmpeg) + args.flatMap { if (it == Tokens.INPUT) listOf("-i", source) else listOf(it) }
        val p = ProcessBuilder(command).directory(java.io.File(workDir)).start()
        p.outputStream.close()
        return followChild(p.inputStream, p.errorStream, stallSeconds, { p.destroyForcibly() }, { freeze(p.pid(), it) }, { p.waitFor() }, onLine)
    }

    /** Windows has no such signal. There, a pause starts after the current step. */
    private fun freeze(pid: Long, on: Boolean) {
        if (java.io.File.separatorChar == '/') ProcessBuilder("kill", if (on) "-STOP" else "-CONT", "$pid").start().waitFor()
    }

    companion object {
        private val candidates = mapOf(
            VideoCodec.H264 to listOf("h264_nvenc", "h264_qsv", "h264_amf", "h264_videotoolbox"),
            VideoCodec.H265 to listOf("hevc_nvenc", "hevc_qsv", "hevc_amf", "hevc_videotoolbox"),
            VideoCodec.AV1 to listOf("av1_nvenc", "av1_qsv", "av1_amf"),
        )

        /** Being compiled in doesn't mean the chip is there, so each encoder gets a tiny trial. */
        fun detectHardware(ffmpeg: String): Hardware = Hardware(candidates.mapNotNull { (codec, names) ->
            names.firstOrNull { works(ffmpeg, it, "nv12") }?.let { codec to ChipEncoder(it, tenBit = codec != VideoCodec.H264 && works(ffmpeg, it, "p010le")) }
        }.toMap())

        private fun works(ffmpeg: String, encoder: String, pixels: String) = runCatching {
            val p = ProcessBuilder(ffmpeg, "-v", "quiet", "-nostdin", "-f", "lavfi", "-i", "color=s=320x240:d=0.2,format=$pixels", "-c:v", encoder, "-f", "null", "-")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
    }
}
