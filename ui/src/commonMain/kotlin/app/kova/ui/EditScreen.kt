package app.kova.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kova.core.*
import kotlinx.coroutines.delay
import kotlin.math.abs

private data class Ratio(val label: String, val value: Float?)
private val ratios = listOf(Ratio("Free", null), Ratio("1:1", 1f), Ratio("9:16", 9 / 16f), Ratio("4:5", 4 / 5f), Ratio("16:9", 16 / 9f))

@Composable
fun EditScreen(state: AppState, clip: Clip) {
    val info = clip.info ?: return
    val length = info.durationSec
    var start by remember { mutableStateOf(clip.edit.start ?: 0.0) }
    var end by remember { mutableStateOf(clip.edit.end ?: length) }
    var remove by remember { mutableStateOf(clip.edit.removeSelection) }
    var crop by remember { mutableStateOf(clip.edit.crop ?: Crop(0f, 0f, 1f, 1f)) }
    var ratio by remember { mutableStateOf(ratios[0]) }
    var shownAt by remember { mutableStateOf(start) }
    var frame by remember { mutableStateOf(clip.thumb) }

    // Waits for the handle to rest, because each frame costs a decode.
    LaunchedEffect(shownAt) { delay(120); state.frame(clip, shownAt)?.let { frame = it } }

    val trimmed = start > 0.05 || end < length - 0.05
    val kept = if (remove && trimmed) length - (end - start) else end - start
    val valid = kept >= 0.1 && (trimmed || !remove)

    Framework(top = {
        TopBar("Trim and crop", state::back) {
            Quiet("Reset", Modifier.offset(x = 8.dp)) { start = 0.0; end = length; remove = false; crop = Crop(0f, 0f, 1f, 1f); ratio = ratios[0] }
        }
    }, bottom = {
        MainButton("Use these changes", Modifier.fillMaxWidth().padding(16.dp, 12.dp), enabled = valid) {
            clip.edit = Edit(start.takeIf { trimmed }, end.takeIf { trimmed }, remove && trimmed, crop.takeIf { !it.isFull })
            state.back()
        }
    }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 14.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val aspect = info.width.toFloat() / info.height
            Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
                CropFrame(frame, crop, ratio.value?.let { it / aspect }, Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = aspect < 1.1f)) { crop = it }
            }
            Panel {
                Choices("Crop", ratios, ratio, { it.label }) { r -> ratio = r; crop = r.value?.let { centered(it / aspect) } ?: Crop(0f, 0f, 1f, 1f) }
                Hint("Drag a corner to resize, or the middle to move. " +
                    "${((crop.right - crop.left) * info.width).toInt()}×${((crop.bottom - crop.top) * info.height).toInt()}")
            }
            Panel {
                Choices("Trim", listOf(false, true), remove, { if (it) "Remove this part" else "Keep this part" }) { remove = it }
                RangeSlider(start.toFloat()..end.toFloat(), { r ->
                    val a = r.start.toDouble(); val b = r.endInclusive.toDouble()
                    shownAt = if (abs(a - start) > abs(b - end)) a else b
                    start = a; end = b
                }, valueRange = 0f..length.toFloat(), modifier = Modifier.semantics { contentDescription = "Trim range" })
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TimeBox("From", start, Modifier.weight(1f)) { v -> if (v < end) { start = v; shownAt = v } }
                    TimeBox("To", end, Modifier.weight(1f)) { v -> if (v > start) { end = v.coerceAtMost(length); shownAt = end } }
                }
                Hint(if (!valid) (if (remove && !trimmed) "Mark the part to remove first." else "Nothing would be left.") else "The result is ${clock(kept)} of ${clock(length)}.",
                    Modifier.padding(top = 8.dp), if (valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

/** Largest centred area whose width/height, in fractions of the frame, is [ratio]. */
private fun centered(ratio: Float): Crop {
    val w = minOf(1f, ratio); val h = minOf(1f, 1 / ratio)
    return Crop((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
}

private enum class Grip { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, MOVE }

@Composable
private fun CropFrame(image: ImageBitmap?, crop: Crop, ratio: Float?, modifier: Modifier, onCrop: (Crop) -> Unit) {
    val now by rememberUpdatedState(crop)
    val change by rememberUpdatedState(onCrop)
    val accent = MaterialTheme.colorScheme.primary
    Box(modifier) {
        Picture(image, Modifier.fillMaxSize().clip(MaterialTheme.shapes.small), ContentScale.FillBounds)
        Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Crop area" }.pointerInput(ratio) {
            var grip = Grip.MOVE
            detectDragGestures(onDragStart = { p ->
                val c = now
                val corners = mapOf(Grip.TOP_LEFT to Offset(c.left, c.top), Grip.TOP_RIGHT to Offset(c.right, c.top), Grip.BOTTOM_LEFT to Offset(c.left, c.bottom), Grip.BOTTOM_RIGHT to Offset(c.right, c.bottom))
                val near = corners.minBy { (it.value.let { o -> Offset(o.x * size.width, o.y * size.height) } - p).getDistance() }
                val d = (Offset(near.value.x * size.width, near.value.y * size.height) - p).getDistance()
                grip = if (d < 40.dp.toPx()) near.key else Grip.MOVE
            }) { e, d ->
                e.consume()
                change(drag(now, grip, d.x / size.width, d.y / size.height, ratio))
            }
        }) {
            val r = Rect(crop.left * size.width, crop.top * size.height, crop.right * size.width, crop.bottom * size.height)
            val shade = Color.Black.copy(alpha = 0.55f)
            drawRect(shade, Offset.Zero, Size(size.width, r.top))
            drawRect(shade, Offset(0f, r.bottom), Size(size.width, size.height - r.bottom))
            drawRect(shade, Offset(0f, r.top), Size(r.left, r.height))
            drawRect(shade, Offset(r.right, r.top), Size(size.width - r.right, r.height))
            for (i in 1..2) {
                drawLine(Color.White.copy(alpha = .35f), Offset(r.left + r.width * i / 3, r.top), Offset(r.left + r.width * i / 3, r.bottom))
                drawLine(Color.White.copy(alpha = .35f), Offset(r.left, r.top + r.height * i / 3), Offset(r.right, r.top + r.height * i / 3))
            }
            drawRect(Color.White, r.topLeft, r.size, style = Stroke(1.5.dp.toPx()))
            for (o in listOf(r.topLeft, r.topRight, r.bottomLeft, r.bottomRight)) { drawCircle(Color.White, 9.dp.toPx(), o); drawCircle(accent, 6.5.dp.toPx(), o) }
        }
    }
}

private const val SMALLEST = 0.1f

private fun drag(c: Crop, grip: Grip, dx: Float, dy: Float, ratio: Float?): Crop {
    if (grip == Grip.MOVE) {
        val x = dx.coerceIn(-c.left, 1 - c.right); val y = dy.coerceIn(-c.top, 1 - c.bottom)
        return Crop(c.left + x, c.top + y, c.right + x, c.bottom + y)
    }
    val left = grip == Grip.TOP_LEFT || grip == Grip.BOTTOM_LEFT
    val top = grip == Grip.TOP_LEFT || grip == Grip.TOP_RIGHT
    val roomX = if (left) c.right else 1 - c.left
    val roomY = if (top) c.bottom else 1 - c.top
    var w = (c.right - c.left + if (left) -dx else dx).coerceIn(SMALLEST, roomX)
    var h = (c.bottom - c.top + if (top) -dy else dy).coerceIn(SMALLEST, roomY)
    if (ratio != null) {
        // The height follows the width unless it runs out of room.
        w = w.coerceAtMost(roomY * ratio); h = w / ratio
    }
    return Crop(if (left) c.right - w else c.left, if (top) c.bottom - h else c.top, if (left) c.right else c.left + w, if (top) c.bottom else c.top + h)
}
