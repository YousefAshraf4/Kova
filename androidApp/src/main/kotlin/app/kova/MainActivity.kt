package app.kova

import android.Manifest
import android.app.Application
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.IntentCompat
import app.kova.ui.App
import app.kova.ui.AppState
import app.kova.ui.Kind
import app.kova.ui.isDark
import kotlinx.coroutines.CompletableDeferred

class KovaApp : Application() {
    val platform by lazy { AndroidPlatform(this) }
    val state by lazy { AppState(platform) }
}

class MainActivity : ComponentActivity() {
    private val app get() = application as KovaApp
    private var onFiles: (List<Uri>) -> Unit = {}
    private var onText: (String) -> Unit = {}
    private var textToSave = ""
    private var answer: CompletableDeferred<Boolean>? = null
    var visible = false
        private set

    private val picker = registerForActivityResult(PickMultipleVisualMedia(100)) { if (it.isNotEmpty()) onFiles(it) }
    private val browser = registerForActivityResult(OpenMultipleDocuments()) { if (it.isNotEmpty()) onFiles(it) }
    private val saver = registerForActivityResult(CreateDocument("application/json")) { uri -> uri?.let { u -> runCatching { contentResolver.openOutputStream(u)?.use { it.write(textToSave.toByteArray()) } } } }
    private val opener = registerForActivityResult(OpenDocument()) { uri -> uri?.let { u ->
        // Settings files are tiny, so anything large is the wrong file.
        onText(runCatching { contentResolver.openInputStream(u)?.use { String(it.readNBytesCompat(100_000)) } }.getOrNull().orEmpty())
    } }
    private val confirmer = registerForActivityResult(StartIntentSenderForResult()) { answer?.complete(it.resultCode == RESULT_OK) }
    private val notifications = registerForActivityResult(RequestPermission()) {}
    private var onAnswer: () -> Unit = {}
    private val access = registerForActivityResult(RequestMultiplePermissions()) { onAnswer() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app.platform.activity = java.lang.ref.WeakReference(this)
        enableEdgeToEdge()
        setContent {
            val dark = isDark(app.state.saved.theme)
            LaunchedEffect(dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                enableEdgeToEdge(style, style)
            }
            App(app.state)
        }
        if (savedInstanceState == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    override fun onStart() { super.onStart(); visible = true }
    override fun onStop() { super.onStop(); visible = false }

    private fun receive(intent: Intent) {
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }.filter { it.scheme == "content" } // another app must not point us at our own private files
        if (uris.isNotEmpty()) app.state.received(uris.map { it.toString() })
    }

    fun pick(kind: Kind, then: (List<Uri>) -> Unit) { onFiles = then; start { picker.launch(PickVisualMediaRequest(if (kind == Kind.PHOTO) PickVisualMedia.ImageOnly else PickVisualMedia.VideoOnly)) } }
    fun browse(then: (List<Uri>) -> Unit) { onFiles = then; start { browser.launch(arrayOf("video/*", "image/*")) } }
    fun saveText(name: String, text: String) { textToSave = text; start { saver.launch(name) } }
    fun openText(then: (String) -> Unit) { onText = then; start { opener.launch(arrayOf("application/json", "text/*", "application/octet-stream")) } }

    /** A few devices come without a file picker. */
    private fun start(launch: () -> Unit) { try { launch() } catch (e: ActivityNotFoundException) { app.state.toast = "This device has no app for choosing files" } }

    /** Android stops showing the question after two refusals. When asked [again] by the user, the phone's settings open instead. */
    fun ask(permissions: Array<String>, again: Boolean, then: () -> Unit) {
        fun explained() = permissions.any(::shouldShowRequestPermissionRationale)
        val before = explained()
        onAnswer = {
            if (again && !before && !explained() && permissions.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED })
                start { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
            then()
        }
        access.launch(permissions)
    }

    fun askNotifications() { if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }

    private var onUnrestricted: () -> Unit = {}
    private val battery = registerForActivityResult(StartActivityForResult()) { onUnrestricted() }
    @android.annotation.SuppressLint("BatteryLife")
    fun askUnrestricted(then: () -> Unit) {
        onUnrestricted = then
        start { battery.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null))) }
    }

    suspend fun confirm(request: PendingIntent): Boolean {
        val a = CompletableDeferred<Boolean>().also { answer = it }
        confirmer.launch(IntentSenderRequest.Builder(request.intentSender).build())
        return a.await()
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val b = ByteArray(8192)
    while (out.size() < limit) { val n = read(b); if (n < 0) break; out.write(b, 0, n) }
    return out.toByteArray()
}
