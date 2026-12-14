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
                Command.CONTROLS -> CONTROLS_MARKER
                Command.MENU -> MENU_MARKER
                Command.STATUS -> status()
                Command.HELP -> HELP_TEXT
                Command.UNKNOWN -> "🤔 Unknown command. Send 'help' for the list."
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

    private fun status(): String {
        val controller = activeController()
        val nowPlaying = controller?.metadata
            ?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val listenerOk = BridgeNotificationListener.instance != null
        return buildString {
            append("✅ CybermanWatch is running.\n")
            BridgeService.lastPollError?.let { append("Telegram: ").append(it).append("\n") }
            append("Notification access: ").append(if (listenerOk) "on" else "OFF").append("\n")
            append("Flashlight: ").append(if (torchOn) "on" else "off").append("\n")
            val prefs = Prefs(context)
            append("AiDot lights: ").append(
                if (prefs.aidotEmail.isNotBlank() && prefs.aidotPassword.isNotBlank())
                    "set up (send 'lights status')"
                else "not set up"
            ).append("\n")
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
status
help"""
    }
}
