package app.kova.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kova.core.*

@Composable
fun SetupScreen(state: AppState) {
    val photos = state.kind == Kind.PHOTO
    val target = if (photos) state.photoSettings.mode == SizeMode.TARGET_SIZE else state.settings.mode == SizeMode.TARGET_SIZE
    val outlooks = state.clips.map { it to state.outlook(it) }
    val ready = outlooks.mapNotNull { (c, o) -> (o as? Outlook.Ready)?.let { c to it } }
    val loading = outlooks.any { it.second == null }

    val alone = state.clips.size == 1
    Framework(top = {
        TopBar(if (alone) state.clips[0].name else count(state.clips.size, state.kind.word), state::back) {
        RoundButton(Icons.Rounded.Add, "Add ${state.kind.word}s") { state.platform.pick(state.kind, state::add) }
    }
    }, bottom = {
        MainButton(if (ready.size > 1) "Compress ${ready.size} ${state.kind.word}s" else "Compress", Modifier.fillMaxWidth().padding(16.dp, 12.dp), enabled = ready.isNotEmpty() && !loading, onClick = state::start)
    }) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 6.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (alone) outlooks[0].let { (c, o) -> ClipCard(state, c, o, true) }
        else LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(outlooks, key = { it.first.id }) { (c, o) -> ClipCard(state, c, o, false) }
        }
        Summary(state, ready.sumOf { it.first.sizeBytes }, ready.sumOf { it.second.bytes }, ready, loading)
        if (photos) PresetPicker(PhotoPreset.entries.map { Choice(it.label, it.hint, it == PhotoPreset.of(state.photoSettings)) { state.updatePhoto(it::applyTo) } })
        else PresetPicker(Preset.entries.map { Choice(it.label, it.hint, it == Preset.of(state.settings)) { state.update(it::applyTo) } })
        if (target) if (photos) PhotoTargetPanel(state) else TargetPanel(state)
        ButtonRow(*listOfNotNull(
            if (alone) Action("Compare", Icons.Rounded.Compare, ready.isNotEmpty()) { state.open(Screen.Compare(ready[0].first.id)) } else null,
            Action("Options", Icons.Rounded.Tune) { state.open(Screen.Options) },
        ).toTypedArray())
        Spacer(Modifier.height(8.dp))
    }
    }
}

/** Everything that most people never need to change. */
@Composable
fun OptionsScreen(state: AppState) {
    if (state.kind == Kind.PHOTO) return PhotoOptionsScreen(state)
    Framework(top = { TopBar("Options", state::back) }, bottom = { MainButton("Done", Modifier.fillMaxWidth().padding(16.dp, 12.dp), onClick = state::back) }) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 6.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel { Choices("Speed", Effort.entries, state.settings.effort, { it.label }, state.settings.effort.hint) { e -> state.update { it.copy(effort = e) } } }
        VideoFold(state); SoundFold(state); ChangesFold(state); FileFold(state)
        Spacer(Modifier.height(8.dp))
    }
    }
}

@Composable
private fun ClipCard(state: AppState, c: Clip, o: Outlook?, alone: Boolean) = Column(if (alone) Modifier.fillMaxWidth() else Modifier.width(200.dp)) {
    Box(Modifier.fillMaxWidth().aspectRatio(16 / 9f).clip(MaterialTheme.shapes.large)) {
        if (!c.known && c.error == null) Box(Modifier.fillMaxSize().background(LocalTones.current.track)) else Picture(c.thumb, Modifier.fillMaxSize())
        if (!c.known && c.error == null) CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp))
        if (!alone) FilledTonalIconButton({ state.remove(c) }, Modifier.align(Alignment.TopEnd).padding(4.dp), shape = MaterialTheme.shapes.medium) { Icon(Icons.Rounded.Close, "Remove ${c.name}") }
        if (c.info != null) FilledTonalButton({ state.open(Screen.EditClip(c.id)) }, Modifier.align(Alignment.BottomStart).padding(8.dp), shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Icon(if (c.edit.isEmpty) Icons.Rounded.ContentCut else Icons.Rounded.Check, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (c.edit.isEmpty) "Trim, crop" else "Edited")
        }
    }
    if (!alone && o is Outlook.Ready) QuietRow { Quiet("Compare") { state.open(Screen.Compare(c.id)) } }
    if (!alone) Text(c.name, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (!alone) c.photo?.let { Hint("${it.width}×${it.height}, ${bytes(c.sizeBytes)}", Modifier.padding(top = 4.dp)) }
    if (!alone) c.info?.let { Hint("${it.width}×${it.height}, ${clock(it.durationSec)}, ${bytes(c.sizeBytes)}", Modifier.padding(top = 4.dp)) }
    if (o is Outlook.Impossible) Hint(o.reason, Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.error)
}

