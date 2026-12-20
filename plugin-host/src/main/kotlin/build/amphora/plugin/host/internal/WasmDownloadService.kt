package build.amphora.plugin.host.internal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Controls the foreground download service lifecycle while Wasm plugin installs are active. */
internal interface WasmDownloadServiceController {
    fun update(activeCount: Int, title: String?, bytesDone: Long, bytesTotal: Long)

    object NoOp : WasmDownloadServiceController {
        override fun update(activeCount: Int, title: String?, bytesDone: Long, bytesTotal: Long) = Unit
    }
}

/**
 * Thread-safe Android controller starting/updating [WasmDownloadService] whenever at least one
 * Wasm plugin install is actively transferring, and stopping it cleanly once the queue drains.
 *
 * Prevents Android 15/16 background network restrictions from severing active download sockets
 * when the user switches apps or turns off the screen, while strictly upholding Android's
 * `startForegroundService -> startForeground` contract even on rapid fail/cancel transitions.
 */
internal class AndroidWasmDownloadServiceController(private val app: Context) : WasmDownloadServiceController {
    private var startRequested = false
    private var lastNotifyMs = 0L

    @Synchronized
    override fun update(activeCount: Int, title: String?, bytesDone: Long, bytesTotal: Long) {
        val inForeground = WasmDownloadService.serviceInForeground.get()
        if (activeCount <= 0) {
            if (!startRequested && !inForeground) return
            startRequested = false
            if (inForeground) {
                runCatching { app.stopService(Intent(app, WasmDownloadService::class.java)) }
                    .onFailure { Log.w(TAG, "could not stop WasmDownloadService", it) }
            } else {
                // A startForegroundService() was queued but onStartCommand() has not run yet:
                // enqueue an explicit stop intent so onStartCommand satisfies startForeground()
                // before stopping, avoiding ForegroundServiceDidNotStartInTimeException.
                val stopIntent =
                    Intent(app, WasmDownloadService::class.java).apply {
                        putExtra(WasmDownloadService.EXTRA_ACTIVE_COUNT, 0)
                    }
                runCatching { app.startService(stopIntent) }
                    .onFailure { Log.w(TAG, "could not enqueue stop for pending WasmDownloadService", it) }
            }
            return
        }

        val now = System.currentTimeMillis()
        if (inForeground) {
            if (now - lastNotifyMs < NOTIFY_MIN_INTERVAL_MS) return
            lastNotifyMs = now
            // Update the active foreground notification directly via NotificationManager so
            // background progress ticks never trigger BackgroundServiceStartNotAllowedException.
            runCatching {
                WasmDownloadService.updateLiveNotification(app, activeCount, title, bytesDone, bytesTotal)
            }.onFailure { err ->
                Log.w(TAG, "foreground notification update skipped: ${err.message}")
            }
            return
        }

        if (startRequested) {
            // Startup intent already dispatched; wait until onStartCommand transitions to foreground.
            return
        }
        val intent =
            Intent(app, WasmDownloadService::class.java).apply {
                putExtra(WasmDownloadService.EXTRA_ACTIVE_COUNT, activeCount)
                putExtra(WasmDownloadService.EXTRA_TITLE, title.orEmpty())
                putExtra(WasmDownloadService.EXTRA_BYTES_DONE, bytesDone)
                putExtra(WasmDownloadService.EXTRA_BYTES_TOTAL, bytesTotal)
            }
        runCatching {
            app.startForegroundService(intent)
            startRequested = true
            lastNotifyMs = now
        }.onFailure { err ->
            startRequested = false
            Log.w(TAG, "foreground download service start skipped: ${err.message}")
        }
    }

    private companion object {
        const val NOTIFY_MIN_INTERVAL_MS = 500L
    }
}

/**
 * Minimal silent `dataSync` foreground service keeping Wasm plugin downloads alive across
 * screen-off and backgrounding on Android 10–16.
 */
internal class WasmDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 0) ?: 0
        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Downloading game"
        val bytesDone = intent?.getLongExtra(EXTRA_BYTES_DONE, 0L)?.coerceAtLeast(0L) ?: 0L
        val bytesTotal = intent?.getLongExtra(EXTRA_BYTES_TOTAL, 0L)?.coerceAtLeast(0L) ?: 0L
        ensureChannel(this)
        val notification = buildNotification(this, activeCount.coerceAtLeast(1), title, bytesDone, bytesTotal)
        val startedFg =
            runCatching {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                true
            }.onFailure { err ->
                Log.w(TAG, "startForeground failed: ${err.message}")
            }.getOrDefault(false)
        if (!startedFg || activeCount <= 0) {
            serviceInForeground.set(false)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        serviceInForeground.set(true)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "WasmDownloadService hit Android dataSync timeout; stopping foreground service")
        serviceInForeground.set(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onDestroy() {
        serviceInForeground.set(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACTIVE_COUNT = "active_count"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BYTES_DONE = "bytes_done"
        const val EXTRA_BYTES_TOTAL = "bytes_total"

        internal val serviceInForeground = AtomicBoolean(false)

        private const val CHANNEL_ID = "amphora_plugin_downloads"
        private const val NOTIFICATION_ID = 41_701

        fun updateLiveNotification(
            context: Context,
            activeCount: Int,
            title: String?,
            bytesDone: Long,
            bytesTotal: Long,
        ) {
            if (!serviceInForeground.get()) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(context)
            val safeTitle = title?.takeIf { it.isNotBlank() } ?: "Downloading game"
            nm.notify(NOTIFICATION_ID, buildNotification(context, activeCount, safeTitle, bytesDone, bytesTotal))
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    "Game Downloads",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
            nm.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            activeCount: Int,
            title: String,
            bytesDone: Long,
            bytesTotal: Long,
        ): Notification {
            val contentTitle =
                if (activeCount > 1) {
                    "$title (+${activeCount - 1})"
                } else {
                    title
                }
            val contentText =
                if (bytesTotal > 0L) {
                    val pct = ((bytesDone.coerceAtMost(bytesTotal) * 100L) / bytesTotal).toInt()
                    "$pct% · ${formatBytes(bytesDone)} / ${formatBytes(bytesTotal)}"
                } else if (bytesDone > 0L) {
                    formatBytes(bytesDone)
                } else {
                    "Preparing download…"
                }
            val builder =
                Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(contentTitle)
                    .setContentText(contentText)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
            if (bytesTotal > 0L) {
                val progress = ((bytesDone.coerceAtMost(bytesTotal) * 1000L) / bytesTotal).toInt()
                builder.setProgress(1000, progress, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }

        private fun formatBytes(bytes: Long): String {
            val mib = bytes / (1024.0 * 1024.0)
            return if (mib >= 1024.0) {
                String.format(Locale.US, "%.2f GiB", mib / 1024.0)
            } else {
                String.format(Locale.US, "%.1f MiB", mib)
            }
        }
    }
}
