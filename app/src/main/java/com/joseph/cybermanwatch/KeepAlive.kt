package com.joseph.cybermanwatch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.ActivityManager
import android.os.Build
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
    const val WATCHDOG_PERIOD_MS = 4 * 60 * 1000L
    const val HEARTBEAT_MS = 60 * 1000L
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

    /** Exact alarms only when the OS will actually honor them. */
    fun useExactAlarm(sdkInt: Int, canScheduleExact: Boolean): Boolean =
        sdkInt < 31 || canScheduleExact

    /** ApplicationExitInfo reason -> plain words (API 30+ constants). */
    fun exitReasonName(reason: Int): String = when (reason) {
        1 -> "process exited itself"          // REASON_EXIT_SELF
        2 -> "killed by a signal"             // REASON_SIGNALED
        3 -> "low memory kill"                // REASON_LOW_MEMORY
        4 -> "crash"                          // REASON_CRASH
        5 -> "native crash"                   // REASON_CRASH_NATIVE
        6 -> "ANR (not responding)"           // REASON_ANR
        7 -> "initialization failure"         // REASON_INITIALIZATION_FAILURE
        8 -> "permission change"              // REASON_PERMISSION_CHANGE
        9 -> "excessive resource use"         // REASON_EXCESSIVE_RESOURCE_USAGE
        10 -> "user force-stopped it"         // REASON_USER_REQUESTED
        11 -> "user switched away"            // REASON_USER_STOPPED
        12 -> "dependency died"               // REASON_DEPENDENCY_DIED
        13 -> "other system kill"             // REASON_OTHER
        14 -> "freezer kill"                  // REASON_FREEZER
        15 -> "package state change"          // REASON_PACKAGE_STATE_CHANGE
        16 -> "package updated"               // REASON_PACKAGE_UPDATED
        else -> "unknown reason $reason"
    }

    fun agoText(atMs: Long, nowMs: Long): String = when {
        atMs <= 0L -> "never"
        nowMs - atMs < 90_000L -> "just now"
        nowMs - atMs < 3_600_000L -> "${(nowMs - atMs) / 60_000L}m ago"
        nowMs - atMs < 86_400_000L -> "${(nowMs - atMs) / 3_600_000L}h ago"
        else -> "${(nowMs - atMs) / 86_400_000L}d ago"
    }

    fun durationText(ms: Long): String = when {
        ms < 90_000L -> "${ms / 1000L}s"
        ms < 3_600_000L -> "${ms / 60_000L}m"
        else -> "${ms / 3_600_000L}h ${(ms % 3_600_000L) / 60_000L}m"
    }

    /** Diagnostics block for app + wrist status. */
    fun diagnosticsLine(
        exactAlarmGranted: Boolean,
        lastAliveMs: Long,
        lastGapMs: Long,
        lastGapAtMs: Long,
        lastExitSummary: String,
        nowMs: Long
    ): String = buildString {
        append("Exact-alarm watchdog: ")
        append(if (exactAlarmGranted) "granted (checks every 4m)"
               else "NOT granted — tap 'Grant exact alarms' in the app")
        append("\nLast heartbeat: ").append(agoText(lastAliveMs, nowMs))
        if (lastGapMs > 180_000L) {
            append("\nLast dead gap: ").append(durationText(lastGapMs))
            append(" (ended ").append(agoText(lastGapAtMs, nowMs)).append(")")
        }
        if (lastExitSummary.isNotBlank()) {
            append("\nPrevious process death: ").append(lastExitSummary)
        }
    }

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

    fun exactAlarmGranted(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT < 31) true
        else context.getSystemService(AlarmManager::class.java)
            .canScheduleExactAlarms()
    } catch (e: Exception) { false }

    /**
     * v2.0.4: exact allow-while-idle alarm when granted. The inexact
     * v2.0.1 alarm could be deferred far past its time in Doze, so a
     * killed bridge stayed dead. Exact-alarm delivery also briefly
     * whitelists the app, which helps the FGS restart be accepted.
     * Falls back to inexact when not granted (never crashes).
     */
    fun schedule(context: Context, delayMs: Long, reason: String) {
        try {
            val am = context.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() +
                delayMs.coerceAtLeast(1_000L)
            // Alarm-clock alarm first: setExactAndAllowWhileIdle is
            // quota-limited to ~1 fire per 9 min while the device is
            // idle, and Joseph's bridge dies ~10 min after screen-off
            // — too slow. Alarm-clock alarms are quota-exempt, wake
            // the device, and briefly whitelist the app for the FGS
            // restart. Trade-off: Android shows a small alarm-clock
            // icon / "next alarm" entry while the bridge is enabled.
            try {
                val show = PendingIntent.getActivity(
                    context, REQUEST_CODE + 1,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE)
                am.setAlarmClock(
                    AlarmManager.AlarmClockInfo(
                        System.currentTimeMillis() +
                            delayMs.coerceAtLeast(1_000L), show),
                    pendingIntent(context, reason))
                return
            } catch (e: Exception) {
                android.util.Log.w(
                    "CybermanWatch", "alarm-clock watchdog failed", e)
            }
            if (KeepAlivePolicy.useExactAlarm(
                    Build.VERSION.SDK_INT, exactAlarmGranted(context))) {
                try {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, at,
                        pendingIntent(context, reason))
                    return
                } catch (e: SecurityException) {
                    // Grant revoked between check and set: fall through.
                }
            }
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, at,
                pendingIntent(context, reason))
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch", "watchdog schedule failed", e)
        }
    }

    /**
     * Record why the previous process died (API 30+). Called at bridge
     * start; the summary survives in prefs for app/wrist status, so a
     * screen-off kill finally leaves evidence instead of a mystery.
     */
    fun recordLastExit(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = context.getSystemService(ActivityManager::class.java)
            val info = am.getHistoricalProcessExitReasons(
                context.packageName, 0, 1).firstOrNull() ?: return
            val prefs = Prefs(context)
            val summary = KeepAlivePolicy.exitReasonName(info.reason) +
                " " + KeepAlivePolicy.agoText(
                    info.timestamp, System.currentTimeMillis()) +
                (info.description?.takeIf { it.isNotBlank() }
                    ?.let { " — $it" } ?: "")
            if (summary != prefs.lastExitSummary) {
                prefs.lastExitSummary = summary
            }
            android.util.Log.i("CybermanWatch", "last exit: $summary")
        } catch (e: Exception) { }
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
