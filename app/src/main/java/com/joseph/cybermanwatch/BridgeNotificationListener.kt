package com.joseph.cybermanwatch

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Holds the most recent replyable notification so the service can reply
 * to it. One atomic snapshot (no torn action/title pairs), with the
 * post time so stale targets expire instead of replying into an old
 * conversation hours later.
 */
object ReplyStore {
    data class Target(
        val action: Notification.Action,
        val remoteInputs: Array<RemoteInput>,
        val appLabel: String,
        val title: String,
        val notifKey: String,
        val postedAtMs: Long
    )

    @Volatile var last: Target? = null
        private set

    fun store(target: Target) { last = target }
    fun clear() { last = null }
    fun clearIfKey(key: String) { if (last?.notifKey == key) last = null }
}

class BridgeNotificationListener : NotificationListenerService() {

    // Bounded queue: during a network outage, drop the oldest queued
    // notifications instead of delivering a huge stale backlog in order.
    private val sender = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(50),
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val deduper = Deduper()

    override fun onListenerConnected() {
        instance = this
        reviveBridgeIfDead("notification listener connected")
    }

    /**
     * v2.0.4: the system keeps this listener bound even when the OEM
     * kills the bridge process. Any notification (or a rebind) is a
     * chance to revive a dead bridge Joseph left enabled — much
     * sooner than the watchdog alarm. Explicit Stop is respected.
     */
    private fun reviveBridgeIfDead(reason: String) {
        try {
            if (BridgeService.isRunning) return
            val prefs = Prefs(this)
            if (!prefs.serviceEnabled || !prefs.isConfigured()) return
            if (System.currentTimeMillis() < prefs.watchdogSuppressUntilMs)
                return
            BridgeService.start(this, fromWatchdog = true)
            prefs.lastRestartReason = reason
            prefs.lastRestartAtMs = System.currentTimeMillis()
        } catch (e: Exception) {
            // Background FGS start may be refused; watchdog still tries.
            try {
                val prefs = Prefs(this)
                prefs.lastRestartReason =
                    "$reason (start refused: ${e.javaClass.simpleName})"
                prefs.lastRestartAtMs = System.currentTimeMillis()
            } catch (ignored: Exception) { }
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        ReplyStore.clear()
        // Ask the system to rebind so a disconnect can self-heal.
        try {
            requestRebind(android.content.ComponentName(
                this, BridgeNotificationListener::class.java))
        } catch (e: Exception) { }
    }

    override fun onDestroy() {
        sender.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // If the replyable notification goes away, so does the target.
        sbn.key?.let { ReplyStore.clearIfKey(it) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        reviveBridgeIfDead("notification arrived")
        try {
            handle(sbn)
        } catch (e: Exception) {
            // Never crash the listener over one bad notification.
        }
    }

    private fun handle(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        if (NoiseFilter.isTelegram(pkg)) return // loop prevention

        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (sbn.isOngoing) return

        val prefs = Prefs(this)
        if (!prefs.isConfigured() || !prefs.serviceEnabled) return
        if (!prefs.isPackageAllowed(pkg)) return

        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        var text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        if (text.isNullOrBlank()) {
            // MessagingStyle: pull the last message.
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            val last = messages?.lastOrNull() as? Bundle
            val senderName = last?.getCharSequence("sender")?.toString()
            val msgText = last?.getCharSequence("text")?.toString()
            text = when {
                msgText.isNullOrBlank() -> null
                senderName.isNullOrBlank() -> msgText
                else -> "$senderName: $msgText"
            }
        }
        if (title.isNullOrBlank() && text.isNullOrBlank()) return

        val appLabel = try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }

        // Remember reply action (most recent wins).
        n.actions?.firstOrNull { action ->
            action.remoteInputs?.any { it.allowFreeFormInput } == true
        }?.let { action ->
            ReplyStore.store(
                ReplyStore.Target(
                    action = action,
                    remoteInputs = action.remoteInputs,
                    appLabel = appLabel,
                    title = title ?: "",
                    notifKey = sbn.key ?: "",
                    postedAtMs = sbn.postTime
                )
            )
        }

        val key = NotificationFormatter.dedupeKey(pkg, title, text)
        if (!deduper.shouldSend(key, System.currentTimeMillis())) return

        val message = NotificationFormatter.format(appLabel, title, text)
        val token = prefs.botToken
        val chatId = prefs.chatId
        sender.execute {
            val api = TelegramApi(token)
            if (!api.sendMessage(chatId, message)) {
                // One retry; if that fails too, un-mark dedupe so a
                // repost of the same notification can still get through
                // instead of being suppressed for the dedupe window.
                Thread.sleep(2_000)
                if (!api.sendMessage(chatId, message)) deduper.unmark(key)
            }
        }
    }

    fun dismissAll() {
        try {
            cancelAllNotifications()
        } catch (e: Exception) {
        }
    }

    companion object {
        @Volatile var instance: BridgeNotificationListener? = null
    }
}
