package app.kova

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import app.kova.core.bytes
import app.kova.ui.count

/** Holds the app awake while the queue runs. The work itself lives in AppState. */
class QueueService : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val state = (application as KovaApp).state
        when (intent?.action) { STOP -> state.cancelAll(); PAUSE -> state.pause(); RESUME -> state.resume() }
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(PROGRESS_ID, latest ?: progress(this, "", 0, 0, false), type)
        if (!running) { stopSelf(); return START_NOT_STICKY }
        service = this
        awake(!state.paused)
        return START_NOT_STICKY
    }

    /** Nothing happens during a pause, so the phone may sleep. */
    private fun awake(on: Boolean) {
        if (on && lock?.isHeld != true) lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kova:queue").apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
        else if (!on) { lock?.takeIf { it.isHeld }?.release(); lock = null }
    }

    // Android 15 allows six hours a day in the background. Without stopping here it would crash the app.
    // A paused queue is safe until the user comes back, which also starts the six hours anew.
    override fun onTimeout(startId: Int, fgsType: Int) {
        (application as KovaApp).state.pause()
        running = false
        stopSelf()
        channel(this, "done", "Finished files", NotificationManager.IMPORTANCE_DEFAULT)
        manager(this).notify(DONE_ID, NotificationCompat.Builder(this, "done").setSmallIcon(R.drawable.ic_mono)
            .setContentTitle("Paused after six hours").setContentText("That is Android's limit. Open Kova and tap Resume to go on.")
            .setContentIntent(open(this)).setAutoCancel(true).build())
    }

    override fun onDestroy() { awake(false); if (service === this) service = null }

    companion object {
        private const val PROGRESS_ID = 1
        private const val DONE_ID = 2
        private const val STOP = "app.kova.STOP"
        private const val PAUSE = "app.kova.PAUSE"
        private const val RESUME = "app.kova.RESUME"
        private var service: QueueService? = null
        private var latest: Notification? = null
        private var running = false

        fun show(context: Context, title: String, percent: Int, waiting: Int, paused: Boolean) {
            val n = progress(context, title, percent, waiting, paused)
            latest = n
            if (!running) {
                running = true
                // Refused when the app is in the background, for example on a retry. The queue still runs.
                runCatching { context.startForegroundService(Intent(context, QueueService::class.java)) }
            } else { manager(context).notify(PROGRESS_ID, n); service?.awake(!paused) }
        }

        fun hide(context: Context) {
            running = false
            latest = null
            context.stopService(Intent(context, QueueService::class.java))
        }

        fun announce(context: Context, done: Int, word: String, saved: Long) {
            channel(context, "done", "Finished files", NotificationManager.IMPORTANCE_DEFAULT)
            manager(context).notify(DONE_ID, NotificationCompat.Builder(context, "done").setSmallIcon(R.drawable.ic_mono)
                .setContentTitle("${count(done, word)} ready").setContentText("Saved ${bytes(saved.coerceAtLeast(0))}")
                .setContentIntent(open(context)).setAutoCancel(true).build())
        }

        private fun progress(context: Context, title: String, percent: Int, waiting: Int, paused: Boolean): Notification {
            channel(context, "progress", "Compression progress", NotificationManager.IMPORTANCE_LOW)
            fun tap(id: Int, action: String) = PendingIntent.getService(context, id, Intent(context, QueueService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(context, "progress").setSmallIcon(R.drawable.ic_mono)
                .setContentTitle((if (paused) "Paused: " else "Compressing ") + title).setContentText("$percent%" + if (waiting > 0) ", $waiting waiting" else "")
                .setProgress(100, percent, percent == 0 && !paused).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(context))
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(0, if (paused) "Resume" else "Pause", if (paused) tap(3, RESUME) else tap(2, PAUSE)).addAction(0, "Stop", tap(1, STOP)).build()
        }

        private fun open(context: Context) = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)
        private fun channel(context: Context, id: String, name: String, importance: Int) = manager(context).createNotificationChannel(NotificationChannel(id, name, importance))
    }
}
