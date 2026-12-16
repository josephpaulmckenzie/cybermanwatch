package com.joseph.cybermanwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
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
    // Generation guard: a stopped instance's worker must not execute
    // commands after a new instance starts (stop->start overlap).
    @Volatile private var generation = 0
    private var worker: Thread? = null
    private var relayWorker: Thread? = null
    private var batteryWorker: Thread? = null
    private var keepAliveWorker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var handler: CommandHandler

    // Numbered text-menu state (Mercury can't show inline buttons, so
    // Joseph replies with a number). Single authorized chat only.
    @Volatile private var menuScreen: MenuScreen? = null
    @Volatile private var menuAtMs: Long = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        handler = CommandHandler(this)
        // Mac screenshots go out as Telegram photos to the paired chat.
        // Before a 'photo' capture, re-claim the camera FGS type in
        // case CAMERA was granted after the bridge started (Android 14
        // only grants while-in-use camera access to an FGS that
        // declared the camera type; dataSync alone -> error 4).
        handler.beforePhoto = { startForegroundWithNotification() }
        handler.photoSink = { jpeg, caption ->
            val prefs = Prefs(this)
            prefs.isConfigured() &&
                TelegramApi(prefs.botToken).sendPhoto(prefs.chatId, jpeg, caption)
        }
        // Command Center phone API (v1.9) shares this handler; it only
        // actually listens while the bridge runs + toggle is on.
        PhoneApi.registerHandler(this, handler)
        // Security camera (v2.0) claims the camera FGS type the same
        // way one-shot photo does.
        SecurityCamera.init(this) { startForegroundWithNotification() }
        // Warm the AiDot cache in the background so the first lights
        // command doesn't pay the cold cloud-login cost.
        AiDotController.prewarm(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForegroundWithNotification()
        } catch (e: Exception) {
            android.util.Log.e("CybermanWatch", "startForeground failed", e)
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        // v2.0.4 diagnostics: how long were we dead, and why?
        try {
            val prefs = Prefs(this)
            val now = System.currentTimeMillis()
            if (prefs.lastAliveMs > 0L && now - prefs.lastAliveMs > 180_000L) {
                prefs.lastGapMs = now - prefs.lastAliveMs
                prefs.lastGapAtMs = now
            }
            prefs.lastAliveMs = now
            BridgeWatchdog.recordLastExit(this)
        } catch (e: Exception) { }
        // Watchdog checks in even if this process is later killed.
        BridgeWatchdog.schedule(
            this, KeepAlivePolicy.WATCHDOG_PERIOD_MS, "watchdog")
        if (!running) {
            running = true
            isRunning = true
            val gen = ++generation
            worker = thread(name = "bridge-poll", isDaemon = true) { pollLoop(gen) }
            relayWorker = thread(name = "spark-relay", isDaemon = true) { relayLoop(gen) }
            batteryWorker = thread(name = "battery-guardian", isDaemon = true) { batteryLoop(gen) }
            keepAliveWorker = thread(name = "keep-alive", isDaemon = true) { keepAliveLoop(gen) }
            // Start the phone API if Joseph enabled it (no-op if off;
            // bind failure is recorded, never crashes the bridge).
            PhoneApi.refresh(this)
            // Re-arm the security camera if Joseph left it armed
            // (persisted flag; default off, explicit arm only).
            SecurityCamera.restoreOnBridgeStart(this)
            // Re-arm a persisted lights timer (fires at once if overdue).
            LightScheduler.rearmOnBridgeStart(this)
            // Register the bot command list (fire-and-forget) so clients
            // with a command menu offer taps.
            thread(name = "set-commands", isDaemon = true) {
                try {
                    val prefs = Prefs(this)
                    if (prefs.isConfigured()) {
                        val ok = TelegramApi(prefs.botToken).setMyCommands()
                        android.util.Log.i("CybermanWatch", "setMyCommands: $ok")
                    }
                } catch (e: Exception) {
                    android.util.Log.w("CybermanWatch", "setMyCommands failed", e)
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped from Recents: some OEMs kill the service next.
        // Watchdog checks shortly after and revives it if Joseph
        // left the bridge enabled (explicit Stop suppresses this).
        val prefs = Prefs(this)
        if (prefs.serviceEnabled && prefs.isConfigured()) {
            BridgeWatchdog.schedule(
                this, KeepAlivePolicy.TASK_REMOVED_DELAY_MS, "task removed")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        generation++
        worker?.interrupt()
        relayWorker?.interrupt()
        batteryWorker?.interrupt()
        keepAliveWorker?.interrupt()
        releaseWakeLock()
        // Unexpected destroy while enabled (OEM kill, crash-restart):
        // watchdog revives. Explicit Stop sets enabled=false and a
        // suppression window first, so this stays quiet then.
        try {
            val prefs = Prefs(this)
            if (prefs.serviceEnabled && prefs.isConfigured() &&
                System.currentTimeMillis() >= prefs.watchdogSuppressUntilMs
            ) {
                BridgeWatchdog.schedule(
                    this, KeepAlivePolicy.DESTROY_DELAY_MS, "service destroyed")
            }
        } catch (e: Exception) { }
        PhoneApi.unregisterHandler()
        // Camera off with the bridge; persisted armed flag survives
        // so the next bridge start re-arms.
        SecurityCamera.onBridgeStop()
        try { handler.shutdown() } catch (e: Exception) { }
        super.onDestroy()
    }

    /**
     * Partial wake lock: CPU stays awake for Telegram long-polls with
     * the screen off (the v2.0.1 fix). Held only while the service
     * runs; 30-min timeout is a safety net, renewed every 10 min.
     */
    @Synchronized
    private fun acquireWakeLock() {
        try {
            val wl = wakeLock ?: run {
                val pm = getSystemService(PowerManager::class.java)
                pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "CybermanWatch:bridge"
                ).apply { setReferenceCounted(false) }
                    .also { wakeLock = it }
            }
            wl.acquire(KeepAlivePolicy.WAKE_LOCK_TIMEOUT_MS)
            isWakeLockHeld = wl.isHeld
        } catch (e: Exception) {
            isWakeLockHeld = false
            android.util.Log.w("CybermanWatch", "wake lock failed", e)
        }
    }

    @Synchronized
    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) { }
        isWakeLockHeld = false
    }

    private fun keepAliveLoop(gen: Int) {
        // v2.0.4: tick every 30s instead of sleeping 10 min. The old
        // loop slept WAKE_LOCK_RENEW_MS in one Thread.sleep; if the
        // OEM froze/deferred that thread screen-off, renewal (and any
        // sign of life) silently stopped. Now: heartbeat persisted
        // every minute (gap evidence), wake lock re-acquired the
        // moment it is found unheld, full renew every 10 min.
        var lastHeartbeat = 0L
        var lastRenew = System.currentTimeMillis()
        while (running && gen == generation) {
            try {
                sleepQuietly(30_000L)
                if (!running || gen != generation) break
                val now = System.currentTimeMillis()
                val held = try { wakeLock?.isHeld == true }
                    catch (e: Exception) { false }
                if (!held) {
                    android.util.Log.w("CybermanWatch",
                        "wake lock found unheld; re-acquiring")
                    acquireWakeLock()
                    lastRenew = now
                } else if (now - lastRenew >=
                    KeepAlivePolicy.WAKE_LOCK_RENEW_MS) {
                    synchronized(this) {
                        try {
                            wakeLock?.let { if (it.isHeld) it.release() }
                        } catch (e: Exception) { }
                    }
                    acquireWakeLock()
                    lastRenew = now
                }
                if (now - lastHeartbeat >= KeepAlivePolicy.HEARTBEAT_MS) {
                    try { Prefs(this).lastAliveMs = now }
                    catch (e: Exception) { }
                    lastHeartbeat = now
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) { }
        }
    }

    private fun pollLoop(gen: Int) {
        var backoffMs = 2_000L
        while (running && gen == generation) {
            try {
                val prefs = Prefs(this)
                if (!prefs.isConfigured() || !prefs.serviceEnabled) {
                    sleepQuietly(5_000)
                    continue
                }
                val api = TelegramApi(prefs.botToken)
                val updates = api.getUpdates(prefs.updateOffset, timeoutSec = 25)
                if (updates == null) {
                    lastPollError = api.lastError
                    if (api.lastError != null) {
                        android.util.Log.w("CybermanWatch", api.lastError!!)
                    }
                    sleepQuietly(backoffMs)
                    backoffMs = PollPolicy.nextBackoffMs(backoffMs, api.retryAfterSec)
                    continue
                }
                lastPollError = null
                backoffMs = 2_000
                for (update in updates) {
                    if (!running || gen != generation) break
                    // Duplicate/redelivered update: never re-execute.
                    if (PollPolicy.isDuplicate(update.updateId, prefs.updateOffset)) {
                        continue
                    }
                    // Persist offset (commit) BEFORE executing: a crash
                    // mid-command loses that command rather than replaying
                    // it (double ring/toggle) after restart.
                    prefs.updateOffset = update.updateId + 1
                    handleUpdate(api, prefs, update)
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                sleepQuietly(backoffMs)
                backoffMs = PollPolicy.nextBackoffMs(backoffMs)
            }
        }
    }

    /**
     * Spark relay: poll the ntfy down-topic for Spark's replies and
     * forward them to the paired chat (buzzes the watch). Only while
     * the bridge runs; deduped by message id; cursor persisted so a
     * restart doesn't replay old replies.
     */
    private fun relayLoop(gen: Int) {
        val deduper = RelayDeduper()
        var backoffMs = 15_000L
        while (running && gen == generation) {
            try {
                val prefs = Prefs(this)
                val topic = prefs.relayTopic
                if (!prefs.isConfigured() || !prefs.serviceEnabled ||
                    !RelayTopic.isValid(topic)
                ) {
                    sleepQuietly(20_000)
                    continue
                }
                var since = prefs.relayLastSeenSec
                if (since <= 0L) {
                    // First run: don't replay ancient replies.
                    since = System.currentTimeMillis() / 1000 - 120
                    prefs.relayLastSeenSec = since
                }
                val replies = RelayClient(topic).pollReplies(since)
                if (replies == null) {
                    sleepQuietly(backoffMs)
                    backoffMs = minOf(backoffMs * 2, 120_000L)
                    continue
                }
                backoffMs = 15_000L
                var maxSeen = since
                for ((ntfyTimeSec, msg) in replies) {
                    if (ntfyTimeSec > maxSeen) maxSeen = ntfyTimeSec
                    if (!deduper.firstSeen(msg.id)) continue
                    if (!running || gen != generation) break
                    // Remember for Command Center reply polling too.
                    SparkReplyStore.put(msg.id, msg.text)
                    TelegramApi(prefs.botToken)
                        .sendMessage(prefs.chatId, "✨ Spark: ${msg.text}")
                }
                if (maxSeen > since) prefs.relayLastSeenSec = maxSeen
                sleepQuietly(15_000)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                try { sleepQuietly(backoffMs) } catch (ie: InterruptedException) { break }
                backoffMs = minOf(backoffMs * 2, 120_000L)
            }
        }
    }

    /**
     * Battery guardian: one watch alert at 20% and one at 10% per
     * discharge cycle (persisted flags, reset on charge). Checked
     * once a minute; silent when disabled in settings.
     */
    private fun batteryLoop(gen: Int) {
        while (running && gen == generation) {
            try {
                val prefs = Prefs(this)
                if (prefs.isConfigured() && prefs.serviceEnabled &&
                    prefs.batteryAlertsEnabled
                ) {
                    val state = PhoneBattery.read(this)
                    val level = state.levelPct
                    if (level != null) {
                        when (val d = BatteryLogic.decide(
                            level, state.charging,
                            prefs.batteryAlerted20, prefs.batteryAlerted10)) {
                            is BatteryLogic.Decision.Alert -> {
                                // Persist BEFORE sending: a crash must not
                                // turn one alert into a spam loop.
                                if (d.threshold <= BatteryLogic.CRITICAL) {
                                    prefs.batteryAlerted10 = true
                                    prefs.batteryAlerted20 = true
                                } else prefs.batteryAlerted20 = true
                                TelegramApi(prefs.botToken).sendMessage(
                                    prefs.chatId,
                                    BatteryLogic.alertText(level, d.threshold))
                            }
                            BatteryLogic.Decision.Reset -> {
                                prefs.batteryAlerted20 = false
                                prefs.batteryAlerted10 = false
                            }
                            BatteryLogic.Decision.None -> Unit
                        }
                    }
                }
                sleepQuietly(60_000)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                try { sleepQuietly(60_000) } catch (ie: InterruptedException) { break }
            }
        }
    }

    private fun handleUpdate(api: TelegramApi, prefs: Prefs, update: TelegramApi.Update) {
        // SECURITY: only Joseph's configured chat may control the phone
        // (messages and inline-button callbacks alike).
        if (!PollPolicy.isAuthorized(update.chatId, update.fromId, prefs.chatId)) return

        // Stale queued commands (sent while the bridge was off; Telegram
        // holds updates ~24h) must not execute on resume. Callbacks are
        // exempt: their date is the menu message's, and tapping is live.
        if (update.callbackData == null &&
            PollPolicy.isStale(update.dateSec, System.currentTimeMillis() / 1000)
        ) return

        // Inline-button taps (phone Telegram; Mercury doesn't render
        // them): navigate or run the mapped typed command, editing the
        // menu message in place. Falls back to a fresh message if the
        // edit is rejected. Also sets text-menu state so number replies
        // work afterwards.
        if (update.callbackData != null) {
            if (update.callbackQueryId != null) api.answerCallback(update.callbackQueryId)
            when (val cb = Menu.parseCallback(update.callbackData)) {
                is MenuCallback.Nav -> {
                    setMenu(cb.screen)
                    showMenu(api, prefs, update.messageId, cb.screen, null)
                }
                is MenuCallback.Action -> {
                    val result = handler.execute(CommandParser.parse(cb.commandText))
                    setMenu(cb.screen)
                    showMenu(api, prefs, update.messageId, cb.screen, result)
                }
                null -> {
                    val reply = handler.execute(CommandParser.parse(update.callbackData))
                    if (reply != null) api.sendMessage(prefs.chatId, reply)
                }
            }
            return
        }

        val rawText = update.text ?: return
        val trimmed = rawText.trim()
        // Dictation-tolerant (v1.4.1): "Menu." / "Lights." / "12." all work.
        val word = DictationText.headWord(
            trimmed.substringBefore(' ').substringBefore('\n')
                .removePrefix("/").substringBefore('@')
        )

        val numberText = DictationText.structuredArg(trimmed)
        val number = numberText.toIntOrNull()

        // Follow-up priority (FollowupPriority): pending SMS
        // confirmation outranks a clips pick/clear, which outranks
        // the numbered menu — a bare number or yes/no belongs to
        // exactly one of them. Any other command cancels the
        // pending states first (never act on a stale yes/number).
        val isBareNumber = number != null && numberText.all { it.isDigit() }
        when (FollowupPriority.decide(
            smsActive = handler.hasPendingSms(),
            clipsActive = handler.hasPendingClip(),
            word = word,
            isBareNumber = isBareNumber
        )) {
            FollowupPriority.Target.SMS -> {
                api.sendMessage(prefs.chatId, handler.handleSmsFollowup(trimmed))
                return
            }
            FollowupPriority.Target.CLIPS -> {
                // An SMS confirmation, if one was somehow also open,
                // is cancelled rather than left to catch a later yes.
                handler.cancelPendingSms()
                api.sendMessage(prefs.chatId, handler.handleClipFollowup(trimmed))
                return
            }
            FollowupPriority.Target.MENU -> {
                handler.cancelPendingSms()
                handler.cancelPendingClip()
                handleNumber(api, prefs, number!!)
                return
            }
            FollowupPriority.Target.NONE -> {
                handler.cancelPendingSms()
                handler.cancelPendingClip()
            }
        }

        // Section words jump straight to that menu (also what the
        // setMyCommands taps send: /menu /lights /music /phone).
        val section = when (word) {
            "menu", "gui", "buttons", "panel" -> MenuScreen.MAIN
            "lights", "light", "bulb", "bulbs" ->
                if (trimmed.contains(' ')) null else MenuScreen.LIGHTS
            "music", "controls", "remote" -> MenuScreen.MUSIC
            "phone" -> MenuScreen.PHONE
            "mac" -> if (trimmed.contains(' ')) null else MenuScreen.MAC
            "security", "seccam" ->
                if (trimmed.contains(' ')) null else MenuScreen.CAMERA
            else -> null
        }
        if (section != null) {
            setMenu(section)
            showMenu(api, prefs, 0, section, null)
            return
        }

        // `back` inside a menu goes back (outside a menu it stays the
        // music prev-track command, handled below).
        if (word == "back" && activeMenu() != null) {
            handleNumber(api, prefs, 0)
            return
        }

        // `status` inside a menu: run it, then re-show the current menu.
        val current = activeMenu()
        if (word == "status" && current != null) {
            val result = handler.execute(CommandParser.parse("status"))
            setMenu(current)
            showMenu(api, prefs, 0, current, result)
            return
        }

        // Any other typed command works as before and clears menu state.
        clearMenu()
        val reply = handler.execute(CommandParser.parse(rawText)) ?: return
        when (reply) {
            CommandHandler.MENU_MARKER -> {
                setMenu(MenuScreen.MAIN)
                showMenu(api, prefs, 0, MenuScreen.MAIN, null)
            }
            CommandHandler.CONTROLS_MARKER -> {
                setMenu(MenuScreen.MUSIC)
                showMenu(api, prefs, 0, MenuScreen.MUSIC, null)
            }
            else -> api.sendMessage(prefs.chatId, reply)
        }
    }

    private fun setMenu(screen: MenuScreen) {
        menuScreen = screen
        menuAtMs = System.currentTimeMillis()
    }

    private fun clearMenu() {
        menuScreen = null
        menuAtMs = 0
    }

    /** Active menu screen, or null if none / expired (15 minutes). */
    private fun activeMenu(): MenuScreen? {
        val screen = menuScreen ?: return null
        if (System.currentTimeMillis() - menuAtMs > MENU_TTL_MS) {
            clearMenu()
            return null
        }
        return screen
    }

    private fun handleNumber(api: TelegramApi, prefs: Prefs, number: Int) {
        val screen = activeMenu()
        if (screen == null) {
            api.sendMessage(
                prefs.chatId,
                "No menu open. Send 'menu', then reply with a number."
            )
            return
        }
        when (val choice = Menu.resolveNumber(screen, number)) {
            is MenuChoice.Nav -> {
                setMenu(choice.screen)
                showMenu(api, prefs, 0, choice.screen, null)
            }
            is MenuChoice.Action -> {
                val result = handler.execute(CommandParser.parse(choice.commandText))
                setMenu(choice.screen)
                showMenu(api, prefs, 0, choice.screen, result)
            }
            MenuChoice.Close -> {
                clearMenu()
                api.sendMessage(prefs.chatId, "Menu closed. Send 'menu' anytime.")
            }
            MenuChoice.Invalid -> {
                val max = Menu.numberedEntries(screen).size
                setMenu(screen)
                showMenu(api, prefs, 0, screen, "Pick 0-$max.")
            }
        }
    }

    private fun showMenu(
        api: TelegramApi, prefs: Prefs, editMessageId: Long,
        screen: MenuScreen, resultText: String?
    ) {
        // Numbered text is the watch GUI; inline keyboard rides along
        // for Telegram on the phone.
        val text = if (resultText.isNullOrBlank()) Menu.text(screen)
            else resultText + "\n\n" + Menu.text(screen)
        val keyboard = Menu.buttons(screen)
        val edited = editMessageId != 0L &&
            api.editMessage(prefs.chatId, editMessageId, text, keyboard)
        if (!edited) api.sendMessage(prefs.chatId, text, keyboard)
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

        // Claim the camera type only when CAMERA is actually granted:
        // Android 14 throws SecurityException for FGS type camera
        // without the runtime permission. Grant-after-start is handled
        // because onStartCommand and the beforePhoto hook both re-run
        // this. Never let a type problem kill the bridge: fall back
        // to dataSync-only, then to untyped.
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (Build.VERSION.SDK_INT >= 30 &&
            checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notification, types)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch",
                "typed startForeground failed, falling back", e)
            try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(
                    NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else startForeground(NOTIF_ID, notification)
            } catch (e2: Exception) {
                startForeground(NOTIF_ID, notification)
            }
        }
    }

    companion object {
        /** Actual service state (not the preference) for honest UI. */
        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var lastPollError: String? = null
            private set
        @Volatile var isWakeLockHeld: Boolean = false
            private set

        private const val MENU_TTL_MS = 15 * 60 * 1000L
        private const val CHANNEL_ID = "spark_bridge"
        private const val NOTIF_ID = 1001

        fun start(context: Context, fromWatchdog: Boolean = false) {
            if (!fromWatchdog) {
                // A deliberate start clears any stop-suppression.
                try { Prefs(context).watchdogSuppressUntilMs = 0L }
                catch (e: Exception) { }
            }
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            // Explicit stop (toggle off, pairing): suppress + cancel
            // the watchdog so it never fights Joseph's choice. A
            // later deliberate start clears the suppression.
            try {
                Prefs(context).watchdogSuppressUntilMs =
                    System.currentTimeMillis() +
                        KeepAlivePolicy.STOP_SUPPRESS_MS
            } catch (e: Exception) { }
            BridgeWatchdog.cancel(context)
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
