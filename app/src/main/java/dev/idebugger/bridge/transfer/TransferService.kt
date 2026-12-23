package dev.idebugger.bridge.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.idebugger.bridge.model.formatSize

/**
 * 1.0.22: a foreground service for transfers. Android kills a
 * backgrounded app's process, which would drop a transfer the
 * moment the user switches apps or the screen locks. A foreground
 * service with a progress notification keeps the process alive
 * and shows the transfer: overall progress on the bar, and the
 * current file's short name as the text. Started when a transfer
 * starts, stopped when it ends or is cancelled.
 */
class TransferService : Service() {

    companion object {
        private const val CHANNEL_ID = "bridge_transfer"
        private const val NOTIF_ID = 1001
        private const val ACTION_START = "dev.idebugger.bridge.transfer.START"
        private const val ACTION_UPDATE = "dev.idebugger.bridge.transfer.UPDATE"
        private const val EXTRA_SENDING = "sending"
        private const val EXTRA_SENT = "sent"
        private const val EXTRA_TOTAL = "total"
        private const val EXTRA_NAME = "name"

        /** Start the service and show the notification at 0%. */
        fun start(context: Context, sending: Boolean) {
            val intent = Intent(context, TransferService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SENDING, sending)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** Push progress. Throttled inside the service to at most
         * once a second, so the notification manager is not spammed
         * by per-chunk updates on a large file. A no-op when the
         * service is not running: an update must never start it,
         * because startForegroundService without a startForeground
         * call crashes the app, and an update on its own never calls
         * startForeground. */
        fun update(context: Context, sentBytes: Long, totalBytes: Long, currentName: String) {
            if (!isRunning) return
            val intent = Intent(context, TransferService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_SENT, sentBytes)
                putExtra(EXTRA_TOTAL, totalBytes)
                putExtra(EXTRA_NAME, currentName)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** True while the service is up. Set in onStartCommand and
         * cleared in onDestroy, so update() can tell whether there
         * is a service to update. */
        @Volatile
        private var isRunning = false

        /** Stop the service and remove the notification. No-op when
         * it is not running. */
        fun stop(context: Context) {
            context.stopService(Intent(context, TransferService::class.java))
        }
    }

    private var sending = true
    private var sentBytes = 0L
    private var totalBytes = 0L
    private var currentName = ""
    private var lastUpdateMs = 0L
    private var running = false

    // 2.3.28: a low-latency Wi-Fi lock, held for the whole
    // transfer. It keeps the radio awake and Wi-Fi power save
    // off while files move — the closest an app can get to
    // disabling Wi-Fi Direct's group-owner power save, for
    // which there is no public API. Released in onDestroy.
    private var wifiLock: WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            // 2.3.32: WIFI_MODE_FULL_LOW_LATENCY was added in API 29,
            // so below that it does not exist. Fall back to
            // WIFI_MODE_FULL_HIGH_PERF, the pre-29 high-performance
            // mode. (On API 34+ high-perf is auto-replaced by
            // low-latency, so this branch only ever runs on 26-28.)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifi.createWifiLock(mode, "Bridge:transfer").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            // Some devices do not support the requested mode; the
            // transfer works without the lock, just possibly slower.
            wifiLock = null
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        } finally {
            wifiLock = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWifiLock()
        running = false
        isRunning = false
        super.onDestroy()
    }

    private val watchdog = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                sending = intent.getBooleanExtra(EXTRA_SENDING, true)
                if (!running) {
                    running = true
                    isRunning = true
                    sentBytes = 0L
                    totalBytes = 0L
                    currentName = ""
                    lastUpdateMs = System.currentTimeMillis()
                    acquireWifiLock()
                    startForeground(NOTIF_ID, buildNotification())
                } else {
                    // Already foreground (a resume): just refresh the
                    // title and direction, keep the progress.
                    val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(NOTIF_ID, buildNotification())
                }
            }
            ACTION_UPDATE -> {
                // 2.3.43: update() raced a destroy and landed on
                // a fresh instance that never called
                // startForeground: the system kills the app for
                // that. Go foreground first, then update.
                if (!running) {
                    running = true
                    isRunning = true
                    acquireWifiLock()
                    startForeground(NOTIF_ID, buildNotification())
                }
                val now = System.currentTimeMillis()
                val newName = intent.getStringExtra(EXTRA_NAME) ?: currentName
                sentBytes = intent.getLongExtra(EXTRA_SENT, sentBytes)
                totalBytes = intent.getLongExtra(EXTRA_TOTAL, totalBytes)
                // At most once a second, except the final 100% and
                // except a new file or status line, which shows at once.
                if (now - lastUpdateMs < 1000 && sentBytes < totalBytes && newName == currentName) {
                    return START_NOT_STICKY
                }
                currentName = newName
                lastUpdateMs = now
                val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(NOTIF_ID, buildNotification())
            }
        }
        // 2.4.0: zombie guard. No start/update for 30 minutes
        // means the transfer died without stopping the service.
        watchdog.removeCallbacksAndMessages(null)
        watchdog.postDelayed({
            if (System.currentTimeMillis() - lastUpdateMs > 30 * 60_000) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, 31 * 60_000)
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Transfers", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "File transfer progress" }
            manager.createNotificationChannel(channel)
        }
        val pct = if (totalBytes > 0) (sentBytes * 100 / totalBytes).coerceIn(0, 100).toInt() else 0
        // Short name only: "Movies/test.mp4" shows as "test.mp4".
        val shortName = currentName.substringAfterLast("/").ifEmpty {
            if (sending) "Waiting for the receiver…" else "Connecting to sender…"
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (sending) android.R.drawable.stat_sys_upload
                else android.R.drawable.stat_sys_download
            )
            .setContentTitle(if (currentName.contains("Paused")) "Transfer paused" else if (sending) "Sending files" else "Receiving files")
            .setContentText(shortName)
            .setContentInfo("$pct%")
            .setSubText(
                if (totalBytes > 0) "${formatSize(sentBytes)} of ${formatSize(totalBytes)}"
                else null
            )
            .setProgress(100, pct, totalBytes <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .build()
    }
}
