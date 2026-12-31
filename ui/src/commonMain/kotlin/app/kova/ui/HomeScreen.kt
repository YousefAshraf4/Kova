package app.kova.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kova.core.*

@Composable
fun HomeScreen(state: AppState) = Framework({}) { LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
    item {
        Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.fillMaxWidth().sheet(RoundedCornerShape(24.dp), Yellow).padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Mark(Modifier.size(26.dp), tile = false)
                    Text("Kova", Modifier.weight(1f).padding(start = 10.dp).semantics { heading() }, color = Ink, style = MaterialTheme.typography.titleLarge)
                    RoundButton(Icons.Rounded.Settings, "Settings", Modifier.offset(x = 8.dp), Color.Transparent, Ink) { state.open(Screen.Preferences) }
                }
                Text("Make it smaller", Modifier.padding(top = 44.dp).widthIn(max = 300.dp), color = Ink, style = MaterialTheme.typography.displayMedium)
                Text(if (state.saved.videosDone == 0) "Everything happens on this device." else "${bytes(state.saved.bytesSaved)} saved so far.", Modifier.padding(top = 10.dp, bottom = 28.dp), color = Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    KindButton("Videos", Icons.Rounded.Movie, "Compress videos", Modifier.weight(1f)) { state.pick(Kind.VIDEO) }
                    KindButton("Photos", Icons.Rounded.Image, "Compress photos", Modifier.weight(1f)) { state.pick(Kind.PHOTO) }
                }
                TextButton({ state.browse() }, Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp), colors = ButtonDefaults.textButtonColors(contentColor = Ink)) { Text("Browse files instead") }
            }
            if (state.interrupted && state.jobs.isEmpty()) Panel {
                Text("Kova was closed before it finished", style = MaterialTheme.typography.titleMedium)
                Hint("Finished files are safe and your originals are untouched." + if (state.platform.restricted) " Some phones close apps while the screen is off. You can ask yours not to." else "", Modifier.padding(top = 4.dp))
                QuietRow(Modifier.padding(top = 4.dp)) {
                    if (state.platform.restricted) Quiet("Don't let Android stop it") { state.platform.askUnrestricted(state::dismissInterrupted) }
                    Quiet("OK", onClick = state::dismissInterrupted)
                }
            }
            if (state.jobs.isNotEmpty()) QueueCard(state)
        }
    }
    if (state.saved.history.isNotEmpty()) {
        item { Text("Finished", Modifier.padding(start = 20.dp, top = 28.dp, bottom = 6.dp), style = MaterialTheme.typography.titleLarge) }
        items(state.saved.history) { HistoryRow(state, it) }
    }
} }

/** The two things Kova does, side by side. */
@Composable
private fun KindButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) =
    Column(modifier.sheet(MaterialTheme.shapes.large, Ink).clip(MaterialTheme.shapes.large).clickable(onClickLabel = label, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).padding(18.dp)) {
        Icon(icon, null, Modifier.size(28.dp), tint = Yellow)
        Text(text, Modifier.padding(top = 22.dp), color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 1)
    }

@Composable
private fun QueueCard(state: AppState) = Panel(Modifier.clip(MaterialTheme.shapes.large).clickable { state.open(Screen.Queue) }) {
    val active = state.jobs.firstOrNull { it.status == JobStatus.RUNNING }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (state.paused) "Paused" else if (active != null) "Compressing" else "Last batch", style = MaterialTheme.typography.titleMedium)
            Hint(if (active != null) "${active.clip.name}, ${(active.progress.fraction * 100).toInt()}%" else "${state.jobs.count { it.status == JobStatus.DONE }} of ${state.jobs.size} finished")
        }
        Icon(Icons.Rounded.ChevronRight, null)
    }
    if (active != null) { Spacer(Modifier.height(12.dp)); LinearProgressIndicator({ active.progress.fraction.toFloat() }, Modifier.fillMaxWidth(), drawStopIndicator = {}) }
}

@Composable
private fun HistoryRow(state: AppState, d: Done) {
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (d.kind == Kind.PHOTO) "Open" else "Play") { state.play(d) }.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(d.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint("${bytes(d.before)} to ${bytes(d.after)}")
        }
        Spacer(Modifier.width(12.dp))
        SavedBadge(d.before, d.after)
        Box {
            IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, "More for ${d.name}") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Share") }, { menu = false; state.platform.share(d.addresses, d.mime) })
                DropdownMenuItem({ Text("Remove from list") }, { menu = false; state.forget(d) })
                DropdownMenuItem({ Text("Delete ${d.kind.word}") }, { menu = false; confirm = true })
            }
        }
    }
    if (confirm) Confirm("Delete this compressed ${d.kind.word}?", "It is removed from your device for good. The original isn't touched. If you already deleted that, this is your only copy.", "Delete", { confirm = false }) { state.deleteResult(d) }
}

@Composable
fun Confirm(title: String, text: String, action: String, onClose: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onClose, title = { Text(title) }, text = { Text(text) },
    confirmButton = { TextButton({ onClose(); onConfirm() }) { Text(action) } }, dismissButton = { TextButton(onClose) { Text("Keep") } },
)

fun count(n: Int, thing: String) = if (n == 1) "1 $thing" else "$n ${thing}s"
