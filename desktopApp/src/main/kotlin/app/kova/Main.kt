package app.kova

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import app.kova.core.*
import app.kova.ui.*
import java.awt.Desktop
import java.awt.FileDialog
import java.io.File

class DesktopPlatform : Platform {
    private val home = File(System.getProperty("user.home"))
    private val data = File(home, ".kova").apply { mkdirs() }
    private val ffmpeg = System.getenv("KOVA_FFMPEG") ?: "ffmpeg"
    override val files = JvmFiles(File(data, "work"))
    private val engine = ProcessEngine(ffmpeg, ProcessEngine.detectHardware(ffmpeg))
    override val compressor = Compressor(engine, files)
    override val photos = PhotoCompressor(engine, files)
    override fun outputPlace(kind: Kind) = if (kind == Kind.PHOTO) "Pictures/Kova" else "Videos/Kova"

    override fun readText(name: String) = File(data, name).takeIf { it.exists() }?.readText()
    override fun writeText(name: String, text: String) = File(data, name).writeText(text)

    private fun dialog(title: String, mode: Int, many: Boolean = false, name: String? = null) =
        FileDialog(null as java.awt.Frame?, title, mode).apply { isMultipleMode = many; file = name; isVisible = true }.files.toList()

    override fun pick(kind: Kind, onPicked: (List<String>) -> Unit) { dialog("Choose ${kind.word}s", FileDialog.LOAD, true).map { it.path }.takeIf { it.isNotEmpty() }?.let(onPicked) }
    override fun browseFiles(onPicked: (List<String>) -> Unit) { dialog("Choose files", FileDialog.LOAD, true).map { it.path }.takeIf { it.isNotEmpty() }?.let(onPicked) }
    override fun kindOf(source: String) = if (source.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "heic", "heif", "hif", "png", "webp", "bmp", "gif", "avif", "tif", "tiff", "dng")) Kind.PHOTO else Kind.VIDEO
    override suspend fun describe(source: String) = File(source).let { SourceFile(source, it.name, it.length(), it.lastModified()) }

    override suspend fun publish(path: String, name: String, mime: String, kind: Kind, changed: Long?): String {
        val out = File(home, outputPlace(kind)).apply { mkdirs() }
        var target = File(out, name)
        var n = 2
        while (target.exists()) target = File(out, "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.')}").also { n++ }
        java.nio.file.Files.move(File(path).toPath(), target.toPath())
        changed?.let(target::setLastModified)
        return target.path
    }

    override fun play(address: String, mime: String) = Desktop.getDesktop().open(File(address))
    override fun share(addresses: List<String>, mime: String) = Desktop.getDesktop().open(File(addresses[0]).parentFile)
    override suspend fun exists(address: String) = File(address).exists()
    override suspend fun delete(address: String) = File(address).delete()
    override fun canDeleteOriginal(source: String) = Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)
    override suspend fun deleteOriginals(sources: List<String>) = sources.all { Desktop.getDesktop().moveToTrash(File(it)) }
    override fun exportText(suggestedName: String, text: String) { dialog("Save", FileDialog.SAVE, name = suggestedName).firstOrNull()?.writeText(text) }
    override fun importText(onText: (String) -> Unit) { dialog("Open", FileDialog.LOAD).firstOrNull()?.let { onText(it.readText()) } }
    override fun onQueue(active: Boolean, title: String, fraction: Double, remaining: Int, paused: Boolean) = Unit
}

fun main(args: Array<String>) {
    val platform = DesktopPlatform()
    application {
        val state = androidx.compose.runtime.remember { AppState(platform).also { s -> if (args.isNotEmpty()) s.add(args.map { File(it).absolutePath }) } }
        Window(::exitApplication, rememberWindowState(width = 460.dp, height = 900.dp), title = "Kova") { App(state) }
    }
}
