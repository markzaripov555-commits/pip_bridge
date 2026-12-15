package app.pipbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Служба переднего плана: держит процесс живым, чтобы Android не усыплял связь с брелком.
 * Сама логика Bluetooth лежит в PipBridge.
 */
class PipService : Service() {
    companion object {
        private const val CHANNEL = "pip_bridge"
        private const val NOTIF_ID = 7

        fun start(ctx: Context): Boolean = try {
            ctx.startForegroundService(Intent(ctx, PipService::class.java))
            true
        } catch (e: Exception) {
            PipBridge.log("служба не запустилась: $e")
            false
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, PipService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PipBridge.onState = { refresh() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var foreground = true
        try {
            val n = build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIF_ID, n)
        } catch (e: Exception) {
            // Система не разрешила службу переднего плана. Остаться запущенной без неё нельзя: через несколько секунд
            // Android завершил бы приложение с ошибкой. Мост при этом работает, пока жив процесс.
            PipBridge.log("startForeground: $e")
            foreground = false
        }
        PipBridge.start(applicationContext)
        if (!foreground) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        PipBridge.onState = null
        super.onDestroy()
    }

    private fun refresh() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build())
        } catch (e: Exception) {
            // уведомления запрещены: служба всё равно работает
        }
    }

    private fun build(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Связь с Pip", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = when {
            PipBridge.ready -> "Pip на связи"
            PipBridge.linked() -> "Pip подключается…"
            else -> "Жду Pip"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Pip Bridge")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
