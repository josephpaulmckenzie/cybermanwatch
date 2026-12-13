package com.joseph.cybermanwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlin.concurrent.thread

/**
 * Foreground service that long-polls Telegram for commands.
 * SECURITY: only messages from the configured chat ID are executed.
 * Everything else is ignored.
 */
class BridgeService : Service() {

    @Volatile private var running = false
    private var worker: Thread? = null
    private lateinit var handler: CommandHandler

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        handler = CommandHandler(this)
        // Warm the AiDot cache in the background so the first lights
        // command doesn't pay the cold cloud-login cost.
        AiDotController.prewarm(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        if (!running) {
            running = true
            worker = thread(name = "bridge-poll", isDaemon = true) { pollLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun pollLoop() {
        var backoffMs = 2_000L
        while (running) {
            try {
                val prefs = Prefs(this)
                if (!prefs.isConfigured() || !prefs.serviceEnabled) {
                    sleepQuietly(5_000)
                    continue
                }
                val api = TelegramApi(prefs.botToken)
                val updates = api.getUpdates(prefs.updateOffset, timeoutSec = 25)
                if (updates == null) {
                    sleepQuietly(backoffMs)
                    backoffMs = minOf(backoffMs * 2, 60_000)
                    continue
                }
                backoffMs = 2_000
                for (update in updates) {
                    if (update.updateId >= prefs.updateOffset) {
                        prefs.updateOffset = update.updateId + 1
                    }
                    handleUpdate(api, prefs, update)
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                sleepQuietly(backoffMs)
                backoffMs = minOf(backoffMs * 2, 60_000)
            }
        }
    }

    private fun handleUpdate(api: TelegramApi, prefs: Prefs, update: TelegramApi.Update) {
        // SECURITY: only Joseph's configured chat may control the phone.
        if (update.chatId != prefs.chatId || prefs.chatId == 0L) return

        val rawText = update.text ?: update.callbackData ?: return
        val parsed = CommandParser.parse(rawText)
        val reply = handler.execute(parsed) ?: return

        if (update.callbackQueryId != null) {
            api.answerCallback(update.callbackQueryId)
        }
        if (reply == CommandHandler.CONTROLS_MARKER) {
            api.sendMessage(prefs.chatId, "🎵 Music controls:", withControls = true)
        } else {
            api.sendMessage(prefs.chatId, reply)
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            throw e
        }
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "CybermanWatch", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Keeps the watch bridge connected" }
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("CybermanWatch")
            .setContentText("Forwarding notifications to your watch")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "spark_bridge"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
