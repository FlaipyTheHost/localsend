package org.localsend.localsend_app

import android.app.ActivityManager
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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.pravera.flutter_foreground_task.service.ForegroundServiceManager
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.embedding.engine.renderer.FlutterRenderer
import io.flutter.plugin.common.MethodChannel
import java.io.File

private const val TAG = "KeepAliveService"
private const val CHANNEL_ID = "localsend_keep_alive"

// flutter_foreground_task (transfer progress) uses the notification id 1.
private const val NOTIFICATION_ID = 2

private const val ACTION_EXIT = "org.localsend.localsend_app.EXIT"
private const val ACTION_START_ENGINE = "org.localsend.localsend_app.START_ENGINE"

// The texts are stored, because the service has to show the notification on boot before Dart runs.
private const val PREFS = "keep_alive"
private const val KEY_CHANNEL_NAME = "channelName"
private const val KEY_TITLE = "title"
private const val KEY_TEXT = "text"
private const val KEY_EXIT_LABEL = "exitLabel"
private const val KEY_START_ON_BOOT = "startOnBoot"

/// Exists while the user has the feature turned on. A file, because [QuickTileService] runs in another
/// process, where cached shared preferences would become outdated.
private const val ENABLED_MARKER = "keep_alive_enabled"

/// Exists while the server is known to be running, for [QuickTileService] as well.
private const val READY_MARKER = "keep_alive_ready"

/// When to stop drawing frames without an activity, in case the UI never reports that it is ready.
private const val PAUSE_TIMEOUT_MS = 15_000L

/// Gives Dart and Android a moment to clean up before the process ends.
private const val EXIT_DELAY_MS = 300L

/// Upper bound in case a transfer is never reported as finished.
private const val LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

/// Foreground service with a permanent notification that keeps LocalSend reachable in the background.
///
/// A foreground service only protects the process. The server runs in the Dart isolates of the
/// [FlutterEngine], which by default dies with the activity, e.g. when the user swipes the app away
/// from the recent apps. So [MainActivity] hands the engine over to this service when it is destroyed.
///
/// After a reboot there is no activity at all, so the service creates the engine itself.
///
/// The type is "connectedDevice" because "dataSync" is limited to 6 hours per day since Android 15
/// and must not be started on boot.
class KeepAliveService : Service() {
    companion object {
        /// Only accessed from the main thread.
        var isRunning = false
            private set

        private var instance: KeepAliveService? = null
        private var retainedEngine: FlutterEngine? = null

        /// Whether Dart already listens to share intents in the retained engine.
        var retainedShareIntentReady = false
            private set

        /// Whether the user has the feature turned on. Works in every process.
        fun isEnabled(context: Context): Boolean = enabledMarker(context).exists()

        /// Like [isRunning], but works in every process.
        @Suppress("DEPRECATION") // Still returns the services of the own app.
        fun isRunningInAnyProcess(context: Context): Boolean {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            return activityManager.getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == KeepAliveService::class.java.name && it.foreground }
        }

        /// Quits the whole app. The service must be running.
        fun exit(context: Context) {
            try {
                context.startService(exitIntent(context))
            } catch (e: Exception) {
                Log.w(TAG, "Could not exit", e)
            }
        }

        private fun exitIntent(context: Context) = Intent(context, KeepAliveService::class.java).setAction(ACTION_EXIT)

        private fun enabledMarker(context: Context) = File(context.noBackupFilesDir, ENABLED_MARKER)

        private fun readyMarker(context: Context) = File(context.noBackupFilesDir, READY_MARKER)

        /// Whether the server has confirmed that it is running. Works in every process.
        /// Only meaningful while the service is running.
        fun isReady(context: Context): Boolean = readyMarker(context).exists()

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /// Starts the service, or updates the notification if it is already running.
        /// Unless it is running, the app must be in the foreground (Android 12+).
        fun start(
            context: Context,
            channelName: String,
            title: String,
            text: String,
            exitLabel: String,
            startOnBoot: Boolean,
            serverRunning: Boolean,
        ): Boolean {
            prefs(context).edit()
                .putString(KEY_CHANNEL_NAME, channelName)
                .putString(KEY_TITLE, title)
                .putString(KEY_TEXT, text)
                .putString(KEY_EXIT_LABEL, exitLabel)
                .putBoolean(KEY_START_ON_BOOT, startOnBoot)
                .apply()

            try {
                enabledMarker(context).createNewFile()
                if (serverRunning) readyMarker(context).createNewFile() else readyMarker(context).delete()
            } catch (e: Exception) {
                Log.w(TAG, "Could not store the state", e)
            }

            val service = instance ?: return startService(context, Intent(context, KeepAliveService::class.java))
            service.enterForeground()
            return true
        }

