package org.localsend.localsend_app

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
import android.util.Log
import io.flutter.embedding.engine.FlutterEngine

private const val TAG = "KeepAliveService"
private const val CHANNEL_ID = "localsend_keep_alive"

// flutter_foreground_task (transfer progress) uses the notification id 1.
private const val NOTIFICATION_ID = 2

private const val ACTION_EXIT = "org.localsend.localsend_app.EXIT"
private const val EXTRA_CHANNEL_NAME = "channelName"
private const val EXTRA_TITLE = "title"
private const val EXTRA_TEXT = "text"
private const val EXTRA_EXIT_LABEL = "exitLabel"

/// Upper bound in case a transfer is never reported as finished.
private const val LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

/// Foreground service with a permanent notification that keeps LocalSend reachable in the background.
///
/// A foreground service only protects the process. The server runs in the Dart isolates of the
/// [FlutterEngine], which by default dies with the activity, e.g. when the user swipes the app away
/// from the recent apps. So [MainActivity] hands the engine over to this service when it is destroyed.
///
/// The type is "connectedDevice" because "dataSync" is limited to 6 hours per day since Android 15.
class KeepAliveService : Service() {
    companion object {
        /// Only accessed from the main thread.
        var isRunning = false
            private set

        private var instance: KeepAliveService? = null
        private var retainedEngine: FlutterEngine? = null

        /// Must be called while the app is in the foreground (Android 12+).
        fun start(context: Context, channelName: String, title: String, text: String, exitLabel: String): Boolean {
            val intent = Intent(context, KeepAliveService::class.java)
                .putExtra(EXTRA_CHANNEL_NAME, channelName)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_EXIT_LABEL, exitLabel)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "Could not start the service", e)
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, KeepAliveService::class.java))
        }

        /// Keeps the engine running without an activity.
        fun retainEngine(engine: FlutterEngine) {
            retainedEngine = engine
        }

        /// Returns the engine that outlived the previous activity, if any.
        fun takeRetainedEngine(): FlutterEngine? {
            val engine = retainedEngine
            retainedEngine = null
            return engine
        }

        /// Keeps CPU and Wi-Fi awake during a transfer. Deliberately not held while idle to save battery.
        fun setTransferActive(active: Boolean) {
            val service = instance ?: return
            if (active) service.acquireLocks() else service.releaseLocks()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_EXIT) {
            // Cleared first, so that the activity does not hand over its engine.
            isRunning = false
            MainActivity.finishCurrent()
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val notification = createNotification(intent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            instance = this
            isRunning = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter the foreground", e)
            stopSelf()
        }

        // Not sticky: after the process was killed, Android would only bring back the notification
        // but not the Flutter engine, claiming that LocalSend is reachable when it is not.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        releaseLocks()

        // Without an activity, nobody else can clean up the engine.
        takeRetainedEngine()?.let { engine ->
            // Same order as in FlutterActivity: Dart shuts down its isolates on "detached".
            engine.lifecycleChannel.appIsDetached()
            engine.destroy()
        }
        super.onDestroy()
    }

    private fun createNotification(intent: Intent): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                intent.getStringExtra(EXTRA_CHANNEL_NAME) ?: "LocalSend",
                NotificationManager.IMPORTANCE_LOW,
            )
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }

        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val exitIntent = Intent(this, KeepAliveService::class.java).setAction(ACTION_EXIT)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        @Suppress("DEPRECATION")
        val exitAction = Notification.Action.Builder(
            0,
            intent.getStringExtra(EXTRA_EXIT_LABEL),
            PendingIntent.getService(this, 0, exitIntent, pendingFlags),
        ).build()

        builder
            .setSmallIcon(R.mipmap.ic_launcher_quicktile_foreground)
            .setContentTitle(intent.getStringExtra(EXTRA_TITLE))
            .setContentText(intent.getStringExtra(EXTRA_TEXT))
            .setContentIntent(PendingIntent.getActivity(this, 0, openIntent, pendingFlags))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(exitAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalSend:Transfer").apply {
                setReferenceCounted(false)
                acquire(LOCK_TIMEOUT_MS)
            }
        }
        if (wifiLock == null) {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LocalSend:Transfer").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }
}
