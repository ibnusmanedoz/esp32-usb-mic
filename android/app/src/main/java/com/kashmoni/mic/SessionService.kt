package com.kashmoni.mic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * Keeps the phone awake and the app process alive while a host/guest pairing
 * session is active, so playback and the socket keep running when the app is
 * minimised or the screen is off. It owns no audio or socket itself - the
 * Activity does - it only holds a foreground notification, a partial wake lock
 * and a high-performance Wi-Fi lock.
 */
class SessionService : Service() {

    companion object {
        const val EXTRA_TEXT = "text"
        private const val CHANNEL_ID = "pairing"
        private const val NOTIF_ID = 43

        /** True while the service is running (session should survive backgrounding). */
        @Volatile var active = false

        fun start(ctx: Context, text: String) {
            try {
                val i = Intent(ctx, SessionService::class.java).putExtra(EXTRA_TEXT, text)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, SessionService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Pairing session active"
        val n = buildNotification(text)
        var ok = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                ok = true
            } catch (_: Throwable) {
            }
        }
        if (!ok) {
            try {
                startForeground(NOTIF_ID, n)
            } catch (_: Throwable) {
            }
        }
        active = true
        acquireLocks()
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "Pairing (background playback)", NotificationManager.IMPORTANCE_LOW
                )
                ch.description = "Keeps host/guest playback running when the app is in the background"
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        ensureChannel()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("KashMoni Mic — paired playback")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireLocks() {
        try {
            if (wake == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                val w = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kashmoni:pairing")
                w?.setReferenceCounted(false)
                w?.acquire()
                wake = w
            }
        } catch (_: Throwable) {
        }
        try {
            if (wifi == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val l = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "kashmoni:pairing")
                l?.setReferenceCounted(false)
                l?.acquire()
                wifi = l
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try {
            wake?.release()
        } catch (_: Throwable) {
        }
        wake = null
        try {
            wifi?.release()
        } catch (_: Throwable) {
        }
        wifi = null
    }

    override fun onDestroy() {
        active = false
        releaseLocks()
        super.onDestroy()
    }
}