/** The new size is what people come for, so it is the largest thing on the screen. */
@Composable
private fun Summary(state: AppState, before: Long, after: Long, ready: List<Pair<Clip, Outlook.Ready>>, loading: Boolean) = Column(Modifier.fillMaxWidth()) {
    if (ready.isEmpty()) { Hint(modifier = Modifier.heightIn(min = 136.dp), text = if (loading) "Reading the ${state.kind.word}…" else "Nothing to compress yet"); return@Column }
    Hint(if (ready.all { it.second.measured }) "New size" else "New size, about")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(bytes(after), Modifier.weight(1f), style = MaterialTheme.typography.displayMedium, maxLines = 1)
        SavedBadge(before, after)
    }
    Spacer(Modifier.height(10.dp)); SizeBar(before, after); Spacer(Modifier.height(8.dp))
    Row { Hint(hdrNote(ready) ?: "", Modifier.weight(1f).padding(end = 12.dp)); Hint("Original ${bytes(before)}") }
}

/** Only speaks up for HDR videos, since nothing changes for the others. */
private fun hdrNote(ready: List<Pair<Clip, Outlook.Ready>>): String? {
    val hdr = ready.mapNotNull { (clip, o) -> clip.info?.hdrName?.let { it to o.plan!!.hdr } }
    if (hdr.isEmpty()) return null
    val (from, to) = hdr[0]
    return when {
        hdr.all { it.second == null } -> "HDR is converted to normal colour" + if (hdr.size == ready.size) "" else " where needed"
        hdr.any { it.second == null } -> "HDR is kept where possible"
        hdr.size > 1 -> "HDR is kept"
        from == to -> "$from is kept"
        else -> "Kept as $to. Slower speeds keep $from."
    }
}

