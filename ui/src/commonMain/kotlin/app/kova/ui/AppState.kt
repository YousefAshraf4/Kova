package app.kova.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import app.kova.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.decodeToImageBitmap

enum class Theme(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

sealed interface Screen {
    data object Home : Screen
    data object Setup : Screen
    data class EditClip(val id: Int) : Screen
    data object Options : Screen
    /** Before compressing, from a sample. */
    data class Compare(val id: Int) : Screen
    /** After compressing, from the finished file. */
    data class CompareJob(val id: Int) : Screen
    data object Queue : Screen
    data object Preferences : Screen
}

@Stable
class Clip(val id: Int, val source: String, val kind: Kind) {
    var name by mutableStateOf(if (kind == Kind.PHOTO) "Photo" else "Video")
    var sizeBytes by mutableStateOf(0L)
    var changed: Long? = null
    var info by mutableStateOf<MediaInfo?>(null)
    var photo by mutableStateOf<PhotoInfo?>(null)
    val known get() = info != null || photo != null
    var error by mutableStateOf<String?>(null)
    var thumb by mutableStateOf<ImageBitmap?>(null)
    var edit by mutableStateOf(Edit())
    /** Size measured from a sample, valid only for these exact settings. */
    var measured by mutableStateOf<Pair<Pair<Settings, Edit>, Long>?>(null)
    var measuredPhoto by mutableStateOf<Pair<PhotoSettings, Long>?>(null)
}

enum class JobStatus { WAITING, RUNNING, DONE, KEPT, FAILED, CANCELLED }

@Stable
class Job(val id: Int, val clip: Clip, val settings: Settings, val photoSettings: PhotoSettings, val edit: Edit) {
    val kind get() = clip.kind
    var status by mutableStateOf(JobStatus.WAITING)
    var progress by mutableStateOf(Progress(0.0))
    var message by mutableStateOf<String?>(null)
    var result by mutableStateOf<Done?>(null)
    var originalDeleted by mutableStateOf(false)
    var resultDeleted by mutableStateOf(false)
    val finished get() = status != JobStatus.WAITING && status != JobStatus.RUNNING
}

@Serializable
data class Done(val name: String, val addresses: List<String>, val mime: String, val before: Long, val after: Long, val width: Int, val height: Int, val seconds: Double) {
    val kind get() = if (mime.startsWith("image")) Kind.PHOTO else Kind.VIDEO
}

@Serializable
data class Saved(
    val settings: Settings = Preset.BALANCED.applyTo(Settings()),
    val photo: PhotoSettings = PhotoPreset.SAME.applyTo(PhotoSettings()),
    val theme: Theme = Theme.SYSTEM,
    val history: List<Done> = emptyList(),
    /** Counts photos as well. The name is older than they are. */
    val videosDone: Int = 0,
    val bytesSaved: Long = 0,
    /** Which defaults these settings started from. Files from before 0.7 don't say. */
    val defaults: Int = 0,
)

/** What the settings file holds. */
@Serializable
private data class Exported(val video: Settings, val photo: PhotoSettings)

sealed interface Outlook {
    /** [plan] is null for photos. */
    data class Ready(val plan: Plan?, val bytes: Long, val measured: Boolean) : Outlook
    data class Impossible(val reason: String) : Outlook
}

/** Everything the compare screen shows. */
class Comparison(
    /** Photos have no [source] and [result] to play. */
    val source: String?, val result: String?, val match: Match, val crop: Crop, val rotation: Int,
    val before: ImageBitmap, val after: ImageBitmap, val bytesBefore: Long, val bytesAfter: Long, val workDir: String?,
)

/** The whole app's state. Lives as long as the process, so closing the screen doesn't stop the queue. */
@Stable
class AppState(val platform: Platform, private val scope: CoroutineScope = MainScope()) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true; prettyPrint = true }
    private var nextId = 1

    var saved by mutableStateOf(load())
        private set
    val settings get() = saved.settings
    val photoSettings get() = saved.photo
    /** What the current batch holds. */
    var kind by mutableStateOf(Kind.VIDEO)
        private set
    val screens = mutableStateListOf<Screen>(Screen.Home)
    val screen get() = screens.last()
    val clips = mutableStateListOf<Clip>()
    val jobs = mutableStateListOf<Job>()
    var toast by mutableStateOf<String?>(null)
    val running get() = jobs.any { !it.finished }
    private var worker: kotlinx.coroutines.Job? = null
    /** What is being worked on. Photos may run side by side. */
    private val active = mutableMapOf<Job, kotlinx.coroutines.Job>()
    private val gate = Gate()
    var paused by mutableStateOf(false)
        private set
    /** Android ended Kova in the middle of a queue. */
    var interrupted by mutableStateOf(platform.readText(BUSY) == "yes")
        private set

    private fun load(): Saved {
        val old = platform.readText(STATE)?.let { runCatching { json.decodeFromString<Saved>(it) }.getOrNull() } ?: return Saved(defaults = DEFAULTS)
        if (old.defaults >= DEFAULTS) return old
        // "Same quality" was only the default in 0.7, and far too slow for everyday videos. Presets that changed keep their name.
        val v = old.settings; val p = old.photo
        val wasSmall = v.mode == SizeMode.QUALITY && v.quality == 30 && v.shortSide in setOf(480, 720)
        // From here on someone chose it.
        if (old.defaults == 8) return old.copy(defaults = DEFAULTS, settings = if (wasSmall) Preset.SMALL.applyTo(v) else v)
        return old.copy(defaults = DEFAULTS,
            settings = if (wasSmall) Preset.SMALL.applyTo(v) else if (Preset.of(v) == Preset.SAME || v.mode == SizeMode.QUALITY && (v.quality == 50 && v.shortSide == 1080 || v.quality == 75 && v.shortSide == 0)) Preset.BALANCED.applyTo(v).copy(effort = Effort.FAST) else v,
            photo = if (old.defaults < 7 && (PhotoPreset.of(p) == PhotoPreset.BALANCED || p.mode == SizeMode.QUALITY && p.quality == 90 && p.longSide == 0)) PhotoPreset.SAME.applyTo(p) else p)
    }
    private fun save(value: Saved) { saved = value; platform.writeText(STATE, json.encodeToString(value)) }

    fun open(s: Screen) { if (screen != s) screens += s }
    fun back() {
        if (screens.size > 1) screens.removeAt(screens.lastIndex)
        if (screen == Screen.Home) clearClips()
    }

    fun home() { while (screens.size > 1) screens.removeAt(screens.lastIndex); clearClips() }

    private fun clearClips() {
        clips.filter { c -> jobs.none { it.clip === c && !it.finished } }.forEach { platform.release(it.source) }
        clips.clear()
    }

    fun update(change: (Settings) -> Settings) = save(saved.copy(settings = change(saved.settings).normalized()))
    fun updatePhoto(change: (PhotoSettings) -> PhotoSettings) { save(saved.copy(photo = change(saved.photo).normalized())); measurePhotos() }
    fun setTheme(t: Theme) = save(saved.copy(theme = t))
    fun resetSettings() { save(saved.copy(settings = Saved().settings, photo = Saved().photo)); toast = "Settings are back to their defaults" }
    fun exportSettings() = platform.exportText("kova-settings.json", json.encodeToString(Exported(saved.settings, saved.photo)))
    fun importSettings() = platform.importText { text ->
        // Files from before photos hold the video settings alone.
        val e = runCatching { json.decodeFromString<Exported>(text) }.getOrNull() ?: runCatching { Exported(json.decodeFromString<Settings>(text), saved.photo) }.getOrNull()
        if (e != null) { update { e.video }; updatePhoto { e.photo }; toast = "Settings imported" } else toast = "That file doesn't hold Kova settings"
    }

    // --- choosing ------------------------------------------------------------

    /** Waits for the answer to a question about access. */
    var asking by mutableStateOf<(() -> Unit)?>(null)
        private set

    private fun withAccess(then: () -> Unit) { if (platform.access == Access.NOT_ASKED) asking = then else then() }
    fun answerAccess(yes: Boolean) {
        val then = asking ?: return
        asking = null
        if (yes) platform.askAccess(then) else { platform.skipAccess(); then() }
    }

    fun pick(kind: Kind) = withAccess { platform.pick(kind, ::add) }
    fun browse() = withAccess { platform.browseFiles(::add) }
    /** Files shared from another app. */
    fun received(sources: List<String>) = withAccess { add(sources) }

    /** Said when Android took the place out before Kova could read it. */
    private fun placeNote(clip: Clip, missing: Boolean) = if (!missing || !platform.placeMayBeBlanked(clip.source)) null
        else "Android hid where this was taken, so the new ${clip.kind.word} doesn't have the place." + if (platform.access == Access.FULL) "" else " Allow access in Kova's settings to keep it."
    private fun notes(vararg all: String?) = all.filterNotNull().joinToString(" ").ifEmpty { null }

    fun add(sources: List<String>) {
        val new = sources.distinct().filter { s -> clips.none { it.source == s } }.groupBy(platform::kindOf)
        val now = if (clips.isNotEmpty() && kind in new) kind else new.keys.firstOrNull() ?: return
        if (new.size > 1) toast = "Photos and videos are done separately. These are the ${now.word}s."
        if (now != kind) clearClips()
        kind = now
        val added = new.getValue(now).map { Clip(nextId++, it, now) }
        clips += added
        while (screens.size > 1) screens.removeAt(screens.lastIndex)
        open(Screen.Setup)
        // One at a time: opening many large videos at once is slower and uses more memory.
        scope.launch { added.forEach { inspect(it) }; measurePhotos() }
    }

    private suspend fun inspect(clip: Clip) {
        try {
            val f = withContext(Dispatchers.Default) { platform.describe(clip.source) }
            clip.name = f.name; clip.sizeBytes = f.sizeBytes; clip.changed = f.changed
            if (clip.kind == Kind.PHOTO) {
                clip.photo = platform.photos.probe(clip.source).also { clip.sizeBytes = it.sizeBytes }
                clip.thumb = decode(platform.photos.picture(clip.source, 640))
                return
            }
            val info = platform.compressor.probe(clip.source, f.sizeBytes)
            clip.info = info
            clip.thumb = decode(platform.compressor.frame(clip.source, info, minOf(1.0, info.durationSec / 3), 480))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { if (!clip.known) clip.error = e.message ?: "Can't open this file" }
    }

    fun remove(clip: Clip) { clips -= clip; platform.release(clip.source); if (clips.isEmpty()) back() }
    fun clip(id: Int) = clips.firstOrNull { it.id == id }

    private var measuring: kotlinx.coroutines.Job? = null

    /** Photos are quick to compress, so the size on screen comes from really doing it, shortly after a setting changes. */
    private fun measurePhotos() {
        measuring?.cancel()
        if (kind != Kind.PHOTO) return
        val s = wanted()
        measuring = scope.launch {
            delay(300)
            for (c in clips.filter { it.photo != null && it.measuredPhoto?.first != s }.take(12)) try {
                val r = platform.photos.compress(c.source, s)
                c.measuredPhoto = s to if (r.pointless) c.sizeBytes else r.bytes
                withContext(Dispatchers.Default) { platform.files.delete(r.workDir) }
            } catch (e: CompressionException) { c.error = e.message; c.photo = c.photo.takeIf { s.mode == SizeMode.TARGET_SIZE } }
        }
    }
    /** The name doesn't change the size. */
    private fun wanted() = photoSettings.copy(suffix = "")

    private fun photoOutlook(clip: Clip): Outlook? {
        val info = clip.photo ?: return clip.error?.let { Outlook.Impossible(it) }
        val s = wanted()
        clip.measuredPhoto?.takeIf { it.first == s }?.let { return Outlook.Ready(null, it.second, true) }
        // The rest of a large batch is judged by the ones that were measured.
        val known = clips.mapNotNull { c -> c.measuredPhoto?.takeIf { it.first == s }?.let { it.second.toDouble() / platform.photos.guess(c.photo!!, s).coerceAtLeast(1) } }
        val lean = if (known.isEmpty()) 1.0 else known.average()
        return Outlook.Ready(null, (platform.photos.guess(info, s) * lean).toLong().coerceAtMost(clip.sizeBytes), false)
    }

    fun outlook(clip: Clip): Outlook? {
        if (clip.kind == Kind.PHOTO) return photoOutlook(clip)
        val info = clip.info ?: return clip.error?.let { Outlook.Impossible(it) }
        return try {
            val plan = platform.compressor.plan(info, settings, clip.edit)
            val measured = clip.measured?.takeIf { it.first == settings to clip.edit }?.second
            Outlook.Ready(plan, measured ?: plan.estimatedBytes, measured != null)
        } catch (e: CompressionException) { Outlook.Impossible(e.message!!) }
    }

    suspend fun frame(clip: Clip, at: Double, side: Int = 960): ImageBitmap? = clip.info?.let {
        try { decode(platform.compressor.frame(clip.source, it, at, side)) } catch (e: CompressionException) { null }
    }

    private suspend fun stills(before: String, after: String, bytesBefore: Long, bytesAfter: Long) = Comparison(null, null, STILL, WHOLE, 0,
        decode(platform.photos.picture(before, 2560)), decode(platform.photos.picture(after, 2560)), bytesBefore, bytesAfter, null)

    /** Compresses a few seconds of [clip]. The caller hands the result to [close]. */
    suspend fun compare(clip: Clip, onProgress: (Double) -> Unit): Comparison {
        if (clip.kind == Kind.PHOTO) {
            val s = wanted()
            // The size on the last screen may still be in the making. Doing both at once would take twice as long.
            measuring?.cancel()
            val r = try { platform.photos.compress(clip.source, s) { onProgress(it.fraction * 0.8) } } catch (e: Throwable) { measurePhotos(); throw e }
            try {
                val size = if (r.pointless) clip.sizeBytes else r.bytes
                clip.measuredPhoto = s to size
                return stills(clip.source, if (r.pointless) clip.source else r.file, clip.sizeBytes, size)
            } finally { withContext(NonCancellable + Dispatchers.Default) { platform.files.delete(r.workDir) }; measurePhotos() }
        }
        val key = settings to clip.edit
        val r = platform.compressor.sample(clip.source, clip.info!!, key.first, key.second) { onProgress(it.fraction) }
        try {
            // What wouldn't get smaller is kept as it is.
            val size = if (key.second.isEmpty) minOf(r.estimatedBytes, clip.sizeBytes) else r.estimatedBytes
            clip.measured = key to size
            return Comparison(clip.source, r.video, r.match, key.second.crop ?: WHOLE, key.first.rotation,
                decode(r.before), decode(r.after), clip.sizeBytes, size, r.workDir)
        } catch (e: Throwable) { platform.files.delete(r.workDir); throw e }
    }

    /** The finished video of [job]. When it was split, this is the first part. */
    suspend fun compare(job: Job): Comparison {
        val d = job.result!!
        val c = job.clip
        if (job.kind == Kind.PHOTO) return stills(c.source, d.addresses[0], d.before, d.after)
        val (before, after) = platform.compressor.stills(c.source, c.info!!, d.addresses[0], job.settings, job.edit)
        return Comparison(c.source, d.addresses[0], platform.compressor.match(c.info!!, job.settings, job.edit), job.edit.crop ?: WHOLE, job.settings.rotation,
            decode(before), decode(after), d.before, d.after, null)
    }

    fun close(c: Comparison) { c.workDir?.let { dir -> scope.launch(Dispatchers.Default) { platform.files.delete(dir) } } }

    private suspend fun decode(bytes: ByteArray) = withContext(Dispatchers.Default) { bytes.decodeToImageBitmap() }

    // --- compressing ---------------------------------------------------------

    fun start() {
        val ready = clips.filter { outlook(it) is Outlook.Ready }
        if (ready.isEmpty()) return
        measuring?.cancel()
        jobs.removeAll { it.finished }
        jobs += ready.map { Job(nextId++, it, settings, photoSettings, it.edit) }
        clips.clear()
        while (screens.size > 1) screens.removeAt(screens.lastIndex)
        open(Screen.Queue)
        work()
    }

    /** Freezes the work where it is. Nothing that was done gets lost. */
    fun pause() { if (!running || paused) return; paused = true; gate.pause(); tell() }
    fun resume() { if (!paused) return; paused = false; gate.resume(); tell() }
    fun dismissInterrupted() { interrupted = false; platform.writeText(BUSY, "") }

    /** Tells the platform where the queue stands. */
    private fun tell() {
        val now = active.keys.firstOrNull() ?: return
        val waiting = jobs.count { it.status == JobStatus.WAITING }
        if (now.kind == Kind.VIDEO) platform.onQueue(true, now.clip.name, now.progress.fraction, waiting, paused)
        else { val ended = jobs.count { it.finished }; platform.onQueue(true, "photos", ended.toDouble() / jobs.size, waiting, paused) }
    }

    /** One video already keeps the whole processor busy. A photo doesn't, but large ones need a lot of memory. */
    private fun fits(job: Job) = active.isEmpty() || job.kind == Kind.PHOTO && active.size < platform.lanes &&
        (active.keys + job).all { j -> j.clip.photo?.let { it.width.toLong() * it.height <= 17_000_000 } == true }

    private fun work() {
        if (worker?.isActive == true) return
        platform.writeText(BUSY, "yes")
        worker = scope.launch {
            val batch = mutableSetOf<Job>()
            try {
                while (true) {
                    val job = jobs.firstOrNull { it.status == JobStatus.WAITING } ?: break
                    batch += job
                    while (!fits(job)) active.values.first().join()
                    gate.pass()
                    // It may have been cancelled during the wait.
                    if (job.status != JobStatus.WAITING) continue
                    job.status = JobStatus.RUNNING
                    active[job] = launch(gate) { try { process(job) } finally { active -= job } }
                }
                while (active.isNotEmpty()) active.values.first().join()
            } finally {
                paused = false; gate.resume()
                platform.writeText(BUSY, "")
                platform.onQueue(false, "", 1.0, 0, false)
            }
            val done = batch.filter { it.status == JobStatus.DONE }
            if (done.isNotEmpty()) platform.onQueueFinished(done.size, done[0].kind, done.sumOf { it.result!!.before - it.result!!.after })
        }
    }

    private suspend fun process(job: Job) {
        val clip = job.clip
        val began = clock(gate)
        var last = -1
        fun report(p: Progress) {
            val percent = (p.fraction * 100).toInt()
            if (percent != last) { last = percent; tell() }
        }
        report(Progress(0.0))
        try {
            if (job.kind == Kind.PHOTO) { processPhoto(job, began, ::report); return }
            val r = platform.compressor.compress(clip.source, clip.info!!, job.settings, job.edit) { p ->
                scope.launch { if (job.status == JobStatus.RUNNING) { job.progress = p; report(p) } }
            }
            try {
                if (r.pointless) {
                    job.status = JobStatus.KEPT
                    job.message = kept(job.settings.mode, "resolution")
                } else {
                    val base = clip.name.substringBeforeLast('.').ifBlank { "video" }
                    val addresses = r.files.mapIndexed { i, path ->
                        val part = if (r.files.size > 1) "_part${i + 1}" else ""
                        withContext(Dispatchers.Default) { platform.publish(path, "$base${job.settings.suffix}$part.${r.plan.container.extension}", r.plan.container.mime, Kind.VIDEO, clip.changed) }
                    }
                    val done = Done(clip.name, addresses, r.plan.container.mime, clip.sizeBytes, r.bytes, r.plan.width, r.plan.height, began())
                    finish(job, done, notes(alike(r.likeness), r.endsAt?.let { "The original is damaged after ${clock(it)}. Everything before that was kept." }, placeNote(clip, r.placeBlanked)))
                }
            } finally { platform.files.delete(r.workDir) }
        } catch (e: CancellationException) {
            job.status = JobStatus.CANCELLED
            throw e
        } catch (e: Exception) {
            job.status = JobStatus.FAILED
            job.message = (e as? CompressionException)?.message ?: "Couldn't save the ${job.kind.word}: ${e.message}"
            lastLog = (e as? CompressionException)?.log.orEmpty().ifEmpty { e.stackTraceToString() }
        }
    }

    private fun kept(mode: SizeMode, other: String) = if (mode == SizeMode.SAME) "Already as compact as it can be without looking different, so the original was kept. Balanced makes it smaller."
        else "Already compact. The result wasn't smaller, so nothing was saved. Try a lower quality or $other."
    private fun alike(likeness: Double?) = if (likeness == null) null else "Measured against the original: no visible difference."

    private fun finish(job: Job, done: Done, message: String?) {
        job.result = done
        job.message = message
        job.status = JobStatus.DONE
        save(saved.copy(history = (listOf(done) + saved.history).take(100), videosDone = saved.videosDone + 1,
            bytesSaved = saved.bytesSaved + (done.before - done.after).coerceAtLeast(0)))
    }

    private suspend fun processPhoto(job: Job, began: () -> Double, report: (Progress) -> Unit) {
        val clip = job.clip
        val r = platform.photos.compress(clip.source, job.photoSettings) { p -> scope.launch { if (job.status == JobStatus.RUNNING) { job.progress = p; report(p) } } }
        try {
            if (r.pointless) {
                job.status = JobStatus.KEPT
                job.message = kept(job.photoSettings.mode, "size")
            } else {
                val base = clip.name.substringBeforeLast('.').ifBlank { "photo" }
                val address = withContext(Dispatchers.Default) { platform.publish(r.file, "$base${job.photoSettings.suffix}.${r.kind.extension}", r.kind.mime, Kind.PHOTO, clip.changed) }
                finish(job, Done(clip.name, listOf(address), r.kind.mime, clip.sizeBytes, r.bytes, r.width, r.height, began()), notes(alike(r.likeness), r.note, placeNote(clip, job.photoSettings.keepMetadata && clip.photo?.hasPlace == true)))
            }
        } finally { platform.files.delete(r.workDir) }
    }

    /** Technical details of the last failure, for a bug report. */
    var lastLog by mutableStateOf("")
        private set

    fun cancel(job: Job) {
        when (job.status) {
            JobStatus.WAITING -> job.status = JobStatus.CANCELLED
            JobStatus.RUNNING -> active[job]?.cancel()
            else -> jobs -= job
        }
    }

    fun cancelAll() {
        jobs.filter { it.status == JobStatus.WAITING }.forEach { it.status = JobStatus.CANCELLED }
        active.values.toList().forEach { it.cancel() }
    }

    fun retry(job: Job) {
        val i = jobs.indexOf(job)
        if (i >= 0) { jobs[i] = Job(nextId++, job.clip, job.settings, job.photoSettings, job.edit); work() }
    }

    /** Originals of finished files. Whatever was kept, failed or cancelled has no smaller version and never belongs here. */
    fun deletable() = jobs.filter { it.status == JobStatus.DONE && !it.originalDeleted && !it.resultDeleted && platform.canDeleteOriginal(it.clip.source) }

    /** Only called after the user confirmed it. An original stays when its compressed version is gone. */
    fun deleteOriginals(chosen: List<Job>) = scope.launch {
        val list = chosen.filter { job -> job.result?.addresses?.all { platform.exists(it) } == true }
        if (list.size < chosen.size) toast = "Some compressed files are no longer there, so their originals were kept"
        if (list.isEmpty()) return@launch
        if (platform.deleteOriginals(list.map { it.clip.source })) { list.forEach { it.originalDeleted = true }; toast = if (list.size == 1) "Original deleted" else "Originals deleted" }
    }

    /** Compressed files that can go. Those whose original is gone too are only offered when nothing else is left to offer. */
    fun discardable() = jobs.filter { it.status == JobStatus.DONE && !it.resultDeleted }.let { all -> all.filter { !it.originalDeleted }.ifEmpty { all } }

    /** Only called after the user confirmed it. The originals stay as they are. */
    fun deleteResults(chosen: List<Job>) = scope.launch {
        val gone = chosen.filter { !it.resultDeleted && erase(it.result!!) }
        gone.forEach { it.resultDeleted = true }
        toast = if (gone.size < chosen.size) "Some files couldn't be deleted" else if (gone.size == 1) "Compressed ${gone[0].kind.word} deleted" else "Compressed ${gone[0].kind.word}s deleted"
    }
    fun deleteResult(d: Done) = scope.launch {
        if (erase(d)) jobs.filter { it.result == d }.forEach { it.resultDeleted = true } else toast = "Couldn't delete this ${d.kind.word}"
    }

    /** True once nothing of it is left. What is gone saves no space any more, so it leaves the total. */
    private suspend fun erase(d: Done): Boolean {
        d.addresses.forEach { platform.delete(it) }
        if (d.addresses.any { platform.exists(it) }) return false
        save(saved.copy(history = saved.history - d, videosDone = (saved.videosDone - 1).coerceAtLeast(0), bytesSaved = (saved.bytesSaved - (d.before - d.after).coerceAtLeast(0)).coerceAtLeast(0)))
        return true
    }
    fun forget(d: Done) = save(saved.copy(history = saved.history - d))
    fun play(d: Done) = scope.launch {
        if (platform.exists(d.addresses[0])) platform.play(d.addresses[0], d.mime) else { forget(d); toast = "That ${d.kind.word} is no longer on this device" }
    }

    companion object { private const val STATE = "state.json"; private const val BUSY = "busy"; private const val DEFAULTS = 9; private val WHOLE = Crop(0f, 0f, 1f, 1f); private val STILL = Match(listOf(0.0..0.0), 1.0) }
}
