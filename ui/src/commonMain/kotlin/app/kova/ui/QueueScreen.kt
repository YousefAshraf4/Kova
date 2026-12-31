package app.kova.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kova.core.*
import kotlin.math.roundToInt

@Composable
fun QueueScreen(state: AppState) {
    val done = state.jobs.filter { it.status == JobStatus.DONE && !it.resultDeleted }
    var askStop by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf<List<Job>?>(null) }
    var askDiscard by remember { mutableStateOf<List<Job>?>(null) }
    Framework(top = {
    TopBar(if (state.paused) "Paused" else if (state.running) "Compressing" else "Results", state::home) {
        if (state.running) Quiet("Stop all", Modifier.offset(x = 8.dp)) { askStop = true }
    }
    }, bottom = {
    if (state.running) Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var restricted by remember { mutableStateOf(state.platform.restricted) }
        Hint(if (state.paused) "Nothing is lost. Kova goes on exactly where it stopped." else "You can lock the screen or use other apps. Kova keeps going.", centered = true)
        if (restricted) Quiet("Don't let Android stop it") { state.platform.askUnrestricted { restricted = state.platform.restricted } }
        if (state.paused) MainButton("Resume", Modifier.fillMaxWidth(), Icons.Rounded.PlayArrow, onClick = state::resume)
        else SideButton("Pause", Modifier.fillMaxWidth(), Icons.Rounded.Pause, onClick = state::pause)
    }
    if (!state.running && done.isNotEmpty()) {
        val originals = state.deletable()
        Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val results = state.discardable()
            ButtonRow(*listOfNotNull(
                if (originals.isNotEmpty()) Action(if (originals.size == 1) "Delete original" else "Delete originals") { askDelete = originals } else null,
                Action("Delete compressed") { askDiscard = results },
            ).toTypedArray())
            MainButton(if (done.size > 1) "Share all" else "Share", Modifier.fillMaxWidth(), Icons.Rounded.Share) { state.platform.share(done.flatMap { it.result!!.addresses }, done[0].result!!.mime) }
        }
    }
    }) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 6.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!state.running && done.isNotEmpty() && state.jobs.size > 1) item {
            val before = done.sumOf { it.result!!.before }; val after = done.sumOf { it.result!!.after }
            Panel {
                Text(bytes((before - after).coerceAtLeast(0)), style = MaterialTheme.typography.displaySmall)
                Text("saved on ${count(done.size, done[0].kind.word)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp)); SizeBar(before, after); Spacer(Modifier.height(8.dp))
                Hint("${bytes(before)} to ${bytes(after)}. Saved in ${state.platform.outputPlace(done[0].kind)}.")
            }
        }
        items(state.jobs, key = { it.id }) { JobCard(state, it, { askDelete = listOf(it) }) { askDiscard = listOf(it) } }
    }
    }
    if (askStop) Confirm("Stop compressing?", "Finished files are kept. The rest are cancelled.", "Stop", { askStop = false }, state::cancelAll)
    askDelete?.let { list -> Confirm(if (list.size == 1) "Delete the original?" else "Delete ${list.size} originals?", "The compressed ${list[0].kind.word}${if (list.size == 1) " stays" else "s stay"}. This frees ${bytes(list.sumOf { it.clip.sizeBytes })} and can't be undone.", if (list.size == 1) "Delete" else "Delete all", { askDelete = null }) { state.deleteOriginals(list) } }
    askDiscard?.let { list ->
        val word = list[0].kind.word; val one = list.size == 1
        Confirm(if (one) "Delete the compressed $word?" else "Delete ${list.size} compressed ${word}s?",
            if (list.any { it.originalDeleted }) "The original${if (one) " is" else "s are"} already deleted, so nothing would be left. This can't be undone."
            else "The original${if (one) " stays as it is" else "s stay as they are"}. This can't be undone.", if (one) "Delete" else "Delete all", { askDiscard = null }) { state.deleteResults(list) }
    }
}