        /// Starts the service together with a new engine. Only allowed in special cases like on boot
        /// or when the user clicks on a quick tile.
        fun startWithoutActivity(context: Context): Boolean {
            return startService(context, Intent(context, KeepAliveService::class.java).setAction(ACTION_START_ENGINE))
        }

        fun isStartOnBoot(context: Context): Boolean = prefs(context).getBoolean(KEY_START_ON_BOOT, false)

        private fun startService(context: Context, intent: Intent): Boolean {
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

        /// Called when the user turns the feature off.
        fun stop(context: Context) {
            prefs(context).edit().putBoolean(KEY_START_ON_BOOT, false).apply()
            enabledMarker(context).delete()
            context.stopService(Intent(context, KeepAliveService::class.java))
        }

        /// Keeps the engine running without an activity.
        fun retainEngine(context: Context, engine: FlutterEngine, shareIntentReady: Boolean) {
            retainedEngine = engine
            retainedShareIntentReady = shareIntentReady

            val handler = BackgroundMethodHandler(context.applicationContext)
            MethodChannel(engine.dartExecutor.binaryMessenger, CHANNEL).setMethodCallHandler { call, result ->
                when (call.method) {
                    // BootReceiver already checked it. Dart would otherwise wait for a dialog nobody can see.
                    "requestLocalNetworkPermission" -> result.success(true)

                    "hasActivity" -> result.success(false)

                    "shareIntentReady" -> {
                        // The UI has been built, which was the last thing that needed frames.
                        retainedShareIntentReady = true
                        pauseEngineWithoutActivity()
                        result.success(null)
                    }

                    else -> handler.onMethodCall(call, result)
                }
            }
        }

        /// Stops drawing frames (e.g. animations) that nobody can see.
        private fun pauseEngineWithoutActivity() {
            retainedEngine?.lifecycleChannel?.appIsPaused()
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
            stopTransferService()
            stopSelf()

            // The Rust server and the discovery run on native threads that can outlive the Flutter engine.
            // Only the end of the process guarantees that the device is not reachable anymore.
            Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, EXIT_DELAY_MS)
            return START_NOT_STICKY
        }

        if (enterForeground()) {
            instance = this
            isRunning = true
            if (intent.action == ACTION_START_ENGINE && retainedEngine == null && !MainActivity.exists) {
                startEngine()
            }
        } else {
            stopSelf()
        }

        // Not sticky: after the process was killed, Android would only bring back the notification
        // but not the Flutter engine, claiming that LocalSend is reachable when it is not.
        return START_NOT_STICKY
    }

    /// Properly stops the service of flutter_foreground_task, if a transfer is running.
    /// Otherwise, Android would bring its notification back after the process ended.
    private fun stopTransferService() {
        try {
            ForegroundServiceManager().stop(applicationContext)
        } catch (e: Exception) {
            Log.d(TAG, "No transfer service to stop: $e")
        }
    }

    private fun enterForeground(): Boolean {
        return try {
            val notification = createNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter the foreground", e)
            false
        }
    }

    /// Runs the app without a UI. [MainActivity] takes over the engine once the user opens the app.
    private fun startEngine() {
        try {
            Log.i(TAG, "Starting without an activity")
            readyMarker(this).delete()
            val engine = FlutterEngine(applicationContext)
            retainEngine(this, engine, shareIntentReady = false)
            engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())

            // Without a view, the screen has no size. Use the real one, so that the UI can be laid out.
            val display = resources.displayMetrics
            engine.renderer.setViewportMetrics(
                FlutterRenderer.ViewportMetrics().apply {
                    devicePixelRatio = display.density
                    width = display.widthPixels
                    height = display.heightPixels
                    minWidth = width
                    maxWidth = width
                    minHeight = height
                    maxHeight = height
                }
            )
            Handler(Looper.getMainLooper()).postDelayed({ pauseEngineWithoutActivity() }, PAUSE_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start the Flutter engine", e)
            stopSelf()
        }
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        readyMarker(this).delete()
        releaseLocks()

        // Without an activity, nobody else can clean up the engine.
        takeRetainedEngine()?.let { engine ->
            // Same order as in FlutterActivity: Dart shuts down its isolates on "detached".
            engine.lifecycleChannel.appIsDetached()
            engine.destroy()
        }
        super.onDestroy()
    }

    private fun createNotification(): Notification {
        val prefs = prefs(this)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                prefs.getString(KEY_CHANNEL_NAME, "LocalSend"),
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
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        @Suppress("DEPRECATION")
        val exitAction = Notification.Action.Builder(
            0,
            prefs.getString(KEY_EXIT_LABEL, "Exit"),
            PendingIntent.getService(this, 0, exitIntent(this), pendingFlags),
        ).build()

        builder
            .setSmallIcon(R.mipmap.ic_launcher_quicktile_foreground)
            .setContentTitle(prefs.getString(KEY_TITLE, "LocalSend"))
            .setContentText(prefs.getString(KEY_TEXT, ""))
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
