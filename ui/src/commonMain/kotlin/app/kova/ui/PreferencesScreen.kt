package app.kova.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

const val APP_VERSION = "0.9.1"

@Composable
fun PreferencesScreen(state: AppState) = Framework(top = { TopBar("Settings", state::back) }) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 6.dp).padding(16.dp, 0.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel { Choices("Theme", Theme.entries, state.saved.theme, { it.label }, onPick = state::setTheme) }
        Panel {
            Text("Compression settings", style = MaterialTheme.typography.titleMedium)
            Hint("Your last choices are remembered. Save them to a file to use them on another device.", Modifier.padding(top = 4.dp, bottom = 12.dp))
            ButtonRow(Action("Export", run = state::exportSettings), Action("Import", run = state::importSettings))
            QuietRow(Modifier.padding(top = 4.dp)) { Quiet("Reset to defaults", onClick = state::resetSettings) }
        }
        var access by remember { mutableStateOf(state.platform.access) }
        if (access != Access.FULL) Panel {
            Text("Place and real name", style = MaterialTheme.typography.titleMedium)
            Hint("Android hides where a photo or video was taken, and its real name, unless you allow access to all photos and videos.", Modifier.padding(top = 4.dp, bottom = 12.dp))
            SideButton("Allow access", Modifier.fillMaxWidth()) { state.platform.askAccess { access = state.platform.access } }
        }
        var restricted by remember { mutableStateOf(state.platform.restricted) }
        if (restricted) Panel {
            Text("Work with the screen off", style = MaterialTheme.typography.titleMedium)
            Hint("Kova already goes on when you lock the screen. Some phones stop it anyway to save battery. This asks yours not to.", Modifier.padding(top = 4.dp, bottom = 12.dp))
            SideButton("Don't let Android stop it", Modifier.fillMaxWidth()) { state.platform.askUnrestricted { restricted = state.platform.restricted } }
        }
        Panel {
            val chips = state.platform.compressor.hardware.encoders.keys
            Text("This device", style = MaterialTheme.typography.titleMedium)
            Hint(if (chips.isEmpty()) "No video chip found, so everything is done in software." else "Video chip can write ${chips.joinToString { it.label }}.", Modifier.padding(top = 4.dp))
            if (state.lastLog.isNotEmpty()) QuietRow(Modifier.padding(top = 4.dp)) { Quiet("Save details of the last failure") { state.platform.exportText("kova-log.txt", state.lastLog) } }
        }
        Panel {
            Text("Kova $APP_VERSION", style = MaterialTheme.typography.titleMedium)
            Hint("No ads, no account, no tracking. The app has no internet access, so your photos and videos can't leave this device.", Modifier.padding(top = 4.dp, bottom = 8.dp))
            Hint("Includes FFmpeg, x264 and x265 (GPL), SVT-AV1, libvpx, dav1d, Opus, zimg and VMAF. Photos are judged with SSIMULACRA 2 by Cloudinary. Lettering: Archivo (Open Font License).")
        }
    }
}
