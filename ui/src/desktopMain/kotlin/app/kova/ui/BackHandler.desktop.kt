package app.kova.ui

import androidx.compose.runtime.Composable

/** Desktop has the arrow in the title bar instead. */
@Composable
actual fun BackHandler(enabled: Boolean, onBack: () -> Unit) = Unit
