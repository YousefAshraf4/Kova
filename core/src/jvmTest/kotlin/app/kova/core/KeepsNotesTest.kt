package app.kova.core

import app.kova.core.photo.Exif
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.*

/** What the camera wrote has to come through byte for byte, and the original has to stay as it was. Needs KOVA_MEDIA. */
class KeepsNotesTest {
    private val media = System.getenv("KOVA_MEDIA")?.let(::File)
    private val root = java.nio.file.Files.createTempDirectory("notes").toFile()
    private val files = JvmFiles(File(root, "work"))
    private val engine = ProcessEngine(System.getenv("KOVA_FFMPEG") ?: "ffmpeg")

    @AfterTest fun clean() { root.deleteRecursively() }

    private fun notes(f: File) = runBlocking { engine.open(f.path).let { r -> try { Mp4Notes.read(r)!! } finally { r.close() } } }
    private fun compress(f: File) = runBlocking { val c = Compressor(engine, files); c.compress(f.path, c.probe(f.path, f.length()), Settings(shortSide = 240)) }

    @Test fun video() {
        val f = File(media ?: return, "bbb.mp4"); val bytes = f.readBytes()
        val r = compress(f); val a = notes(f); val b = notes(File(r.files[0]))
        assertTrue(a.movie.size > 50); assertContentEquals(a.movie, b.movie); assertContentEquals(a.movieTimes, b.movieTimes)
        assertContentEquals(a.video!!.times, b.video!!.times)
        assertFalse(r.placeBlanked); assertContentEquals(bytes, f.readBytes())
    }

    @Test fun placeHiddenByAndroidIsNoticed() {
        val f = File(media ?: return, "bbb.mp4").copyTo(File(root, "hidden.mp4")); val b = f.readBytes()
        val text = b.toString(Charsets.ISO_8859_1)
        val at = listOf("\u00A9xyz", "loci").map { text.lastIndexOf(it) }.first { it > 0 }
        val size = (0..3).fold(0) { a, i -> a shl 8 or (b[at - 4 + i].toInt() and 255) }
        b.fill(0, at, at - 4 + size); f.writeBytes(b)
        assertTrue(compress(f).placeBlanked)
    }

    /** Big endian, one camera model, one place. */
    private val exif = Exif.JPEG_HEAD + "MM".encodeToByteArray() + byteArrayOf(0, 42, 0, 0, 0, 8, 0, 2) +
        byteArrayOf(0x01, 0x10, 0, 2, 0, 0, 0, 4) + "Kov\u0000".encodeToByteArray() + byteArrayOf(0x88.toByte(), 0x25, 0, 4, 0, 0, 0, 1, 0, 0, 0, 38, 0, 0, 0, 0) +
        byteArrayOf(0, 1, 0, 2, 0, 5, 0, 0, 0, 3, 0, 0, 0, 56, 0, 0, 0, 0) + ByteArray(24) { if (it % 4 == 3) (it + 1).toByte() else 0 }
    private val private = "MyCamera\u0000anything at all".encodeToByteArray()

    private fun segment(type: Int, d: ByteArray) = byteArrayOf(-1, type.toByte(), ((d.size + 2) shr 8).toByte(), (d.size + 2).toByte()) + d
    private fun contains(whole: ByteArray, part: ByteArray) = part.toString(Charsets.ISO_8859_1) in whole.toString(Charsets.ISO_8859_1)

    @Test fun photo() {
        media ?: return
        val picture = BufferedImage(333, 217, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 217) for (x in 0 until 333) picture.setRGB(x, y, Color((x * 255 / 333), (y * 255 / 217), if ((x / 9 + y / 9) % 2 == 0) 90 else 140).rgb)
        val plain = ByteArrayOutputStream().also { o ->
            val w = ImageIO.getImageWritersByFormatName("jpeg").next(); w.output = ImageIO.createImageOutputStream(o)
            w.write(null, javax.imageio.IIOImage(picture, null, null), w.defaultWriteParam.apply { compressionMode = 2; compressionQuality = 0.97f }); w.dispose()
        }.toByteArray()
        val f = File(root, "photo.jpg").apply { writeBytes(plain.copyOf(2) + segment(0xE1, exif) + segment(0xEB, private) + plain.drop(2)) }
        val before = f.readBytes()
        val r = runBlocking { PhotoCompressor(engine, files).compress(f.path, PhotoPreset.BALANCED.applyTo(PhotoSettings())) }
        val out = File(r.file).readBytes()
        assertFalse(r.pointless); assertTrue(out.size < before.size * 0.7)
        assertTrue(contains(out, segment(0xE1, exif))); assertTrue(contains(out, segment(0xEB, private)))
        assertContentEquals(before, f.readBytes())
        val a = ImageIO.read(before.inputStream()); val b = ImageIO.read(out.inputStream())
        assertEquals(333 to 217, b.width to b.height)
        var off = 0L
        for (y in 0 until 217) for (x in 0 until 333) off += abs((a.getRGB(x, y) shr 8 and 255) - (b.getRGB(x, y) shr 8 and 255))
        assertTrue(off / (333.0 * 217) < 3, "off by ${off / (333.0 * 217)}")
    }
}
