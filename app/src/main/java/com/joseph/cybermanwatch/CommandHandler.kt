package com.joseph.cybermanwatch

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

class CommandHandler(private val context: Context) {

    private var ringtone: Ringtone? = null
    private var savedAlarmVolume: Int = -1
    private var torchOn = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Set by BridgeService: delivers a photo (Mac screenshot) to the chat. */
    @Volatile var photoSink: ((ByteArray, String) -> Boolean)? = null

    /** Set by BridgeService: refresh FGS type before camera capture. */
    @Volatile var beforePhoto: (() -> Unit)? = null

    /** Executes a command; returns a reply string to send back to Telegram (or null). */
    fun execute(parsed: ParsedCommand): String? {
        return try {
            when (parsed.command) {
                Command.PAUSE -> mediaAction("pause")
                Command.PLAY -> mediaAction("play")
                Command.TOGGLE -> mediaAction("toggle")
                Command.NEXT -> mediaAction("next")
                Command.PREV -> mediaAction("prev")
                Command.VOL_UP -> volume(raise = true)
                Command.VOL_DOWN -> volume(raise = false)
                Command.RING -> ring()
                Command.STOP -> stopRing()
                Command.FLASHLIGHT_ON -> flashlight(true)
                Command.FLASHLIGHT_OFF -> flashlight(false)
                Command.DND_ON -> dnd(true)
                Command.DND_OFF -> dnd(false)
                Command.DISMISS -> dismiss()
                Command.REPLY -> reply(parsed.argument)
                Command.LIGHTS -> AiDotController(context).execute(parsed.argument)
                Command.MAC -> mac(parsed.argument)
                Command.SPARK -> spark(parsed.argument)
                Command.CLIP -> clip(parsed.argument)
                Command.PHOTO -> photo(parsed.argument)
                Command.BATTERY -> battery()
                Command.CONTROLS -> CONTROLS_MARKER
                Command.MENU -> MENU_MARKER
                Command.STATUS -> status()
                Command.HELP -> HELP_TEXT
                Command.UNKNOWN -> "🤔 Unknown command. Send 'help' for the list, " +
                    "or 'spark <message>' to ask Spark."
            }
        } catch (e: Exception) {
            "⚠️ Command failed: ${e.javaClass.simpleName}"
        }
    }

    // --- Media ---

