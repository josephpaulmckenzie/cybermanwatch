package com.joseph.cybermanwatch

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.Executors

/** Holds the most recent replyable notification so the service can reply to it. */
object ReplyStore {
    @Volatile var lastAction: Notification.Action? = null
    @Volatile var lastRemoteInputs: Array<RemoteInput>? = null
    @Volatile var lastAppLabel: String = ""
    @Volatile var lastTitle: String = ""
}

class BridgeNotificationListener : NotificationListenerService() {

    private val sender = Executors.newSingleThreadExecutor()
    private val deduper = Deduper()

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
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
            text = last?.getCharSequence("text")?.toString()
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
            ReplyStore.lastAction = action
            ReplyStore.lastRemoteInputs = action.remoteInputs
            ReplyStore.lastAppLabel = appLabel
            ReplyStore.lastTitle = title ?: ""
        }

        val key = NotificationFormatter.dedupeKey(pkg, title, text)
        if (!deduper.shouldSend(key, System.currentTimeMillis())) return

        val message = NotificationFormatter.format(appLabel, title, text)
        val token = prefs.botToken
        val chatId = prefs.chatId
        sender.execute {
            TelegramApi(token).sendMessage(chatId, message)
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
