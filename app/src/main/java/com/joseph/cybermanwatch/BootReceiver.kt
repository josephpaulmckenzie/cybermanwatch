package com.joseph.cybermanwatch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts the bridge after device boot and after the app itself is
 * updated (MY_PACKAGE_REPLACED) — an update kills the running service,
 * and without this the user had to stop/start the bridge manually.
 * Only restarts if the bridge was enabled and configured.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val prefs = Prefs(context)
        if (prefs.serviceEnabled && prefs.isConfigured()) {
            try {
                BridgeService.start(context)
                BridgeWatchdog.schedule(
                    context, KeepAlivePolicy.WATCHDOG_PERIOD_MS, "watchdog")
            } catch (e: Exception) {
                // Some OEMs restrict background starts; user can open
                // the app and tap Start bridge to restart manually.
            }
        }
    }
}