    private fun activeController(): MediaController? {
        return try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE)
                as MediaSessionManager
            val component = ComponentName(context, BridgeNotificationListener::class.java)
            val sessions = msm.getActiveSessions(component)
            sessions.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: sessions.firstOrNull()
        } catch (e: SecurityException) {
            null // notification access not granted yet
        } catch (e: Exception) {
            null
        }
    }

    private fun mediaAction(action: String): String {
        val controller = activeController()
        if (controller != null) {
            val tc = controller.transportControls
            when (action) {
                "pause" -> tc.pause()
                "play" -> tc.play()
                "toggle" -> {
                    val playing = controller.playbackState?.state ==
                        PlaybackState.STATE_PLAYING
                    if (playing) tc.pause() else tc.play()
                }
                "next" -> tc.skipToNext()
                "prev" -> tc.skipToPrevious()
            }
            val title = controller.metadata
                ?.getString(MediaMetadata.METADATA_KEY_TITLE)
            return "🎵 ${action.replaceFirstChar { it.uppercase() }}" +
                if (!title.isNullOrBlank()) " — $title" else ""
        }
        // Fallback: media key events (works for many players).
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val keyCode = when (action) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return "🎵 ${action.replaceFirstChar { it.uppercase() }} (sent media key)"
    }

    private fun volume(raise: Boolean): String {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            0
        )
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (raise) "🔊 Volume $cur/$max" else "🔉 Volume $cur/$max"
    }

    // --- Ring / find phone ---

    private fun ring(): String {
        stopRingInternal()
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        savedAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        try {
            audio.setStreamVolume(
                AudioManager.STREAM_ALARM,
                audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0
            )
        } catch (e: Exception) {
        }
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone = RingtoneManager.getRingtone(context, uri)?.apply {
            audioAttributes = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            play()
        }
        mainHandler.postDelayed({ stopRingInternal() }, 15_000)
        return "🔔 Ringing at max volume for 15s. Send 'stop' to silence."
    }

    private fun stopRing(): String {
        val was = ringtone?.isPlaying == true
        stopRingInternal()
        return if (was) "🔕 Ring stopped." else "🔕 Wasn't ringing."
    }

    private fun stopRingInternal() {
        try {
            ringtone?.stop()
        } catch (e: Exception) {
        }
        ringtone = null
        if (savedAlarmVolume >= 0) {
            try {
                val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audio.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0)
            } catch (e: Exception) {
            }
            savedAlarmVolume = -1
        }
    }

    // --- Flashlight ---

    private fun flashlight(on: Boolean): String {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id)
                .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "🔦 No flashlight found on this phone."
        cm.setTorchMode(cameraId, on)
        torchOn = on
        return if (on) "🔦 Flashlight on." else "🔦 Flashlight off."
    }

    // --- Do Not Disturb ---

    private fun dnd(on: Boolean): String {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            return "🌙 DND control needs permission: open CybermanWatch " +
                "on the phone and tap 'Grant Do Not Disturb access'."
        }
        nm.setInterruptionFilter(
            if (on) NotificationManager.INTERRUPTION_FILTER_NONE
            else NotificationManager.INTERRUPTION_FILTER_ALL
        )
        return if (on) "🌙 Do Not Disturb on." else "☀️ Do Not Disturb off."
    }

    // --- Dismiss / reply ---

    private fun dismiss(): String {
        val listener = BridgeNotificationListener.instance
            ?: return "🧹 Can't dismiss — notification access isn't active. " +
                "Check CybermanWatch settings on the phone."
        listener.dismissAll()
        return "🧹 Notifications cleared."
    }

    /** Stops ring/flashlight side-effects when the service is destroyed. */
    fun shutdown() {
        stopRingInternal()
        if (torchOn) flashlight(false)
    }

    private fun reply(text: String): String {
        if (text.isBlank()) return "✏️ Usage: reply <your message>"
        val target = ReplyStore.last
            ?: return "✏️ No replyable notification yet. Wait for a message " +
                "notification, then try again."
        if (ReplyPolicy.isExpired(target.postedAtMs, System.currentTimeMillis())) {
            ReplyStore.clear()
            return "✏️ That notification is too old to reply to safely. " +
                "Wait for a fresh one, then try again."
        }
        val inputs = target.remoteInputs.filter { it.allowFreeFormInput }
            .toTypedArray()
        if (inputs.isEmpty()) return "✏️ Last notification has no reply field."
        return try {
            val intent = Intent()
            val bundle = Bundle()
            for (input in inputs) {
                bundle.putCharSequence(input.resultKey, text)
            }
            RemoteInput.addResultsToIntent(inputs, intent, bundle)
            target.action.actionIntent.send(context, 0, intent)
            val who = target.title.ifBlank { target.appLabel }
            // send() only proves dispatch to the app, not delivery.
            "✅ Reply sent to $who: \"$text\""
        } catch (e: Exception) {
            "⚠️ Reply failed (${e.javaClass.simpleName}). The notification " +
                "may have expired — wait for a fresh one."
        }
    }

    // --- Mac control (CybermanMac agent, LAN only) ---

    private fun mac(arg: String): String {
        val action = MacCommandParser.parse(arg)
        if (action is MacCommandParser.MacAction.Help) return MacCommandParser.USAGE
        if (action is MacCommandParser.MacAction.Invalid) return action.message
        val prefs = Prefs(context)
        if (!prefs.isMacConfigured())
            return "🖥 Mac isn't set up yet. Open CybermanWatch on your phone, " +
                "scroll to 'Mac control', enter your Mac's IP, port (8765) " +
                "and the CybermanMac pairing token, tap 'Save Mac settings'. " +
                "The agent prints all three when it starts on your Mac."
        return when (val result = MacClient(prefs.macHost, prefs.macPort, prefs.macToken)
            .execute(action)) {
            is MacResult.Text -> result.message
            is MacResult.Photo -> {
                val sink = photoSink
                if (sink != null && sink(result.jpeg, result.caption))
                    "📸 Screenshot sent."
                else "📸 Got the screenshot from your Mac, but sending it " +
                    "to Telegram failed. Try 'mac screenshot' again."
            }
        }
    }

    // --- Spark relay (ntfy.envs.net pipe) ---

    private fun spark(arg: String): String {
        val text = arg.trim()
        if (text.isEmpty())
            return "✨ Ask Spark like this: spark what's on my calendar tomorrow?\n" +
                "First time? Open CybermanWatch on your phone, scroll to " +
                "'Talk to Spark', and give Spark the relay topic shown there."
        val prefs = Prefs(context)
        var topic = prefs.relayTopic
        if (!RelayTopic.isValid(topic)) {
            topic = RelayTopic.generate()
            try {
                prefs.relayTopic = topic
            } catch (e: Exception) {
                return "✨ Couldn't save a relay topic (${e.javaClass.simpleName}). " +
                    "Open CybermanWatch on your phone and set it up under 'Talk to Spark'."
            }
        }
        return if (RelayClient(topic).sendToSpark(text))
            "✨ Sent to Spark — the reply will buzz here (can take a minute)."
        else
            "✨ Couldn't reach the relay (ntfy.envs.net). Check the phone's " +
                "internet and try again."
    }

    // --- v1.6: clipboard / camera / battery ---

    private fun clip(text: String): String {
        if (text.isBlank())
            return "📋 Usage: clip <text> puts text on your phone clipboard.\n" +
                "'mac clipboard' reads your Mac clipboard; " +
                "'mac clip <text>' sets it."
        return if (PhoneClipboard.set(context, text))
            "📋 On your phone clipboard (${text.length} chars). Paste away."
        else "📋 Couldn't set the phone clipboard. Try again with the phone unlocked."
    }

    private fun photo(arg: String): String {
        val front = arg in setOf("front", "selfie", "face")
        if (arg.isNotEmpty() && !front && arg !in setOf("back", "rear"))
            return "📷 Usage: photo (back camera) or photo front."
        if (!CameraCapture.hasPermission(context))
            return "📷 Camera permission not granted yet. Open CybermanWatch " +
                "on your phone, Step 3 — Permissions, tap 'Grant camera " +
                "access', allow it, then send 'photo' again."
        try { beforePhoto?.invoke() } catch (e: Exception) { }
        val jpeg = try {
            CameraCapture.capture(context, front)
        } catch (e: SecurityException) {
            return "📷 Camera permission was denied. Grant it in " +
                "CybermanWatch Step 3 — Permissions, then try again."
        } catch (e: Exception) {
            return "📷 Photo failed (${e.message ?: e.javaClass.simpleName}). " +
                "Is another app using the camera?"
        }
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
            .format(java.util.Date())
        val caption = "📷 Phone camera (${if (front) "front" else "back"}) — $time"
        val sink = photoSink
        return if (sink != null && sink(jpeg, caption)) "📷 Photo sent."
        else "📷 Took the photo but sending it to Telegram failed. Try 'photo' again."
    }

    private fun battery(): String {
        val phone = PhoneBattery.read(context)
        val prefs = Prefs(context)
        val macText = if (prefs.isMacConfigured())
            MacClient(prefs.macHost, prefs.macPort, prefs.macToken)
                .macBatteryText()
        else null
        return BatteryLogic.format(
            phone.levelPct, phone.charging, macText, prefs.isMacConfigured())
    }

    private fun status(): String {
        val controller = activeController()
        val nowPlaying = controller?.metadata
            ?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val listenerOk = BridgeNotificationListener.instance != null
        return buildString {
            append("✅ CybermanWatch is running.\n")
            BridgeService.lastPollError?.let { append("Telegram: ").append(it).append("\n") }
            append("Notification access: ").append(if (listenerOk) "on" else "OFF").append("\n")
            val batt = PhoneBattery.read(context)
            append("Phone battery: ").append(
                batt.levelPct?.let { "$it%" + if (batt.charging) " (charging)" else "" }
                    ?: "unknown"
            ).append("\n")
            append("Camera: ").append(
                if (CameraCapture.hasPermission(context)) "granted (send 'photo')"
                else "not granted (Step 3 in the app)"
            ).append("\n")
            append("Flashlight: ").append(if (torchOn) "on" else "off").append("\n")
            val prefs = Prefs(context)
            append("AiDot lights: ").append(
                if (prefs.aidotEmail.isNotBlank() && prefs.aidotPassword.isNotBlank())
                    "set up (send 'lights status')"
                else "not set up"
            ).append("\n")
            append("Mac control: ").append(
                if (prefs.isMacConfigured()) "set up (${prefs.macHost}:${prefs.macPort})"
                else "not set up"
            ).append("\n")
            append("Spark relay: ").append(
                if (RelayTopic.isValid(prefs.relayTopic)) "ready (spark <message>)"
                else "not set up"
            ).append("\n")
            LightScheduler.timerStatus(context)?.let { append(it).append("\n") }
            if (!nowPlaying.isNullOrBlank()) append("Now playing: ").append(nowPlaying)
            else append("Nothing playing.")
        }
    }

    companion object {
        const val CONTROLS_MARKER = "__CONTROLS__"
        const val MENU_MARKER = "__MENU__"
        const val HELP_TEXT = """⌚ CybermanWatch commands:
menu — numbered menu (reply with a number)
pause / play / toggle
skip / back
vol+ / vol-
controls — music menu
reply <text> — reply to last message
dismiss — clear notifications
ring / stop — find phone
flashlight on/off
dnd on/off
lights on/off — AiDot bulbs
lights 50 — brightness %
lights red/blue/… — color
lights warm/cool — white temp
lights status
lights movie/sunrise/party/night/focus — scenes
lights off in 30 — timer (lights timer cancel)
mac status/lock/sleep/wake/screenshot
mac say <text> / mac open <app or url>
mac clipboard — read Mac clipboard
mac clip <text> — set Mac clipboard
clip <text> — set phone clipboard
photo / photo front — phone camera to watch
battery — phone + Mac battery
spark <message> — ask Spark from your wrist
status
help"""
    }
}