@Composable
private fun JobCard(state: AppState, job: Job, onDelete: () -> Unit, onDiscard: () -> Unit) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Picture(job.clip.thumb, Modifier.size(76.dp, 56.dp).clip(MaterialTheme.shapes.small))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(job.clip.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint(when (job.status) {
                JobStatus.WAITING -> "Waiting, ${bytes(job.clip.sizeBytes)}"
                JobStatus.RUNNING -> if (state.paused) "Paused" else if (job.kind == Kind.PHOTO) "Compressing" else running(job.progress)
                JobStatus.DONE -> if (job.resultDeleted) "Compressed ${job.kind.word} deleted" else job.result!!.let { if (state.jobs.size == 1) "Done in ${clock(it.seconds)}" else "${bytes(it.before)} to ${bytes(it.after)} in ${clock(it.seconds)}" }
                JobStatus.KEPT -> "Original kept"
                JobStatus.FAILED -> "Failed"
                JobStatus.CANCELLED -> "Cancelled"
            }, color = if (job.status == JobStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when (job.status) {
            JobStatus.RUNNING -> Text("${(job.progress.fraction * 100).toInt()}%", style = MaterialTheme.typography.titleLarge)
            JobStatus.DONE -> if (!job.resultDeleted) job.result!!.let { SavedBadge(it.before, it.after) }
            else -> {}
        }
        if (!job.finished) IconButton({ state.cancel(job) }) { Icon(Icons.Rounded.Close, "Cancel ${job.clip.name}") }
    }
    if (job.status == JobStatus.RUNNING) {
        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator({ job.progress.fraction.toFloat() }, Modifier.fillMaxWidth(), drawStopIndicator = {})
        Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
            val p = job.progress
            Column(Modifier.weight(1f)) {
                Hint("New size so far")
                Text(bytes(p.bytesSoFar), maxLines = 1, softWrap = false, style = MaterialTheme.typography.headlineSmall)
            }
            Figure("Expected", p.bytesExpected?.let { "about ${bytes(it)}" } ?: "…")
            Spacer(Modifier.width(20.dp))
            Figure("Original", bytes(job.clip.sizeBytes))
        }
        job.progress.note?.let { Hint(it, Modifier.padding(top = 8.dp)) }
    }
    if (!job.resultDeleted) job.message?.let { Hint(it, Modifier.padding(top = 10.dp)) }
    val r = job.result.takeIf { !job.resultDeleted }
    val alone = state.jobs.size == 1
    if (r != null && alone) {
        Text(bytes(r.after), Modifier.padding(top = 18.dp, bottom = 10.dp), style = MaterialTheme.typography.displayMedium)
        SizeBar(r.before, r.after)
        Row(Modifier.padding(top = 8.dp)) { Hint("Saved in ${state.platform.outputPlace(job.kind)}", Modifier.weight(1f)); Hint("Original ${bytes(r.before)}") }
    }
    if (r != null && !job.originalDeleted) SideButton("Compare with original", Modifier.fillMaxWidth().padding(top = 12.dp), Icons.Rounded.Compare) { state.open(Screen.CompareJob(job.id)) }
    if (r != null) QuietRow(Modifier.padding(top = 4.dp)) {
        Quiet(if (job.kind == Kind.PHOTO) "Open" else "Play") { state.play(r) }
        if (!alone) Quiet("Share") { state.platform.share(r.addresses, r.mime) }
        if (job.originalDeleted) Hint("Original deleted", Modifier.padding(horizontal = 12.dp))
    }
    if (r != null && !alone) QuietRow {
        if (!job.originalDeleted && state.platform.canDeleteOriginal(job.clip.source)) Quiet("Delete original", onClick = onDelete)
        Quiet("Delete compressed", onClick = onDiscard)
    }
    if (job.status == JobStatus.FAILED || job.status == JobStatus.CANCELLED) QuietRow(Modifier.padding(top = 8.dp)) { Quiet("Try again") { state.retry(job) } }
}

@Composable
private fun Figure(label: String, value: String) = Column(horizontalAlignment = Alignment.End) {
    Hint(label)
    // As tall as the large figure beside it, so labels and figures line up.
    Text(value, maxLines = 1, softWrap = false, style = MaterialTheme.typography.titleSmall.copy(lineHeight = MaterialTheme.typography.headlineSmall.lineHeight))
}

private fun running(p: Progress): String {
    val left = p.etaSeconds?.let { "${clock(it)} left" } ?: "Starting"
    return if (p.speed > 0.05) "$left, ${(p.speed * 10).roundToInt() / 10.0}× speed" else left
}
