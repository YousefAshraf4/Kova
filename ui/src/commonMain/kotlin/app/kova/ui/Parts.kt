package app.kova.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kova.core.*

@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 12.dp)) {
        if (onBack != null) RoundButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", Modifier.align(Alignment.CenterStart), onClick = onBack)
        Text(title, Modifier.align(Alignment.Center).padding(horizontal = 76.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(Modifier.align(Alignment.CenterEnd), content = actions)
    }
}

@Composable
fun RoundButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, fill: Color = LocalTones.current.track, tint: Color = MaterialTheme.colorScheme.onSurface, onClick: () -> Unit) =
    Box(modifier.size(48.dp).clip(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(40.dp).sheet(MaterialTheme.shapes.medium, fill), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(22.dp), tint) }
    }

@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().sheet(MaterialTheme.shapes.large).padding(18.dp), content = content)

/** The app's signature: the full bar is the original, the filled part is what remains. */
@Composable
fun SizeBar(before: Long, after: Long, height: Int = 28) {
    val part by animateFloatAsState(if (before <= 0) 0f else (after.toFloat() / before).coerceIn(0.015f, 1f), tween(350))
    Box(Modifier.fillMaxWidth().height(height.dp).clip(MaterialTheme.shapes.small).background(LocalTones.current.whole)) {
        Box(Modifier.fillMaxWidth(part).fillMaxHeight().background(LocalTones.current.signal))
    }
}

@Composable
fun SavedBadge(before: Long, after: Long) {
    val p = percentSaved(before, after)
    val good = p > 0
    Text(
        if (good) "$p% smaller" else if (p == 0) "Same size" else "${-p}% larger",
        Modifier.clip(MaterialTheme.shapes.small).background(if (good) LocalTones.current.signal else LocalTones.current.track).padding(horizontal = 9.dp, vertical = 5.dp),
        color = if (good) LocalTones.current.onSignal else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, maxLines = 1,
    )
}

@Composable
fun Picture(image: ImageBitmap?, modifier: Modifier, scale: ContentScale = ContentScale.Crop) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = scale)
        else Icon(Icons.Rounded.Movie, null, tint = LocalTones.current.faint)
    }
}

@Composable
fun Pill(label: String, selected: Boolean, modifier: Modifier = Modifier, icon: ImageVector? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.heightIn(min = 44.dp).clip(MaterialTheme.shapes.medium).background(if (selected) colors.primary else LocalTones.current.track)
            .selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        val tint = if (selected) colors.onPrimary else colors.onSurface
        if (icon != null) { Icon(icon, null, Modifier.size(18.dp), tint); Spacer(Modifier.width(6.dp)) }
        Text(label, color = tint, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> Choices(title: String?, options: List<T>, selected: T, label: (T) -> String, hint: String? = null, onPick: (T) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        if (title != null) Text(title, style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { Pill(label(it), it == selected) { onPick(it) } }
        }
        if (hint != null) Hint(hint, Modifier.padding(top = 6.dp))
    }
}

@Composable
fun Hint(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant, centered: Boolean = false) =
    Text(text, if (centered) modifier.fillMaxWidth() else modifier, color = color, textAlign = if (centered) TextAlign.Center else null, style = MaterialTheme.typography.bodySmall)

@Composable
fun Toggle(title: String, hint: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else LocalTones.current.faint)
            if (hint != null) Hint(hint)
        }
        Switch(checked, null, enabled = enabled)
    }
}

