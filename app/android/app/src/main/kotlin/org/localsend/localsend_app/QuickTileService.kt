package org.localsend.localsend_app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import androidx.annotation.RequiresApi

/// How long to wait until the server has started or stopped.
private const val SWITCH_TIMEOUT_MS = 15_000L
private const val POLL_INTERVAL_MS = 300L

/**
 * Quick tile that turns the background service on or off, i.e. whether this device can be found.
 * It only launches the app if the user has turned off the background service in the settings.
 *
 * Runs in its own process, so it survives that [KeepAliveService] ends the process of the app.
 * @see https://dev.to/djsmk123/fluttercreate-custom-quick-title-android-only-3ehp
 * @see https://github.com/ProtonVPN/android-app/blob/2290b3c6b8b5ded339d69ec7c12e15acbb4b4b3d/app/src/main/java/com/protonvpn/android/components/QuickTileService.kt#L171
 */
@RequiresApi(Build.VERSION_CODES.N)
class QuickTileService : TileService() {
    private val handler = Handler(Looper.getMainLooper())

    /// The state the user is waiting for, or null.
    private var target: Boolean? = null
    private var deadline = 0L
    private val poll = Runnable { refresh() }

    override fun onClick() {
        super.onClick()

        if (target != null) {
            return
        }

        // On Android 17+, the app has to request the local network permission first.
        if (!KeepAliveService.isEnabled(this) || !hasLocalNetworkPermission(this)) {
            launchApp()
            return
        }

        val turnOn = !KeepAliveService.isRunningInAnyProcess(this)
        if (turnOn) {
            // Android allows this from the background because the user clicked on the tile.
            if (!KeepAliveService.startWithoutActivity(this)) {
                launchApp()
                return
            }
        } else {
            KeepAliveService.exit(this)
        }

        waitFor(turnOn)
    }

    override fun onStartListening() {
        super.onStartListening()
        if (target == null && KeepAliveService.isRunningInAnyProcess(this) && !KeepAliveService.isReady(this)) {
            // Still starting, e.g. after a reboot.
            waitFor(true)
        } else {
            refresh()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        super.onDestroy()
    }

    private fun waitFor(active: Boolean) {
        target = active
        deadline = SystemClock.elapsedRealtime() + SWITCH_TIMEOUT_MS
        refresh()
    }

    /// Shows whether the server is reachable, not only whether the service exists.
    private fun refresh() {
        handler.removeCallbacks(poll)
        val running = KeepAliveService.isRunningInAnyProcess(this)
        val reachable = running && KeepAliveService.isReady(this)
        val done = when (target) {
            null -> true
            true -> reachable
            false -> !running
        }
        if (done || SystemClock.elapsedRealtime() >= deadline) {
            target = null
            updateTile(if (reachable) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE)
        } else {
            updateTile(Tile.STATE_UNAVAILABLE)
            handler.postDelayed(poll, POLL_INTERVAL_MS)
        }
    }

    private fun updateTile(state: Int) {
        // The tile is only available between `onStartListening` and
        // `onStopListening`, so we ensure the tile is available
        if (qsTile == null) {
            return
        }

        qsTile.icon =
            Icon.createWithResource(this, R.mipmap.ic_launcher_quicktile_foreground)
        qsTile.label = packageManager.getApplicationLabel(application.applicationInfo)
        qsTile.state = state
        qsTile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchApp() {
        try{
            val launchIntent = getLaunchIntent()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Starting from `Build.VERSION_CODES.UPSIDE_DOWN_CAKE` we can
                // no longer start and collapse an Intent. We need to use a
                // PendingIntent instead.
                //
                // The request code can be used to identify the pending intent
                // request if needed. We don't, hence the 0.
                //
                // The launch intent used for the tile doesn't need any data
                // thus we mark it as immutable to ensure maximal reuse.
                startActivityAndCollapse(
                    PendingIntent.getActivity(this, 0, launchIntent,
                        PendingIntent.FLAG_IMMUTABLE)
                )
            } else {
                // For any version below `Build.VERSION_CODES.UPSIDE_DOWN_CAKE`
                // we can simply start the intent directly.
                startActivityAndCollapse(launchIntent)
            }
        }
        catch (e:Exception){
            Log.w(this.javaClass.toString(),"Exception $e")
        }
    }

    private fun getLaunchIntent(): Intent {
        // Getting the launch intent from the package manager is the optimal
        // way to get the proper intent to launch the app.
        val cleanIntent = packageManager.getLaunchIntentForPackage(packageName)

        return if (cleanIntent != null) {
            cleanIntent
        } else {
            // If we can't get the launch intent from the PM, then we default
            // back to creating one by instantiating the app intent ourself.
            val dirtyIntent = MainActivity.createDefaultIntent(this)
            dirtyIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            dirtyIntent
        }
    }

    private fun appIsAlreadyRunning(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        } else {
            info.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND
        }
    }
}