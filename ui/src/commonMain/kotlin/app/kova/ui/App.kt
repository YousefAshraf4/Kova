package app.kova.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun App(state: AppState) = KovaTheme(state.saved.theme) {
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(state.toast) { state.toast?.let { state.toast = null; snack.showSnackbar(it) } }
    BackHandler(state.screens.size > 1) { state.back() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)), contentAlignment = Alignment.TopCenter) {
            // Phones fill the width. Tablets and desktop get a readable column.
            AnimatedContent(state.screens.size to state.screen, Modifier.widthIn(max = 680.dp).fillMaxSize(), contentKey = { it.second }, transitionSpec = {
                // Deeper screens come from the right, and leaving one brings the last back from the left.
                val deeper = targetState.first >= initialState.first
                (fadeIn(tween(180)) + slideInHorizontally(tween(240)) { if (deeper) it / 12 else -it / 12 }).togetherWith(fadeOut(tween(100)))
            }) { (_, s) ->
                // A screen on its way out may have lost its video already. Only the current one may go back.
                @Composable fun Gone() = LaunchedEffect(Unit) { if (state.screen == s) state.back() }
                when (s) {
                    Screen.Home -> HomeScreen(state)
                    Screen.Setup -> SetupScreen(state)
                    is Screen.EditClip -> key(s.id) { state.clip(s.id)?.let { EditScreen(state, it) } ?: Gone() }
                    is Screen.Compare -> key(s.id) { state.clip(s.id)?.let { CompareScreen(state, it) } ?: Gone() }
                    is Screen.CompareJob -> key(s) { state.jobs.firstOrNull { it.id == s.id && it.result != null && !it.resultDeleted }?.let { CompareScreen(state, it) } ?: Gone() }
                    Screen.Options -> OptionsScreen(state)
                    Screen.Queue -> QueueScreen(state)
                    Screen.Preferences -> PreferencesScreen(state)
                }
            }
            if (state.asking != null) AlertDialog({ state.answerAccess(false) }, title = { Text("Keep the place and the name?") },
                text = { Text("Android hides where a photo or video was taken, and its real name, unless you choose \"Allow all\" next. Kova still opens only what you pick, and it has no internet access.") },
                confirmButton = { TextButton({ state.answerAccess(true) }) { Text("Continue") } }, dismissButton = { TextButton({ state.answerAccess(false) }) { Text("Not now") } })
            SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(bottom = 76.dp))
        }
    }
}