@Composable
fun Dial(title: String, value: String, position: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0, onChange: (Float) -> Unit) {
    // Local while dragging, saved on release: saving writes a file.
    var live by remember(position) { mutableStateOf(position) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row { Text(title, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.titleSmall); Text(value, Modifier.alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Slider(live, { live = it; onChange(it) }, valueRange = range, steps = steps)
    }
}

/** Number box that applies as you type and puts the last good value back when you leave it. */
@Composable
fun NumberBox(label: String, value: String, unit: String, modifier: Modifier = Modifier, decimal: Boolean = false, onValue: (Double) -> Unit) {
    var text by remember { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(value, focused) { if (!focused) text = value }
    val bad = focused && (text.toDoubleOrNull() ?: -1.0) < 0
    OutlinedTextField(
        text, { new -> text = new.replace(',', '.').filter { it.isDigit() || decimal && it == '.' }.take(8); text.toDoubleOrNull()?.let(onValue) },
        modifier.onFocusChanged { focused = it.isFocused }, label = { Text(label) }, suffix = { Text(unit) }, singleLine = true, isError = bad,
        keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number, imeAction = ImeAction.Done),
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
fun TimeBox(label: String, seconds: Double, modifier: Modifier = Modifier, onValue: (Double) -> Unit) {
    fun show(v: Double) = clock(kotlin.math.floor(v)) + "." + ((v * 10).toInt() % 10)
    var text by remember { mutableStateOf(show(seconds)) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(seconds, focused) { if (!focused) text = show(seconds) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    OutlinedTextField(
        text, { new -> text = new.take(11); parseClock(new)?.let(onValue) }, modifier.onFocusChanged { focused = it.isFocused },
        label = { Text(label) }, singleLine = true, isError = parseClock(text) == null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { focus.clearFocus() },
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
fun Fold(title: String, summary: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveableFlag()
    Panel {
        Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(role = Role.Button, onClickLabel = if (open) "Close" else "Open") { open = !open }.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (!open) Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
        }
        AnimatedVisibility(open) { Column(Modifier.padding(top = 8.dp), content = content) }
    }
}

@Composable
private fun rememberSaveableFlag() = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

/** The one thing to do on a screen. [inverse] is for standing on yellow. */
@Composable
fun MainButton(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, inverse: Boolean = false, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val tones = LocalTones.current
    Button(onClick, modifier.yields(touch).heightIn(min = 60.dp), enabled = enabled, shape = MaterialTheme.shapes.large, interactionSource = touch,
        colors = ButtonDefaults.buttonColors(containerColor = if (inverse) Ink else tones.signal, contentColor = if (inverse) Color.White else tones.onSignal, disabledContainerColor = tones.track)) { Label(text, icon) }
}

@Composable
fun SideButton(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, small: Boolean = false, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val tones = LocalTones.current
    Button(onClick, modifier.yields(touch).heightIn(min = 54.dp), enabled = enabled, shape = MaterialTheme.shapes.large, interactionSource = touch, contentPadding = PaddingValues(horizontal = SIDE_PADDING),
        colors = ButtonDefaults.buttonColors(containerColor = tones.track, contentColor = MaterialTheme.colorScheme.onSurface, disabledContainerColor = tones.track)) { Label(text, icon, small) }
}

class Action(val text: String, val icon: ImageVector? = null, val enabled: Boolean = true, val run: () -> Unit)

/**
 * Actions of equal rank, equally large. Next to each other while every label fits on one line, with smaller letters if that
 * is what it takes, and below each other when even that is too wide, as with large text.
 */
@Composable
fun ButtonRow(vararg actions: Action) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val measurer = rememberTextMeasurer(); val density = LocalDensity.current
    val room = (maxWidth - 10.dp * (actions.size - 1)) / actions.size - SIDE_PADDING * 2
    @Composable fun fits(style: androidx.compose.ui.text.TextStyle) = actions.all { a ->
        with(density) { measurer.measure(a.text, style, maxLines = 1, softWrap = false).size.width.toDp() } + 1.dp + (if (a.icon != null) 28.dp else 0.dp) <= room
    }
    val large = fits(MaterialTheme.typography.titleMedium)
    if (large || fits(MaterialTheme.typography.labelLarge)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        actions.forEach { SideButton(it.text, Modifier.weight(1f), it.icon, it.enabled, !large, it.run) }
    } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        actions.forEach { SideButton(it.text, Modifier.fillMaxWidth(), it.icon, it.enabled, onClick = it.run) }
    }
}

/** Lesser actions without a frame. Their letters start exactly where the text above them does. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuietRow(modifier: Modifier = Modifier, content: @Composable FlowRowScope.() -> Unit) = FlowRow(modifier.offset(x = (-12).dp), itemVerticalAlignment = Alignment.CenterVertically, content = content)

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(modifier.heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
    Text(text, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
}

private val SIDE_PADDING = 12.dp

@Composable
private fun Label(text: String, icon: ImageVector?, small: Boolean = false) {
    if (icon != null) { Icon(icon, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
    Text(text, style = if (small) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, maxLines = 2)
}