@Composable
private fun PresetPicker(choices: List<Choice>) = Column {
    val current = choices.first { it.on }
    val shown = choices.dropLast(1)
    // Four in a row, or two by two when the user has large text.
    Column(Modifier.fillMaxWidth().sheet(MaterialTheme.shapes.large, LocalTones.current.track).padding(4.dp)) {
        shown.chunked(if (LocalDensity.current.fontScale > 1.2f) 2 else 4).forEach { row ->
            Row {
                row.forEach { p ->
                    val on = p.on
                    val colors = MaterialTheme.colorScheme
                    Box(
                        Modifier.weight(1f).heightIn(min = 52.dp).clip(MaterialTheme.shapes.medium).background(if (on) colors.primary else Color.Transparent)
                            .selectable(on, role = Role.RadioButton) { p.pick() }.semantics { contentDescription = "${p.label}. ${p.hint}" },
                        contentAlignment = Alignment.Center,
                    ) { Text(short(p), Modifier.clearAndSetSemantics {}, color = if (on) colors.onPrimary else colors.onSurface, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
                }
            }
        }
    }
    Hint(if (current === choices.last()) "Your own settings. Pick one of these to start over." else current.hint, Modifier.padding(top = 8.dp))
}

/** The last one is always the user's own mix, which has no button. */
private class Choice(val label: String, val hint: String, val on: Boolean, val pick: () -> Unit)
private fun short(p: Choice) = when (p.label) { "Same quality" -> "Same"; "Fit to size" -> "Fit size"; else -> p.label }

@Composable
private fun TargetPanel(state: AppState) = Panel {
    val s = state.settings
    Choices("Stay under", SIZE_LIMITS, SIZE_LIMITS.firstOrNull { it.mb == s.targetMb }, { it?.let { l -> if (l.label.endsWith("MB")) l.label else "${l.label} ${trimNumber(l.mb)}" } ?: "" },
        "Other apps change their limits. Type the number if yours is different.") { l -> state.update { it.copy(targetMb = l!!.mb) } }
    NumberBox("Limit per file", trimNumber(s.targetMb), "MB", Modifier.fillMaxWidth(), decimal = true) { v -> if (v >= 0.5) state.update { it.copy(targetMb = v) } }
}

@Composable
private fun PhotoTargetPanel(state: AppState) = Panel {
    val s = state.photoSettings
    Choices("Stay under", PHOTO_LIMITS, PHOTO_LIMITS.firstOrNull { it == s.targetMb }, { it?.let { v -> if (v < 1) "${(v * 1000).toInt()} KB" else "${trimNumber(v)} MB" } ?: "" }) { v -> state.updatePhoto { it.copy(targetMb = v!!) } }
    NumberBox("Limit per photo", trimNumber(s.targetMb * 1000), "KB", Modifier.fillMaxWidth()) { v -> if (v >= 50) state.updatePhoto { it.copy(targetMb = v / 1000) } }
}

@Composable
private fun PhotoOptionsScreen(state: AppState) = Framework(top = { TopBar("Options", state::back) }, bottom = { MainButton("Done", Modifier.fillMaxWidth().padding(16.dp, 12.dp), onClick = state::back) }) {
    val s = state.photoSettings
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 6.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel {
            if (s.mode != SizeMode.TARGET_SIZE) Choices("Aim for", listOf(SizeMode.QUICK, SizeMode.SAME, SizeMode.QUALITY), s.mode, { if (it == SizeMode.SAME) "Same look" else "A quality" }, if (s.mode == SizeMode.SAME) "Each photo is compared with its original to find the smallest size that shows no difference." else null) { m -> state.updatePhoto { it.copy(mode = m) } }
            if (s.mode == SizeMode.QUALITY) Dial("Quality", "${s.quality}", s.quality.toFloat(), 10f..97f) { v -> state.updatePhoto { it.copy(quality = v.toInt()) } }
            Choices("Longest side", listOf(0, 4096, 3000, 2048, 1600, 1080), s.longSide, { if (it == 0) "Original" else "$it" }, "In pixels. Photos are never enlarged.") { v -> state.updatePhoto { it.copy(longSide = v) } }
            NumberBox("Custom longest side", if (s.longSide == 0) "" else "${s.longSide}", "px", Modifier.fillMaxWidth()) { v -> if (v >= 200) state.updatePhoto { it.copy(longSide = v.toInt()) } }
        }
        Panel {
            Choices("Format", listOf(false, true), s.toJpeg, { if (it) "JPEG" else "Automatic" },
                if (s.toJpeg) "Opens everywhere. HEIC photos lose their HDR and depth layers." else "JPEG and HEIC photos keep their format. PNG and WebP become JPEG when that is smaller and nothing is see-through.") { v -> state.updatePhoto { it.copy(toJpeg = v) } }
            Toggle("Keep all details", "Date, place, camera and everything else the original holds. Off removes them.", s.keepMetadata) { v -> state.updatePhoto { it.copy(keepMetadata = v) } }
            var suffix by remember { mutableStateOf(s.suffix) }
            OutlinedTextField(suffix, { v -> suffix = v.filter { it !in "/\\:*?\"<>|%" }.take(30); state.updatePhoto { it.copy(suffix = suffix) } }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
                label = { Text("Added to the name") }, supportingText = { Text("holiday$suffix.jpg, saved to ${state.platform.outputPlace(Kind.PHOTO)}") }, singleLine = true, shape = MaterialTheme.shapes.medium)
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun VideoFold(state: AppState) {
    val s = state.settings
    val quick = s.mode == SizeMode.QUICK
    Fold("Picture", "${if (s.autoCodec) "Auto" else s.codec.label}, ${if (s.shortSide == 0) (if (quick) "automatic size" else "original size") else "${s.shortSide}p"}, ${if (s.maxFps == 0) "original frame rate" else "${s.maxFps} fps"}", Icons.Rounded.Movie) {
        if (s.mode != SizeMode.TARGET_SIZE) {
            Choices("Aim for", listOf(SizeMode.SAME, SizeMode.QUALITY, SizeMode.BITRATE), s.mode, { when (it) { SizeMode.QUICK -> "Small and fast"; SizeMode.SAME -> "Same look"; SizeMode.QUALITY -> "A quality"; else -> "A bitrate" } }, if (s.mode == SizeMode.SAME) "Short pieces are compared with the original to find the smallest size that shows no difference." else if (quick) "A few seconds are tried first to find what makes this video smallest." else null) { m -> state.update { it.copy(mode = m) } }
            if (s.mode == SizeMode.QUALITY) Dial("Quality", "${s.quality}", s.quality.toFloat(), 0f..100f) { v -> state.update { it.copy(quality = v.toInt()) } }
            else if (s.mode == SizeMode.BITRATE) NumberBox("Video bitrate", "${s.videoKbps}", "kbps", Modifier.fillMaxWidth()) { v -> if (v >= 50) state.update { it.copy(videoKbps = v.toInt()) } }
        }
        val sides = listOf(0, 2160, 1440, 1080, 720, 480, 360)
        Choices("Resolution", sides, s.shortSide, { if (it == 0) (if (quick) "Auto" else "Original") else "${it}p" }, "Videos are never enlarged." + (if (quick && s.shortSide == 0) if (s.playsEverywhere) " Auto turns 1080p into 480p." else " Auto turns 4K into 1080p and 1080p into 720p." else "") + if (s.mode == SizeMode.TARGET_SIZE && s.shortSide == 0) " Lowered by itself when the limit is tight." else "") { v -> state.update { it.copy(shortSide = v) } }
        NumberBox("Custom short side", if (s.shortSide == 0) "" else "${s.shortSide}", "px", Modifier.fillMaxWidth()) { v -> if (v >= 120) state.update { it.copy(shortSide = v.toInt()) } }
        Choices("Highest frame rate", listOf(0, 60, 30, 24, 15), s.maxFps, { if (it == 0) "Original" else "$it" }) { v -> state.update { it.copy(maxFps = v) } }
        Choices("Codec", listOf(null) + VideoCodec.entries, s.codec.takeIf { !s.autoCodec }, { it?.label ?: "Auto" },
            if (!s.autoCodec) s.codec.hint else if (s.playsEverywhere) "H.264, because this one is for sharing and has to play anywhere." else "AV1 where this device plays it, because it makes the smallest files. Phones from before about 2021 and iPhones older than the 15 Pro may not open those. Pick H.264 for them.") { c -> state.update { it.copy(autoCodec = c == null, codec = c ?: it.codec) } }
        Toggle("Keep HDR", "Needs H.265 or AV1. Otherwise colours are converted for ordinary screens.", s.keepHdr) { v -> state.update { it.copy(keepHdr = v) } }
    }
}

@Composable
private fun SoundFold(state: AppState) {
    val s = state.settings
    Fold("Sound", if (s.removeAudio) "Removed" else if (s.mode == SizeMode.SAME) "Kept as it is" else "${s.audioKbps} kbps" + if (s.normalizeLoudness) ", levelled" else "", Icons.Rounded.VolumeUp) {
        Toggle("Remove sound", null, s.removeAudio) { v -> state.update { it.copy(removeAudio = v) } }
        if (s.removeAudio) return@Fold
        if (s.mode != SizeMode.SAME) Choices("Sound quality", listOf(64, 96, 128, 192, 256), s.audioKbps, { "$it" }, "Kilobits per second. Never more than the original has.") { v -> state.update { it.copy(audioKbps = v) } }
        Choices("Format", AudioCodec.entries, s.audioCodec, { it.label }, if (s.audioCodec == AudioCodec.OPUS) "Better at low bitrates. Some players can't open it inside MP4." else null) { v -> state.update { it.copy(audioCodec = v) } }
        Choices("Channels", listOf(0, 1, 2), s.audioChannels, { listOf("Original", "Mono", "Stereo")[it] }) { v -> state.update { it.copy(audioChannels = v) } }
        val tracks = state.clips.maxOfOrNull { it.info?.audio?.size ?: 0 } ?: 0
        if (tracks > 1) Choices("Track", listOf(-1) + (0 until tracks), s.audioTrack, { i ->
            if (i < 0) "All" else state.clips.singleOrNull()?.info?.audio?.getOrNull(i)?.language?.let { "${i + 1} ($it)" } ?: "${i + 1}"
        }) { v -> state.update { it.copy(audioTrack = v) } }
        Toggle("Same loudness for every video", "Sets each one to ${s.targetLufs} LUFS.", s.normalizeLoudness) { v -> state.update { it.copy(normalizeLoudness = v) } }
        if (s.normalizeLoudness) Choices(null, listOf(-14, -16, -23), s.targetLufs, { mapOf(-14 to "Loud -14", -16 to "Normal -16", -23 to "TV -23")[it] ?: "$it" }) { v -> state.update { it.copy(targetLufs = v) } }
        Toggle("Even out volume", "Quiet parts get louder and loud parts softer.", s.evenOutVolume) { v -> state.update { it.copy(evenOutVolume = v) } }
    }
}

@Composable
private fun ChangesFold(state: AppState) {
    val s = state.settings
    val summary = listOfNotNull(
        "${trimSpeed(s.playbackSpeed)}×".takeIf { s.playbackSpeed != 1.0 }, "turned ${s.rotation}°".takeIf { s.rotation != 0 },
        "split".takeIf { s.splitSeconds > 0 }, "ends cut".takeIf { s.cutStart > 0 || s.cutEnd > 0 },
    ).joinToString().ifEmpty { "Speed, rotate, split, cut the ends" }
    Fold("Changes for all videos", summary, Icons.Rounded.Tune) {
        Choices("Playback speed", listOf(0.25, 0.5, 1.0, 1.25, 1.5, 2.0, 4.0), s.playbackSpeed, { "${trimSpeed(it)}×" }) { v -> state.update { it.copy(playbackSpeed = v) } }
        Choices("Rotate", listOf(0, 90, 180, 270), s.rotation, { "$it°" }) { v -> state.update { it.copy(rotation = v) } }
        Text("Cut the ends", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
        Hint("Handy for intros. A video with its own trim ignores this.", Modifier.padding(bottom = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NumberBox("From start", trimNumber(s.cutStart), "s", Modifier.weight(1f), true) { v -> state.update { it.copy(cutStart = v) } }
            NumberBox("From end", trimNumber(s.cutEnd), "s", Modifier.weight(1f), true) { v -> state.update { it.copy(cutEnd = v) } }
        }
        Choices("Split into parts", (listOf(0, 30, 60, 90, 300) + s.splitSeconds).distinct(), s.splitSeconds, { if (it == 0) "Off" else clock(it.toDouble()) },
            if (s.mode == SizeMode.TARGET_SIZE) "The size limit applies to each part." else null) { v -> state.update { it.copy(splitSeconds = v) } }
        NumberBox("Custom part length", if (s.splitSeconds == 0) "" else "${s.splitSeconds}", "s", Modifier.fillMaxWidth()) { v -> state.update { it.copy(splitSeconds = v.toInt()) } }
    }
}

private fun trimSpeed(v: Double) = Planner.num(v)

@Composable
private fun FileFold(state: AppState) {
    val s = state.settings
    Fold("File", "${s.container.label}, saved to ${state.platform.outputPlace(Kind.VIDEO)}", Icons.Rounded.Description) {
        Choices("Format", Container.entries.filter { s.autoCodec || s.codec in it.codecs }, s.container, { it.label }, if (s.container == Container.WEBM) "WebM uses Opus sound." else null) { v -> state.update { it.copy(container = v) } }
        var suffix by remember { mutableStateOf(s.suffix) }
        OutlinedTextField(suffix, { v -> suffix = v.filter { it !in "/\\:*?\"<>|%" }.take(30); state.update { it.copy(suffix = suffix) } }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
            label = { Text("Added to the name") }, supportingText = { Text("holiday$suffix.${s.container.extension}") }, singleLine = true, shape = MaterialTheme.shapes.medium)
        Toggle("Keep all details", "Date, place, camera and everything else the original holds. Off removes them.", s.keepMetadata) { v -> state.update { it.copy(keepMetadata = v) } }
        Toggle("Keep subtitles", null, s.keepSubtitles) { v -> state.update { it.copy(keepSubtitles = v) } }
        Toggle("Start playing before it has downloaded", "Best for sharing on the web.", s.webOptimized, enabled = s.container.isMov) { v -> state.update { it.copy(webOptimized = v) } }
    }
}
