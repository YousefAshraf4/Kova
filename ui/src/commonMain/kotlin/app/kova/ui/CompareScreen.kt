package app.kova.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import app.kova.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Before compressing: a few seconds from the middle, compressed with the current settings. */
@Composable
fun CompareScreen(state: AppState, clip: Clip) = Compare(state, if (clip.kind == Kind.PHOTO) CLOSER else "A few seconds from the middle of your video.", { onProgress -> state.compare(clip, onProgress) }) {
    MainButton("Compress", Modifier.fillMaxWidth().padding(16.dp, 12.dp), onClick = state::start)
}

/** After compressing: the whole finished file. */
@Composable
fun CompareScreen(state: AppState, job: Job) = Compare(state, if (job.kind == Kind.PHOTO) CLOSER else null, { state.compare(job) }) {}

private const val CLOSER = "Double tap or pinch to look closer."

@Composable
private fun Compare(state: AppState, note: String?, load: suspend ((Double) -> Unit) -> Comparison, bottom: @Composable () -> Unit) = Framework(top = { TopBar("Compare", state::back) }, bottom = bottom) {
    var shown by remember { mutableStateOf<Comparison?>(null) }
    var progress by remember { mutableStateOf(0.0) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try { shown = load { progress = it } } catch (e: CancellationException) { throw e } catch (e: Exception) { error = (e as? CompressionException)?.message ?: "Can't compare these" }
    }
    DisposableEffect(Unit) { onDispose { shown?.let(state::close) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 6.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val c = shown
        if (c != null) {
            SideBySide(state, c)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${bytes(c.bytesBefore)} to ${bytes(c.bytesAfter)}", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                SavedBadge(c.bytesBefore, c.bytesAfter)
            }
            if (note != null) Hint(note)
        } else Panel {
            Text(error ?: "Getting the comparison ready…", style = MaterialTheme.typography.titleMedium, color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            if (error == null) {
                Spacer(Modifier.height(14.dp))
                if (progress > 0) LinearProgressIndicator({ progress.toFloat() }, Modifier.fillMaxWidth(), drawStopIndicator = {}) else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

/** Both videos on one screen, playing in step. Falls back to still pictures when either one can't play. */
@Composable
private fun SideBySide(state: AppState, c: Comparison) {
    val before = remember { c.source?.let(state.platform::player) }
    val after = remember { c.result?.let(state.platform::player) }
    DisposableEffect(Unit) { onDispose { before?.release(); after?.release() } }

    var line by remember { mutableStateOf(0.5f) }
    var playing by remember { mutableStateOf(true) }
    var at by remember { mutableStateOf(0.0) }
    var target by remember { mutableStateOf<Double?>(0.0) }
    val broken = before == null || after == null || before.failed || after.failed
    val length = after?.seconds
    // The stills stay up until both videos have a picture of their own.
    val moving = !broken && before!!.showing && after!!.showing

    if (before != null && after != null && !broken) {
        before.onHidden = { playing = false }; after.onHidden = { playing = false }
        val ready = before.seconds != null && length != null
        LaunchedEffect(line >= 1f) { before.sound(line >= 1f); after.sound(line < 1f) }
        LaunchedEffect(ready, playing, target) {
            if (!ready) { target = target ?: at; return@LaunchedEffect }
            target?.let { to ->
                before.pause(); after.pause()
                coroutineScope { launch { before.seek(c.match.sourceAt(to)) }; launch { after.seek(to) } }
                at = to; target = null
                return@LaunchedEffect // clearing the target starts this again
            }
            if (!playing) { before.pause(); after.pause(); return@LaunchedEffect }
            var pace = 1.0
            before.play(c.match.speed); after.play(1.0)
            while (true) {
                delay(100)
                if (after.ended) { target = 0.0; break }
                at = after.position
                val behind = c.match.sourceAt(at) - before.position
                // Small gaps are closed by playing slightly faster or slower, which can't be seen. A jump would be.
                if (abs(behind) > 0.6 * maxOf(1.0, c.match.speed) && !before.ended) { target = at; break }
                val wanted = if (behind > 0.06) 1.08 else if (behind < -0.06) 0.92 else 1.0
                if (wanted != pace && !before.ended) { pace = wanted; before.play(c.match.speed * pace) }
            }
        }
    }

    Wipe(line, { line = it }, c.after.width.toFloat() / c.after.height, before = { area ->
        if (!broken) Framed(c, area) { before!!.View(it) }
        if (!moving) Image(c.before, "Original", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
    }, after = {
        // Opened one after the other, which is gentler on phones with few decoders.
        if (!broken && (before!!.seconds != null || after!!.seconds != null)) after!!.View(Modifier.fillMaxSize())
        if (!moving) Image(c.after, "Compressed", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
    })
    if (!broken && length != null) Row(verticalAlignment = Alignment.CenterVertically) {
        FilledIconButton({ playing = !playing }) { Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play") }
        Slider((target ?: at).toFloat().coerceIn(0f, length.toFloat()), { target = it.toDouble() }, Modifier.weight(1f).padding(horizontal = 12.dp), valueRange = 0f..length.toFloat())
        Hint(clock(target ?: at))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pill("Original", line >= 1f, Modifier.weight(1f)) { line = 1f }
        Pill("Both", line > 0f && line < 1f, Modifier.weight(1f)) { line = 0.5f }
        Pill("Compressed", line <= 0f, Modifier.weight(1.3f)) { line = 0f }
    }
}

/** Crops and turns the untouched original the way the compressed video was. */
@Composable
private fun Framed(c: Comparison, area: DpSize, video: @Composable (Modifier) -> Unit) {
    val upright = if (c.rotation % 180 == 0) area else DpSize(area.height, area.width)
    val w = upright.width / (c.crop.right - c.crop.left); val h = upright.height / (c.crop.bottom - c.crop.top)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.requiredSize(upright).graphicsLayer { rotationZ = c.rotation.toFloat() }.clipToBounds()) {
            Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).offset(-w * c.crop.left, -h * c.crop.top)) { video(Modifier.requiredSize(w, h)) }
        }
    }
}

/** Original on the left of the line, compressed on the right. */
@Composable
private fun Wipe(line: Float, onLine: (Float) -> Unit, shape: Float, before: @Composable (DpSize) -> Unit, after: @Composable () -> Unit) {
    val now by rememberUpdatedState(line)
    var zoom by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    // Tall videos are narrowed instead of cut, so the controls stay on screen.
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    val width = minOf(maxWidth, 440.dp * shape)
    val area = DpSize(width, width / shape)
    Box(
        Modifier.size(area).clip(MaterialTheme.shapes.large).clipToBounds().background(Color.Black)
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 3f; pan = Offset.Zero }) { onLine((it.x / size.width).coerceIn(0.02f, 0.98f)) } }
            .pointerInput(Unit) {
                detectTransformGestures { _, move, scale, _ ->
                    if (scale == 1f && zoom == 1f) onLine((now + move.x / size.width).coerceIn(0f, 1f))
                    else {
                        zoom = (zoom * scale).coerceIn(1f, 6f)
                        val x = size.width * (zoom - 1) / 2; val y = size.height * (zoom - 1) / 2
                        pan = Offset((pan.x + move.x).coerceIn(-x, x), (pan.y + move.y).coerceIn(-y, y))
                    }
                }
            },
    ) {
        val moved = Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y }
        Box(moved) { after() }
        Box(Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * line) { this@drawWithContent.drawContent() } }) {
            Box(moved) { before(area) }
        }
        if (line > 0f && line < 1f) Canvas(Modifier.fillMaxSize()) { drawLine(Color.White, Offset(size.width * line, 0f), Offset(size.width * line, size.height), 2.dp.toPx()) }
        if (line > 0f) Tag("Original", Modifier.align(Alignment.TopStart))
        if (line < 1f) Tag("Compressed", Modifier.align(Alignment.TopEnd))
        if (line > 0f && line < 1f) BoxWithConstraints(Modifier.fillMaxSize()) {
            // A handle of its own, so the line can still be moved while zoomed in.
            Box(Modifier.offset(x = maxWidth * line - 24.dp, y = maxHeight - 60.dp).size(48.dp).pointerInput(Unit) {
                detectDragGestures { e, d -> e.consume(); onLine((now + d.x / this@BoxWithConstraints.constraints.maxWidth).coerceIn(0.02f, 0.98f)) }
            }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(32.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) { Text("‹ ›", color = Color.Black, style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
    }
}

@Composable
private fun Tag(text: String, modifier: Modifier) = Text(text, modifier.padding(10.dp).clip(MaterialTheme.shapes.small).background(Color.Black.copy(alpha = .6f)).padding(horizontal = 10.dp, vertical = 4.dp), color = Color.White, style = MaterialTheme.typography.labelMedium)
