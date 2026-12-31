package app.kova

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.kova.ui.Player
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** The system's own player on a TextureView, which can be clipped, turned and zoomed like any other view. */
class AndroidPlayer(private val context: Context, private val address: String) : Player {
    private val player = MediaPlayer()
    private var surface: Surface? = null
    private var started = false
    private var released = false
    private var retried = false
    private var audible = true
    private var arrived: CompletableDeferred<Unit>? = null

    override var seconds by mutableStateOf<Double?>(null)
        private set
    override var failed by mutableStateOf(false)
        private set
    override var showing by mutableStateOf(false)
        private set
    override var ended = false
        private set
    override var onHidden: () -> Unit = {}
    override val position get() = if (seconds == null || released) 0.0 else player.currentPosition / 1000.0

    init {
        player.setOnErrorListener { _, _, _ -> stumble(); true }
        // The picture can fail while the sound carries on.
        player.setOnInfoListener { _, what, _ -> if (what == PICTURE_FAILED) stumble(); false }
        player.setOnPreparedListener { seconds = it.duration.coerceAtLeast(1) / 1000.0 }
        player.setOnSeekCompleteListener { arrived?.complete(Unit) }
        player.setOnCompletionListener { ended = true }
    }

    /** Opening waits for the surface, because some decoders can't be given one later. */
    private fun attach(texture: SurfaceTexture) {
        if (released) return
        surface = Surface(texture)
        try {
            player.setSurface(surface)
            if (!started) { started = true; open() }
        } catch (e: Exception) { failed = true }
    }

    private fun open() {
        player.setDataSource(context, if (address.startsWith("/")) Uri.fromFile(File(address)) else Uri.parse(address))
        player.prepareAsync()
    }

    /** Decoders are shared by every app and can be busy for a moment, so one more try is worth it. */
    private fun stumble() {
        if (released) return
        if (retried) failed = true else {
            retried = true; seconds = null; showing = false
            try { player.reset(); player.setSurface(surface); sound(audible); open() } catch (e: Exception) { failed = true }
        }
        arrived?.complete(Unit)
    }

    private fun safely(action: () -> Unit) {
        if (released || failed || seconds == null) return
        try { action() } catch (e: Exception) { failed = true }
    }

    // Setting a speed also starts playback, so one call does both.
    override fun play(speed: Double) = safely { if (!ended) player.playbackParams = player.playbackParams.setSpeed(speed.toFloat()) }
    override fun pause() = safely { if (player.isPlaying) player.pause() }
    override fun sound(on: Boolean) { audible = on; if (!released) player.setVolume(if (on) 1f else 0f, if (on) 1f else 0f) }

    override suspend fun seek(to: Double) {
        val done = CompletableDeferred<Unit>().also { arrived = it }
        ended = false
        safely { player.seekTo((to * 1000).toLong(), MediaPlayer.SEEK_CLOSEST) }
        // A lost callback must not freeze the screen.
        if (!failed) withTimeoutOrNull(4000) { done.await() }
    }

    override fun release() {
        if (released) return
        released = true
        player.release()
        surface?.release()
    }

    @Composable
    override fun View(modifier: Modifier) = AndroidView({ c ->
        object : TextureView(c) {
            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                if (visibility != View.VISIBLE) onHidden()
            }
        }.apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = attach(t)
                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureUpdated(t: SurfaceTexture) { if (!released) showing = true }
                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                    if (!released) runCatching { player.setSurface(null) }
                    surface?.release(); surface = null
                    return true
                }
            }
        }
    }, modifier)

    private companion object { const val PICTURE_FAILED = 805 }
}
