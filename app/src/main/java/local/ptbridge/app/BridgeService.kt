package local.ptbridge.app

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

/**
 * Foreground service hosting the addon HTTP server so Android doesn't
 * kill it. Holds a partial wake lock and a Wi-Fi lock while running.
 */
class BridgeService : Service() {

    private var server: HttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        ImageProxy.init(cacheDir)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = Prefs(this)
        // Must enter the foreground promptly after startForegroundService().
        startForegroundWithNotification(prefs.port)

        if (intent?.action == ACTION_RESTART && server != null) {
            // Settings import may have changed the port/token. Stop
            // the old listener in this same service instance, then
            // bind again below; stop+start from the activity races
            // with onDestroy and can leave the old port bound.
            server?.stop()
            server = null
            running = false
            runningPort = 0
            LogBuffer.add("Server restarting with imported settings")
        }

        if (server == null) {
            val httpServer = HttpServer(prefs, prefs.port)
            if (httpServer.start()) {
                server = httpServer
                running = true
                runningPort = prefs.port
                prefs.enabled = true
                acquireLocks()
                LogBuffer.add("Server started on port ${prefs.port}")
                // Learn second-source item families in the
                // background so the Bridge manifest is complete
                // before the client next fetches it.
                BridgeLogic.refreshDeclaredAsync(prefs)
                // Same for browse category trees (t=caps, cached
                // 24h), so the search manifest declares each
                // indexer's real categories.
                BridgeLogic.refreshCapsAsync(prefs)
                updateNotification()
            } else {
                running = false
                runningPort = 0
                releaseLocks()
                LogBuffer.add("Server failed to start (is port ${prefs.port} in use?)")
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        running = false
        runningPort = 0
        releaseLocks()
        LogBuffer.add("Server stopped")
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PT Bridge server",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Shown while the addon server is running"
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(port: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val ip = LanIp.find()
        val text = if (ip != null) {
            "Addon at $ip:$port — tap to open"
        } else {
            "Running on port $port — connect to Wi-Fi, tap to open"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PT Bridge running")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundWithNotification(port: Int) {
        val notification = buildNotification(port)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(runningPort))
    }

    private fun acquireLocks() {
        releaseLocks()
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "ptbridge:server"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LogBuffer.add("Wake lock failed: ${e.message}")
        }
        try {
            val wifiManager =
                applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifiManager.createWifiLock(
                WifiManager.WIFI_MODE_FULL, "ptbridge:wifi"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LogBuffer.add("Wi-Fi lock failed: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            // already released
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {
            // already released
        }
        wifiLock = null
    }

    companion object {
        @Volatile
        var running: Boolean = false
            private set

        @Volatile
        var runningPort: Int = 0
            private set

        private const val CHANNEL_ID = "pt_bridge"
        private const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }

        /** Rebind with current settings (used after settings import). */
        fun restart(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
                .setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        private const val ACTION_RESTART =
            "local.ptbridge.app.action.RESTART_SERVER"
    }
}
