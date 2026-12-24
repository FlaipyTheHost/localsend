package org.localsend.localsend_app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/// Brings [KeepAliveService] back after a reboot or an app update, if the user wants that.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        // Without an activity, the permission could not be requested and the server would be unreachable.
        if (KeepAliveService.isStartOnBoot(context) && hasLocalNetworkPermission(context)) {
            KeepAliveService.startWithoutActivity(context)
        }
    }
}
