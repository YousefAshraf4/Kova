package app.kova

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.kova.core.*
import app.kova.ui.Access
import app.kova.ui.Kind
import app.kova.ui.Platform
import app.kova.ui.SourceFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference

class AndroidPlatform(private val context: Context) : Platform {
    /** Pickers and system dialogs need a visible screen. */
    var activity = WeakReference<MainActivity>(null)

    private val originals = Originals(context)
    private val engine = AndroidEngine(context, File(context.cacheDir, "copies"), originals)
    override val files = JvmFiles(File(context.cacheDir, "work"))
    override val compressor = Compressor(engine, files)
    override val photos = PhotoCompressor(engine, files)

    override fun readText(name: String) = File(context.filesDir, name).takeIf { it.exists() }?.readText()
    override fun writeText(name: String, text: String) {
        // Write beside it, then swap, so a crash can't leave half a file.
        val tmp = File(context.filesDir, "$name.tmp")
        tmp.writeText(text)
        tmp.renameTo(File(context.filesDir, name))
    }

    override fun pick(kind: Kind, onPicked: (List<String>) -> Unit) { activity.get()?.pick(kind) { onPicked(keep(it)) } }
    override fun browseFiles(onPicked: (List<String>) -> Unit) { activity.get()?.browse { onPicked(keep(it)) } }

    private fun keep(uris: List<Uri>) = uris.map { u ->
        runCatching { context.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        u.toString()
    }

    override fun kindOf(source: String) = if (originals.isPhoto(source)) Kind.PHOTO else Kind.VIDEO

    override fun release(source: String) {
        engine.forget(source)
        originals.forget(source)
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(source), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    override suspend fun describe(source: String): SourceFile = withContext(Dispatchers.IO) {
        // The gallery knows the real name and date. A picker may not tell them.
        val uri = originals.entry(source)?.takeIf { originals.allowed && readable(it) } ?: Uri.parse(source)
        var name = uri.lastPathSegment ?: "file"
        var size = 0L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) { c.getString(0)?.let { name = it }; if (!c.isNull(1)) size = c.getLong(1) }
            }
            if (size <= 0) size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0
        } catch (e: Exception) { throw CompressionException("Can't open this file") }
        name = name.substringAfterLast('/')
        // The system photo picker hides real names and gives a number instead.
        if (name.substringBeforeLast('.').all { it.isDigit() }) name = (if (kindOf(source) == Kind.PHOTO) "Photo " else "Video ") + name
        SourceFile(source, name, size.coerceAtLeast(0), changed(uri))
    }

    private fun readable(uri: Uri) = runCatching { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { it.moveToFirst() } }.getOrNull() == true

    override val access: Access get() = when {
        originals.allowed -> Access.FULL
        readText(ASKED) == null -> Access.NOT_ASKED
        else -> Access.LIMITED
    }

    override fun askAccess(then: () -> Unit) {
        val again = access == Access.LIMITED
        writeText(ASKED, "")
        activity.get()?.ask(originals.permissions, again, then) ?: then()
    }
    override fun skipAccess() = writeText(ASKED, "")
    override fun placeMayBeBlanked(source: String) = originals.mayBeBlanked(source)

    private companion object { const val ASKED = "asked" }

    /** Every kind of provider calls it something else. */
    private fun changed(uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            fun number(column: String) = c.getColumnIndex(column).takeIf { it >= 0 && !c.isNull(it) }?.let(c::getLong)?.takeIf { it > 0 }
            if (!c.moveToFirst()) null else number(DocumentsContract.Document.COLUMN_LAST_MODIFIED) ?: number(MediaStore.MediaColumns.DATE_MODIFIED)?.times(1000) ?: number("datetaken") ?: number("date_taken_ms")
        }
    }.getOrNull()

    override suspend fun publish(path: String, name: String, mime: String, kind: Kind, changed: Long?): String = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, kind.folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(if (kind == Kind.PHOTO) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw CompressionException("Couldn't save to ${kind.folder}")
        try {
            resolver.openOutputStream(uri)!!.use { out -> File(path).inputStream().use { it.copyTo(out, 1 shl 20) } }
            // Same date as the original, so it lands beside it in the gallery even when the file holds no date.
            if (changed != null) runCatching { fileOf(uri)?.setLastModified(changed) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) { resolver.delete(uri, null, null); throw e }
        uri.toString()
    }

    private fun fileOf(uri: Uri): File? = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0)?.let(::File) else null }

    override fun play(address: String, mime: String) = launch(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(address), mime))

    override fun player(address: String) = AndroidPlayer(context, address)

    override fun share(addresses: List<String>, mime: String) {
        val uris = ArrayList(addresses.map(Uri::parse))
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.type = mime
        // Clip data is what carries the read permission past the share sheet.
        intent.clipData = android.content.ClipData.newUri(context.contentResolver, "Kova", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
        // This app accepts shared videos itself, so it is kept out of its own share sheet.
        val self = arrayOf(android.content.ComponentName(context, MainActivity::class.java))
        launch(Intent.createChooser(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, self))
    }

    private fun launch(intent: Intent) {
        try { activity.get()?.startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
        catch (e: android.content.ActivityNotFoundException) { (context as KovaApp).state.toast = "No app here can open this" }
    }

    override suspend fun exists(address: String) = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.openFileDescriptor(Uri.parse(address), "r")?.use { true } ?: false }.getOrDefault(false)
    }

    override suspend fun delete(address: String) = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.delete(Uri.parse(address), null, null) > 0 }.getOrDefault(false)
    }

    override fun canDeleteOriginal(source: String) = Build.VERSION.SDK_INT >= 30 && originals.entry(source) != null

    override suspend fun deleteOriginals(sources: List<String>): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val uris = sources.mapNotNull(originals::entry)
        return runCatching { activity.get()?.confirm(MediaStore.createDeleteRequest(context.contentResolver, uris)) ?: false }.getOrDefault(false)
    }

    override fun exportText(suggestedName: String, text: String) { activity.get()?.saveText(suggestedName, text) }
    override fun importText(onText: (String) -> Unit) { activity.get()?.openText(onText) }

    private var askedToNotify = false
    override fun onQueue(active: Boolean, title: String, fraction: Double, remaining: Int, paused: Boolean) {
        // Asked when there is something to notify about, and once per run of the app.
        if (active && !askedToNotify) { askedToNotify = true; activity.get()?.askNotifications() }
        if (active) QueueService.show(context, title, (fraction * 100).toInt(), remaining, paused) else QueueService.hide(context)
    }

    /** Two photos at once halve the wait, where there are cores and memory for it. */
    override val lanes by lazy {
        val memory = context.getSystemService(android.app.ActivityManager::class.java).let { m -> android.app.ActivityManager.MemoryInfo().also(m::getMemoryInfo).totalMem }
        if (Runtime.getRuntime().availableProcessors() >= 6 && memory > 5_000_000_000 && Runtime.getRuntime().maxMemory() >= 500_000_000) 2 else 1
    }

    override val restricted get() = !context.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    override fun askUnrestricted(then: () -> Unit) { activity.get()?.askUnrestricted(then) ?: then() }

    override fun onQueueFinished(done: Int, kind: Kind, savedBytes: Long) {
        if (activity.get()?.visible != true) QueueService.announce(context, done, kind.word, savedBytes)
    }
}
