package app.kova.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke

/** A flat, opaque area. */
@Composable
fun Modifier.sheet(shape: Shape, fill: Color = LocalTones.current.sheet): Modifier = clip(shape).background(fill)

/** Gives way a little under the finger. */
@Composable
fun Modifier.yields(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.98f else 1f)
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** A screen with a fixed bar above and below. Content never passes behind them. */
@Composable
fun Framework(top: @Composable () -> Unit, bottom: @Composable () -> Unit = {}, content: @Composable () -> Unit) = Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical))) {
    top()
    Box(Modifier.weight(1f).fillMaxWidth()) { content() }
    bottom()
}

/** The mark: a K made of a player's bar and an arrow pressing against it. Without a [tile] only the letter is drawn. */
@Composable
fun Mark(modifier: Modifier, tile: Boolean = true) = Canvas(modifier) {
    // The letter alone fills the box. On its tile it keeps the icon's margins.
    val span = if (tile) 72f else 42f
    val k = size.minDimension / span
    val from = 54 - span / 2
    fun x(v: Float) = (v - from) * k
    if (tile) drawRoundRect(Yellow, cornerRadius = CornerRadius(16.5f * k))
    val round = Stroke(3 * k, join = StrokeJoin.Round)
    val bar = Path().apply { moveTo(x(35f), x(35.5f)); lineTo(x(42.5f), x(35.5f)); lineTo(x(42.5f), x(72.5f)); lineTo(x(35f), x(72.5f)); close() }
    val arrow = Path().apply { moveTo(x(49.5f), x(54f)); lineTo(x(73.5f), x(35.5f)); lineTo(x(73.5f), x(46f)); lineTo(x(63f), x(54f)); lineTo(x(73.5f), x(62f)); lineTo(x(73.5f), x(72.5f)); close() }
    for (p in listOf(bar, arrow)) { drawPath(p, Ink); drawPath(p, Ink, style = round) }
}
