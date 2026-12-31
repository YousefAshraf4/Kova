package app.kova.core

import java.io.File

/** Work directories under [root], used by both Android and desktop. */
class JvmFiles(private val root: File) : Files {
    init {
        // Leftovers of a run that was killed.
        root.deleteRecursively()
        root.mkdirs()
    }

    override fun newWorkDir(): String {
        root.mkdirs()
        return java.nio.file.Files.createTempDirectory(root.toPath(), "job").toString()
    }

    override fun list(dir: String) = File(dir).listFiles()?.map { it.path }.orEmpty()
    override fun size(path: String) = File(path).length()
    override fun read(path: String) = File(path).readBytes()
    override fun write(path: String, bytes: ByteArray) = File(path).writeBytes(bytes)
    override fun open(path: String): Reader = ChannelReader(java.io.FileInputStream(path).channel)
    override fun assemble(target: String, source: String, pieces: List<Piece>) {
        java.io.FileInputStream(source).channel.use { from -> java.io.FileOutputStream(target).channel.use { to ->
            for (p in pieces) p.data?.let { val b = java.nio.ByteBuffer.wrap(it); while (b.hasRemaining()) to.write(b) } ?: run {
                var at = p.from
                while (at < p.to) { val n = from.transferTo(at, minOf(p.to - at, 1L shl 24), to); if (n <= 0) throw java.io.IOException("The file ends early"); at += n }
            }
        } }
    }
    override fun rename(from: String, to: String) { if (!File(from).renameTo(File(to))) throw java.io.IOException("Can't rename $from") }
    override fun inflate(bytes: ByteArray) = runCatching { java.util.zip.InflaterInputStream(bytes.inputStream()).use { it.readBytes() } }.getOrNull()
    override fun delete(path: String) { File(path).deleteRecursively() }
    override fun freeBytes(dir: String) = File(dir).usableSpace
}

class ChannelReader(private val channel: java.nio.channels.FileChannel, private val onClose: () -> Unit = {}) : Reader {
    override val size = channel.size()
    override fun read(at: Long, count: Int): ByteArray {
        val b = java.nio.ByteBuffer.allocate(count)
        while (b.hasRemaining()) if (channel.read(b, at + b.position()) < 0) throw java.io.EOFException()
        return b.array()
    }
    override fun close() { channel.close(); onClose() }
}
