package com.joseph.cybermanwatch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock

/**
 * v2.0.1 bridge keep-alive.
 *
 * Joseph's Moto G kept killing/suspending the bridge when the screen
 * turned off. The v1.3.2 audit removed WAKE_LOCK as "unnecessary" —
 * wrong call for a long-poll bridge: without a partial wake lock the
 * CPU sleeps between polls, Doze defers the network, and some OEM
 * battery managers stop the foreground service outright.
 *
 * Layers, cheapest first:
 *  1. Partial WakeLock held only while BridgeService runs
 *     (referenceCounted=false, 30-min timeout, renewed every 10 min
 *     by a service thread, released in onDestroy). Battery cost is
 *     real but modest: CPU stays awake for 25s Telegram long-polls.
 *  2. START_STICKY (already was) so Android restarts a killed service.
 *  3. Watchdog alarm (inexact, allow-while-idle, no exact-alarm
 *     permission): checks every ~15 min and after task-removal /
 *     unexpected destroy; restarts the bridge only if prefs still say
 *     enabled+configured and no explicit stop suppressed it.
 *  4. Battery-optimization exemption (already requested in-app).
 *
 * Honest limit: no app can fully defeat an OEM killer or a user
 * force-stop; force-stop also cancels alarms until the app is opened.
 */
object KeepAlivePolicy {
    const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L
    const val WAKE_LOCK_RENEW_MS = 10 * 60 * 1000L
    const val WATCHDOG_PERIOD_MS = 15 * 60 * 1000L
    const val TASK_REMOVED_DELAY_MS = 10 * 1000L
    const val DESTROY_DELAY_MS = 30 * 1000L
    const val STOP_SUPPRESS_MS = 10 * 60 * 1000L

    /** Restart only when Joseph left the bridge on and paired. */
    fun shouldRestart(
        serviceEnabled: Boolean,
        configured: Boolean,
        running: Boolean,
        nowMs: Long,
        suppressUntilMs: Long
    ): Boolean =
        serviceEnabled && configured && !running && nowMs >= suppressUntilMs

    /** Next watchdog delay: periodic, or just past a stop-suppression. */
    fun nextDelayMs(nowMs: Long, suppressUntilMs: Long): Long =
        if (suppressUntilMs > nowMs) {
            minOf(WATCHDOG_PERIOD_MS, suppressUntilMs - nowMs + 5_000L)
        } else WATCHDOG_PERIOD_MS

    fun statusLine(
        wakeLockHeld: Boolean,
        batteryExempt: Boolean,
        lastRestartReason: String,
        lastRestartAtMs: Long,
        nowMs: Long
    ): String {
        val ago = when {
            lastRestartAtMs <= 0L -> "never"
            nowMs - lastRestartAtMs < 60_000L -> "just now"
            nowMs - lastRestartAtMs < 3_600_000L ->
                "${(nowMs - lastRestartAtMs) / 60_000L}m ago"
            else -> "${(nowMs - lastRestartAtMs) / 3_600_000L}h ago"
        }
        return "Keep-alive: wake lock " +
            (if (wakeLockHeld) "held" else "NOT held") +
            ", battery exempt " + (if (batteryExempt) "yes" else "NO") +
            ", last watchdog restart " +
            (if (lastRestartReason.isBlank()) ago
             else "$ago ($lastRestartReason)")
    }
}

object BridgeWatchdog {
    private const val REQUEST_CODE = 2002
    const val EXTRA_REASON = "reason"

    private fun pendingIntent(context: Context, reason: String): PendingIntent {
        val intent = Intent(context, BridgeWatchdogReceiver::class.java)
            .putExtra(EXTRA_REASON, reason)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Inexact allow-while-idle alarm: no SCHEDULE_EXACT_ALARM needed. */
    fun schedule(context: Context, delayMs: Long, reason: String) {
        try {
            val am = context.getSystemService(AlarmManager::class.java)
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L),
                pendingIntent(context, reason)
            )
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch", "watchdog schedule failed", e)
        }
    }

    fun cancel(context: Context) {
        try {
            val am = context.getSystemService(AlarmManager::class.java)
            am.cancel(pendingIntent(context, "cancel"))
        } catch (e: Exception) { }
    }

    fun batteryExempt(context: Context): Boolean = try {
        val pm = context.getSystemService(PowerManager::class.java)
        pm.isIgnoringBatteryOptimizations(context.packageName)
    } catch (e: Exception) { false }
}

class BridgeWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = Prefs(context)
        val now = System.currentTimeMillis()
        if (!prefs.serviceEnabled || !prefs.isConfigured()) {
            BridgeWatchdog.cancel(context)
            return
        }
        val reason = intent?.getStringExtra(BridgeWatchdog.EXTRA_REASON)
            ?: "watchdog"
        if (KeepAlivePolicy.shouldRestart(
                prefs.serviceEnabled, prefs.isConfigured(),
                BridgeService.isRunning, now, prefs.watchdogSuppressUntilMs
            )
        ) {
            try {
                BridgeService.start(context, fromWatchdog = true)
                prefs.lastRestartReason = reason
                prefs.lastRestartAtMs = now
                android.util.Log.i(
                    "CybermanWatch", "watchdog restarted bridge ($reason)")
            } catch (e: Exception) {
                // Android 12+ may refuse a background FGS start; record
                // it honestly instead of pretending, keep checking.
                prefs.lastRestartReason = "$reason (start refused: " +
                    "${e.javaClass.simpleName})"
                prefs.lastRestartAtMs = now
                android.util.Log.w(
                    "CybermanWatch", "watchdog restart refused", e)
            }
        }
        BridgeWatchdog.schedule(
            context,
            KeepAlivePolicy.nextDelayMs(now, prefs.watchdogSuppressUntilMs),
            "watchdog"
        )
    }
}
