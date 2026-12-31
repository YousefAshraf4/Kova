package app.kova.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.Font
import kova.ui.generated.resources.*

/**
 * Black, white and one yellow. Yellow means "the smaller file" and "go", nothing else.
 * [whole] is the original in the size bar, [signal] is what remains of it.
 */
class Tones(val signal: Color, val onSignal: Color, val whole: Color, val track: Color, val faint: Color, val sheet: Color)

val Yellow = Color(0xFFFFD11A)
val Ink = Color(0xFF141414)

private val lightTones = Tones(signal = Yellow, onSignal = Ink, whole = Ink, track = Color(0xFFE6E6E6), faint = Color(0xFF757575), sheet = Color(0xFFF4F4F4))
private val darkTones = Tones(signal = Yellow, onSignal = Ink, whole = Color(0xFF5A5A5A), track = Color(0xFF343434), faint = Color(0xFF949494), sheet = Color(0xFF1F1F1F))

val LocalTones = staticCompositionLocalOf { lightTones }

private val light = lightColorScheme(
    primary = Ink, onPrimary = Color.White, primaryContainer = Yellow, onPrimaryContainer = Ink,
    secondary = Color(0xFF555555), onSecondary = Color.White, secondaryContainer = Color(0xFFE6E6E6), onSecondaryContainer = Ink,
    background = Color.White, onBackground = Ink, surface = Color.White, onSurface = Ink,
    surfaceVariant = Color(0xFFE6E6E6), onSurfaceVariant = Color(0xFF555555),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFE6E6E6),
    outline = Color(0xFF757575), outlineVariant = Color(0xFFD4D4D4), error = Color(0xFFBA1A1A),
)

private val dark = darkColorScheme(
    primary = Color(0xFFF5F5F5), onPrimary = Ink, primaryContainer = Yellow, onPrimaryContainer = Ink,
    secondary = Color(0xFFB8B8B8), onSecondary = Ink, secondaryContainer = Color(0xFF343434), onSecondaryContainer = Color(0xFFF5F5F5),
    background = Color(0xFF111111), onBackground = Color(0xFFF5F5F5), surface = Color(0xFF111111), onSurface = Color(0xFFF5F5F5),
    surfaceVariant = Color(0xFF343434), onSurfaceVariant = Color(0xFFB8B8B8),
    surfaceContainerLowest = Color(0xFF0B0B0B), surfaceContainerLow = Color(0xFF1F1F1F), surfaceContainer = Color(0xFF252525),
    surfaceContainerHigh = Color(0xFF252525), surfaceContainerHighest = Color(0xFF343434),
    outline = Color(0xFF949494), outlineVariant = Color(0xFF3D3D3D), error = Color(0xFFFFB4AB),
)

@Composable
fun isDark(theme: Theme) = when (theme) { Theme.SYSTEM -> isSystemInDarkTheme(); Theme.LIGHT -> false; Theme.DARK -> true }

@Composable
fun KovaTheme(theme: Theme, content: @Composable () -> Unit) {
    val isDark = isDark(theme)
    val tones = if (isDark) darkTones else lightTones
    val face = FontFamily(Font(Res.font.archivo_medium, FontWeight.Medium), Font(Res.font.archivo_bold, FontWeight.Bold), Font(Res.font.archivo_extrabold, FontWeight.ExtraBold))
    val base = Typography()
    // Same-width digits, so sizes and percentages don't jitter while they change.
    fun TextStyle.set(weight: FontWeight, spacing: Double = 0.0) = copy(fontFamily = face, fontWeight = weight, letterSpacing = spacing.sp, fontFeatureSettings = "tnum",
        // This typeface sits high on its line. This puts it in the middle, also inside buttons.
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
    val medium = FontWeight.Medium; val bold = FontWeight.Bold; val heavy = FontWeight.ExtraBold
    MaterialTheme(
        colorScheme = if (isDark) dark else light,
        shapes = Shapes(small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp), extraLarge = RoundedCornerShape(20.dp)),
        typography = Typography(
            displayLarge = base.displayLarge.set(heavy, -2.0), displayMedium = base.displayMedium.set(heavy, -1.6).copy(fontSize = 52.sp, lineHeight = 54.sp),
            displaySmall = base.displaySmall.set(heavy, -1.2).copy(fontSize = 42.sp, lineHeight = 44.sp),
            headlineSmall = base.headlineSmall.set(heavy, -0.5), titleLarge = base.titleLarge.set(heavy, -0.3),
            titleMedium = base.titleMedium.set(bold), titleSmall = base.titleSmall.set(bold),
            bodyLarge = base.bodyLarge.set(medium), bodyMedium = base.bodyMedium.set(medium), bodySmall = base.bodySmall.set(medium).copy(fontSize = 13.sp, lineHeight = 18.sp),
            labelLarge = base.labelLarge.set(bold), labelMedium = base.labelMedium.set(bold), labelSmall = base.labelSmall.set(bold),
        ),
    ) { CompositionLocalProvider(LocalTones provides tones, content = content) }
}
