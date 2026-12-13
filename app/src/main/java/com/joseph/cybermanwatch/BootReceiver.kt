package com.joseph.cybermanwatch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = Prefs(context)
        if (prefs.serviceEnabled && prefs.isConfigured()) {
            try {
                BridgeService.start(context)
            } catch (e: Exception) {
                // Some OEMs restrict boot starts; user can open the app to restart.
            }
        }
    }
}
