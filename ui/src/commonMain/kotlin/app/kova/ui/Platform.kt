package app.kova.ui

import androidx.compose.runtime.Composable
import app.kova.core.Compressor
import app.kova.core.Files
import app.kova.core.PhotoCompressor
import androidx.compose.ui.Modifier

enum class Kind(val word: String, val folder: String) { VIDEO("video", "Movies/Kova"), PHOTO("photo", "Pictures/Kova") }

/** [changed] is when the file was last written, in milliseconds. Galleries sort by it when a file holds no date. */
data class SourceFile(val source: String, val name: String, val sizeBytes: Long, val changed: Long? = null)

/** Some systems take the place out of what they hand over, unless the user allows more. */
enum class Access { FULL, NOT_ASKED, LIMITED }

/** Everything a platform has to provide. The screens and the queue use nothing else. */
interface Platform {
    val compressor: Compressor
    val photos: PhotoCompressor
    val files: Files
    /** Where finished files go, in words. */
    fun outputPlace(kind: Kind): String = kind.folder

    fun readText(name: String): String?
    fun writeText(name: String, text: String)

    fun pick(kind: Kind, onPicked: (List<String>) -> Unit)
    /** Any mix of photos and videos. */
    fun browseFiles(onPicked: (List<String>) -> Unit)
    val access get() = Access.FULL
    /** Asks the system for more access. [then] runs whatever the answer is. */
    fun askAccess(then: () -> Unit) = then()
    /** The user would rather not be asked. */
    fun skipAccess() {}
    /** The place in this file may have been taken out before Kova saw it. */
    fun placeMayBeBlanked(source: String) = false
    fun kindOf(source: String): Kind
    suspend fun describe(source: String): SourceFile
    /** Keeps access to a source for as long as the queue needs it. */
    fun release(source: String) {}

    /** Moves a finished file to where the user finds it and returns its address. */
    suspend fun publish(path: String, name: String, mime: String, kind: Kind, changed: Long?): String
    fun play(address: String, mime: String)
    /** A player for the compare screen, or null where the platform has none and still pictures are shown. */
    fun player(address: String): Player? = null
    fun share(addresses: List<String>, mime: String)
    suspend fun exists(address: String): Boolean
    suspend fun delete(address: String): Boolean

    fun canDeleteOriginal(source: String): Boolean
    suspend fun deleteOriginals(sources: List<String>): Boolean

    fun exportText(suggestedName: String, text: String)
    fun importText(onText: (String) -> Unit)

    /** Called when the queue starts, moves on and ends, so the platform can keep the app alive. */
    fun onQueue(active: Boolean, title: String, fraction: Double, remaining: Int, paused: Boolean)
    /** How many photos to work on at once. */
    val lanes: Int get() = 1
    /** True when the system may stop long work while the screen is off. */
    val restricted: Boolean get() = false
    /** Asks the system to leave Kova alone while it works. [then] runs whatever the answer is. */
    fun askUnrestricted(then: () -> Unit) = then()
    fun onQueueFinished(done: Int, kind: Kind, savedBytes: Long) {}
}

/** One silent or audible video inside the app. All calls are made on the main thread. */
interface Player {
    /** Null until the video can play. */
    val seconds: Double?
    val position: Double
    val ended: Boolean
    val failed: Boolean
    /** True once a picture has been drawn. */
    val showing: Boolean
    /** Called when the user leaves the app. */
    var onHidden: () -> Unit

    fun play(speed: Double)
    fun pause()
    /** Returns once the picture at [to] is there. */
    suspend fun seek(to: Double)
    fun sound(on: Boolean)
    fun release()
    @Composable fun View(modifier: Modifier)
}

@Composable
expect fun BackHandler(enabled: Boolean, onBack: () -> Unit)
