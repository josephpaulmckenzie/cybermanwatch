package com.joseph.cybermanwatch

import android.content.ActivityNotFoundException
import android.app.Notification
import android.app.SearchManager
import android.provider.MediaStore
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
                Command.PLAY_SEARCH -> playFromSearch(parsed.argument)
                Command.TOGGLE -> mediaAction("toggle")
                Command.NEXT -> mediaAction("next")
                Command.PREV -> mediaAction("prev")
                Command.REPLAY -> replay()
                Command.VOL_SET -> setVolumePercent(
                    parsed.argument.toIntOrNull() ?: -1)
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
                Command.CLIPS -> clips(parsed.argument)
                Command.PHOTO -> photo(parsed.argument)
                Command.BATTERY -> battery()
                Command.TEXT -> text(parsed.argument)
                Command.TEXTS -> texts(parsed.argument)
                Command.SERVER -> server(parsed.argument)
                Command.SECURITY -> security(parsed.argument)
                Command.VIDEO -> video(parsed.argument)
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

    private fun activeSessions(): List<MediaController> {
        return try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE)
                as MediaSessionManager
            val component = ComponentName(context, BridgeNotificationListener::class.java)
            msm.getActiveSessions(component)
        } catch (e: SecurityException) {
            emptyList() // notification access not granted yet
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun activeController(): MediaController? {
        val sessions = activeSessions()
        return sessions.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: sessions.firstOrNull()
    }

    /**
     * Play-by-artist (v1.7.1): "play Bob Dylan" from the wrist.
     * Order: (1) an active media session that declares
     * ACTION_PLAY_FROM_SEARCH — Pandora's first — via
     * transportControls.playFromSearch (no activity launch, so no
     * background-launch restrictions); (2) the classic
     * MEDIA_PLAY_FROM_SEARCH intent targeted at Pandora if installed
     * (Pandora has supported this intent since the 2010 Voice Actions
     * launch; whether the current build still honors it is a
     * device-test question); (3) the same intent untargeted for the
     * default music app. Replies say "asked", never claim it played.
     */
    private fun playFromSearch(query: String): String {
        val extras = Bundle().apply {
            putString(
                MediaStore.EXTRA_MEDIA_FOCUS,
                MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
            )
            putString(MediaStore.EXTRA_MEDIA_ARTIST, query)
        }
        val sessions = activeSessions()
        val ordered = sessions.sortedByDescending {
            it.packageName == PANDORA_PACKAGE
        }
        for (controller in ordered) {
            val actions = controller.playbackState?.actions ?: 0L
            if (actions and PlaybackState.ACTION_PLAY_FROM_SEARCH != 0L) {
                controller.transportControls.playFromSearch(query, extras)
                val app = if (controller.packageName == PANDORA_PACKAGE)
                    "Pandora" else "your music app"
                return "▶ Asked $app to play $query — give it a few seconds."
            }
        }
        fun searchIntent(): Intent =
            Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(SearchManager.QUERY, query)
                putExtra(
                    MediaStore.EXTRA_MEDIA_FOCUS,
                    MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
                )
                putExtra(MediaStore.EXTRA_MEDIA_ARTIST, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        // Targeted at Pandora when installed (manifest <queries>
        // declares the package + intent for Android 11+ visibility).
        val pandoraIntent = searchIntent().setPackage(PANDORA_PACKAGE)
        if (context.packageManager.resolveActivity(pandoraIntent, 0) != null) {
            return try {
                context.startActivity(pandoraIntent)
                "▶ Asked Pandora to play $query — give it a few seconds."
            } catch (e: ActivityNotFoundException) {
                playFromSearchFallback(query, searchIntent())
            } catch (e: SecurityException) {
                playFromSearchFallback(query, searchIntent())
            }
        }
        return playFromSearchFallback(query, searchIntent())
    }

    private fun playFromSearchFallback(query: String, intent: Intent): String {
        if (context.packageManager.resolveActivity(intent, 0) == null) {
            return "⚠️ No music app on the phone accepts play-by-artist " +
                "(Pandora not found). Open Pandora on the phone once, " +
                "then 'play' resumes it and 'pause my music' works."
        }
        return try {
            context.startActivity(intent)
            "▶ Asked your music app to play $query " +
                "(Pandora not found — used the default handler)."
        } catch (e: ActivityNotFoundException) {
            "⚠️ Couldn't hand '$query' to a music app. Open Pandora " +
                "on the phone once, then try again."
        } catch (e: SecurityException) {
            "⚠️ Couldn't hand '$query' to a music app. Open Pandora " +
                "on the phone once, then try again."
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
        val keyCode = when (action) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        sendMediaKey(keyCode)
        return "🎵 ${action.replaceFirstChar { it.uppercase() }} (sent media key)"
    }

    private fun sendMediaKey(keyCode: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE)
            as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    // --- Website video (v2.1.9): browser session on the phone ---

    /** Browser/YouTube media session, playing one first. */
    private fun browserController(
        sessions: List<MediaController> = activeSessions()
    ): MediaController? {
        val idx = VideoSessionPick.browserIndex(
            sessions.map { it.packageName },
            sessions.map {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            })
        return idx?.let { sessions[it] }
    }

    private fun videoTitle(controller: MediaController): String? =
        controller.metadata
            ?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: controller.metadata
                ?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?.takeIf { it.isNotBlank() }

    /**
     * `video play|pause|toggle|volume up|volume down|status`:
     * exact transport control on the browser session when one
     * exists (never hijacks Pandora for a website video), phone
     * media volume for volume actions, and an honest media-key
     * fallback note when no browser session is found.
     */
    private fun video(arg: String): String {
        val parsed = when (val v = VideoCommandParse.parse(arg)) {
            is VideoCommandParse.Parsed.Invalid -> return v.message
            is VideoCommandParse.Parsed.Action -> v
        }
        val controller = browserController()
        val label = controller?.let {
            BrowserVideoApps.labelFor(it.packageName) ?: "Browser"
        }
        val title = controller?.let { videoTitle(it) }
        val where = if (controller != null)
            " — $label" + (title?.let { " · $it" } ?: "") else ""
        return when (parsed.action) {
            VideoAction.STATUS -> if (controller != null) {
                val playing = controller.playbackState?.state ==
                    PlaybackState.STATE_PLAYING
                "📺 $label" + (title?.let { " · $it" } ?: "") +
                    " (${if (playing) "playing" else "paused"}).\n" +
                    "video play / pause / volume up / volume down; " +
                    "mac video pause for your Mac."
            } else "📺 No browser video session on the phone — " +
                "open a video in Chrome first, then 'video pause' " +
                "controls it.\n" +
                "video play / pause / volume up / volume down; " +
                "mac video pause for your Mac."
            VideoAction.PLAY, VideoAction.PAUSE, VideoAction.TOGGLE -> {
                val verb = when (parsed.action) {
                    VideoAction.PLAY -> "Play"
                    VideoAction.PAUSE -> "Pause"
                    else -> "Play/pause"
                }
                if (controller != null) {
                    val tc = controller.transportControls
                    when (parsed.action) {
                        VideoAction.PLAY -> tc.play()
                        VideoAction.PAUSE -> tc.pause()
                        else -> if (controller.playbackState?.state ==
                            PlaybackState.STATE_PLAYING) tc.pause()
                        else tc.play()
                    }
                    "📺 $verb$where"
                } else {
                    sendMediaKey(when (parsed.action) {
                        VideoAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
                        VideoAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
                        else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    })
                    "📺 $verb: no browser video session — sent " +
                        "media key instead. Open a video in Chrome " +
                        "first for exact control."
                }
            }
            VideoAction.VOLUME_UP -> volume(raise = true)
                .replaceFirst("🔊", "📺") + where +
                if (controller == null)
                    " (phone media volume; no browser video session)"
                else ""
            VideoAction.VOLUME_DOWN -> volume(raise = false)
                .replaceFirst("🔉", "📺") + where +
                if (controller == null)
                    " (phone media volume; no browser video session)"
                else ""
            VideoAction.SET_VOLUME -> setVolumePercent(parsed.level ?: -1)
                .replaceFirst("🔊", "📺") + where +
                if (controller == null)
                    " (phone media volume; no browser video session)"
                else ""
        }
    }


    /**
     * Replay the current song from the start (Pandora allows it):
     * seekTo(0) when the session supports ACTION_SEEK_TO, else
     * skipToPrevious, else the media-previous key.
     */
    private fun replay(): String {
        val controller = activeController()
        if (controller != null) {
            val actions = controller.playbackState?.actions ?: 0L
            val title = controller.metadata
                ?.getString(MediaMetadata.METADATA_KEY_TITLE)
            val suffix = if (!title.isNullOrBlank()) " — $title" else ""
            return if (actions and PlaybackState.ACTION_SEEK_TO != 0L) {
                controller.transportControls.seekTo(0)
                "🔁 Replaying from the start$suffix"
            } else {
                controller.transportControls.skipToPrevious()
                "🔁 Back to start (previous)$suffix"
            }
        }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        audio.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        return "🔁 Replay (sent media key)"
    }

    fun setVolumePercent(percent: Int): String {
        if (percent !in 0..100) return "🔊 Volume must be 0-100."
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = (percent * max + 50) / 100
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        return "🔊 Volume $cur/$max"
    }

    /**
     * Now-playing snapshot for Command Center's music player.
     * Album art only when the session provides a bitmap and the
     * downscaled JPEG stays small; otherwise artOmitted explains.
     */
    fun nowPlayingMap(includeArt: Boolean): Map<String, Any?> {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val volCur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val volMax = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val out = LinkedHashMap<String, Any?>()
        out["volume"] = volCur
        out["volumeMax"] = volMax
        out["volumePercent"] = if (volMax > 0) volCur * 100 / volMax else 0
        val sessions = activeSessions()
        // Website-video fields (v2.1.9): the browser/YouTube
        // session, independent of which session is "now playing".
        val browser = browserController(sessions)
        out["hasVideoSession"] = browser != null
        out["videoApp"] = browser?.let {
            BrowserVideoApps.labelFor(it.packageName)
        }
        out["videoPackage"] = browser?.packageName
        out["videoTitle"] = browser?.let { videoTitle(it) }
        out["videoPlaying"] = browser?.playbackState?.state ==
            PlaybackState.STATE_PLAYING
        val controller = sessions.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: sessions.firstOrNull()
        if (controller == null) {
            out["playing"] = false
            out["hasSession"] = false
            return out
        }
        val md = controller.metadata
        val state = controller.playbackState
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val duration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: -1L
        val position = NowPlayingLogic.estimatePositionMs(
            positionMs = state?.position ?: -1L,
            lastUpdateElapsedMs = state?.lastPositionUpdateTime ?: 0L,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
            speed = state?.playbackSpeed ?: 1f,
            playing = playing,
            durationMs = duration
        )
        out["hasSession"] = true
        out["playing"] = playing
        out["state"] = state?.state ?: PlaybackState.STATE_NONE
        out["app"] = controller.packageName
        out["title"] = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        out["artist"] = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        out["album"] = md?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        out["positionMs"] = if (position >= 0) position else null
        out["durationMs"] = if (duration > 0) duration else null
        out["canSeek"] =
            (state?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO != 0L
        if (includeArt) {
            val art = albumArtBase64(md)
            if (art != null) out["artBase64"] = art
            else out["artOmitted"] = true
        }
        return out
    }

    private fun albumArtBase64(md: MediaMetadata?): String? {
        if (md == null) return null
        val bitmap = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: return null
        return try {
            val maxPx = NowPlayingLogic.ART_MAX_PX
            val scaled = if (bitmap.width > maxPx || bitmap.height > maxPx) {
                val ratio = minOf(
                    maxPx.toFloat() / bitmap.width,
                    maxPx.toFloat() / bitmap.height)
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    maxOf(1, (bitmap.width * ratio).toInt()),
                    maxOf(1, (bitmap.height * ratio).toInt()),
                    true)
            } else bitmap
            val baos = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
            val b64 = android.util.Base64.encodeToString(
                baos.toByteArray(), android.util.Base64.NO_WRAP)
            if (NowPlayingLogic.includeArt(b64.length)) b64 else null
        } catch (e: Exception) {
            null
        }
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
        var action = MacCommandParser.parse(arg)
        // Clipboard Time Machine: 'mac clip restore <n>' resolves the
        // saved entry here (history is phone-side), then sets it.
        if (action is MacCommandParser.MacAction.ClipboardRestore) {
            val entry = ClipHistoryLogic.entryAt(
                ClipHistoryStore.load(context), action.number)
                ?: return "🕰 No saved clip ${action.number}. " +
                    "Send 'clips' to see what's saved."
            action = MacCommandParser.MacAction.ClipboardSet(entry.text)
        }
        if (action is MacCommandParser.MacAction.Help) return MacCommandParser.USAGE
        if (action is MacCommandParser.MacAction.Invalid) return action.message
        val prefs = Prefs(context)
        if (!prefs.isMacConfigured())
            return "🖥 Mac isn't set up yet. Open CybermanWatch on your phone, " +
                "scroll to 'Mac control', enter your Mac's IP, port (8765) " +
                "and the CybermanMac pairing token, tap 'Save Mac settings'. " +
                "The agent prints all three when it starts on your Mac."
        // Mac website video (v2.1.9) goes to Command Center's LAN
        // endpoint on :8772, not the CybermanMac agent (its media
        // route only knows Spotify/Music).
        if (action is MacCommandParser.MacAction.Video) {
            val resp = if (action.action == VideoAction.STATUS)
                MacCameraLanClient.videoMacStatus(
                    prefs.macHost, prefs.macToken, prefs.macTlsFingerprint)
            else MacCameraLanClient.videoMac(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint,
                action.action.wire, action.level)
            return if (action.action == VideoAction.STATUS)
                VideoText.macStatusReply(resp)
            else VideoText.macReply(resp)
        }
        return when (val result = MacClient(
            prefs.macHost, prefs.macPort, prefs.macToken,
            prefs.macAgentTlsFingerprint,
            onClipboard = { text ->
                ClipHistoryStore.record(context, text, ClipSource.MAC)
            }
        ).execute(action)) {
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
                "'mac clip <text>' sets it.\n" +
                "'clips' shows your clipboard history."
        // 'clipboard history' / 'clip history' mean the Time Machine,
        // not putting the word "history" on the clipboard.
        if (DictationText.structuredArg(text) == "history") return clips("")
        when (val n = ClipCommandParse.parseRestore(text)) {
            null -> Unit
            -1 -> return ClipCommandParse.USAGE
            else -> return restoreClipToPhone(n)
        }
        return if (PhoneClipboard.set(context, text)) {
            ClipHistoryStore.record(context, text, ClipSource.PHONE)
            "📋 On your phone clipboard (${text.length} chars). Paste away."
        } else "📋 Couldn't set the phone clipboard. Try again with the phone unlocked."
    }

    // --- v1.8: Clipboard Time Machine ---

    private val clipSession = ClipPickSession()

    fun hasPendingClip(): Boolean =
        clipSession.isActive(System.currentTimeMillis())

    fun cancelPendingClip() = clipSession.cancel()

    /**
     * Follow-up replies while clips state is open: a shown number
     * restores that entry to the phone clipboard; yes/no answers a
     * pending 'clips clear'. Priority vs SMS/menu lives in
     * FollowupPriority (SMS > clips > menu), enforced by BridgeService.
     */
    fun handleClipFollowup(raw: String): String {
        val now = System.currentTimeMillis()
        val word = DictationText.headWord(raw.trim())
        val number = DictationText.structuredArg(raw).toIntOrNull()
        return when {
            clipSession.isConfirmClear(now) -> when (word) {
                "yes", "y", "yeah", "yep", "send" -> {
                    clipSession.confirmClear(now)
                    ClipHistoryStore.clear(context)
                    "🕰 Clipboard history wiped."
                }
                "no", "cancel" -> {
                    clipSession.cancel()
                    "🕰 Kept. History not cleared."
                }
                else -> "🕰 Reply yes to wipe clipboard history, no to keep it."
            }
            word in setOf("no", "cancel") -> {
                clipSession.cancel()
                "🕰 Okay, nothing restored."
            }
            number != null -> {
                val picked = clipSession.choose(number, now)
                    ?: return "🕰 Pick a number from the list, or reply no."
                restoreClipToPhone(picked)
            }
            else -> "🕰 Reply with a number from the list, or no."
        }
    }

    private fun restoreClipToPhone(number: Int): String {
        val entry = ClipHistoryLogic.entryAt(
            ClipHistoryStore.load(context), number)
            ?: return "🕰 No saved clip $number. Send 'clips' to see what's saved."
        return if (PhoneClipboard.set(context, entry.text)) {
            // Restoring counts as touching the clip: it moves to the
            // top of history (consecutive-duplicate collapse keeps
            // restoring #1 a no-op for list size).
            ClipHistoryStore.record(context, entry.text, ClipSource.PHONE)
            "🕰 Clip $number on your phone clipboard " +
                "(${entry.text.length} chars): " +
                ClipHistoryLogic.preview(entry.text)
        } else "📋 Couldn't set the phone clipboard. Try again with the phone unlocked."
    }

    private fun clips(arg: String): String {
        val now = System.currentTimeMillis()
        return when (val parsed = ClipCommandParse.parseClips(arg)) {
            is ClipCommandParse.Clips.ClearRequest -> {
                val count = ClipHistoryStore.load(context).size
                if (count == 0) "🕰 Clipboard history is already empty."
                else {
                    clipSession.offerClear(now)
                    "🕰 Wipe all $count saved clips? Reply yes / no."
                }
            }
            is ClipCommandParse.Clips.ClearConfirmed -> {
                clipSession.cancel()
                ClipHistoryStore.clear(context)
                "🕰 Clipboard history wiped."
            }
            is ClipCommandParse.Clips.List -> {
                val results = ClipHistoryLogic.search(
                    ClipHistoryStore.load(context), "")
                clipSession.offerPick(results.map { it.first }, now)
                ClipHistoryLogic.formatList(results, now)
            }
            is ClipCommandParse.Clips.Search -> {
                val results = ClipHistoryLogic.search(
                    ClipHistoryStore.load(context), parsed.query)
                clipSession.offerPick(results.map { it.first }, now)
                ClipHistoryLogic.formatList(results, now, parsed.query)
            }
        }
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
        // Security camera holds the camera while armed/live: snap
        // from its session instead of fighting it for the device.
        val jpeg = if (SecurityCamera.isSessionRunning()) {
            SecurityCamera.snapshotJpeg() ?: SecurityCamera.frameJpeg()
                ?: return "📷 Security camera is running but gave no " +
                    "frame yet — try 'photo' again in a few seconds."
        } else try {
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

    /**
     * Raw JPEG capture for the Command Center phone API (v1.9).
     * Throws IllegalStateException with a plain-language message when
     * permission is missing or capture fails. Blocking; background
     * thread only (the API server thread).
     */
    fun capturePhotoBytes(front: Boolean): ByteArray {
        if (!CameraCapture.hasPermission(context)) {
            throw IllegalStateException(
                "camera permission not granted yet — open CybermanWatch " +
                    "on the phone, Step 3 — Permissions, Grant camera access")
        }
        try { beforePhoto?.invoke() } catch (e: Exception) { }
        if (SecurityCamera.isSessionRunning()) {
            return SecurityCamera.snapshotJpeg() ?: SecurityCamera.frameJpeg()
                ?: throw IllegalStateException(
                    "security camera is running but gave no frame yet")
        }
        return try {
            CameraCapture.capture(context, front)
        } catch (e: SecurityException) {
            throw IllegalStateException(
                "camera permission was denied — grant it in " +
                    "CybermanWatch Step 3 — Permissions")
        } catch (e: Exception) {
            throw IllegalStateException(
                "photo failed (${e.message ?: e.javaClass.simpleName}); " +
                    "is another app using the camera?")
        }
    }

    /** Current track title for the phone API, or null. */
    fun nowPlayingTitle(): String? =
        activeController()?.metadata
            ?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.takeIf { it.isNotBlank() }

    // --- v1.9: CybermanServer (jailbroken iPhone 7) from the wrist ---

    private fun server(arg: String): String {
        val prefs = Prefs(context)
        val client = CybermanServerClient(prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
        return when (val parsed = ServerCommandParse.parse(arg)) {
            ServerCommandParse.Parsed.Status -> client.statusText()
            ServerCommandParse.Parsed.Files -> client.filesText()
            ServerCommandParse.Parsed.Help -> ServerCommandParse.USAGE
            is ServerCommandParse.Parsed.Invalid -> parsed.message
        }
    }

    // --- v2.0: security camera (motion alerts + live view) ---

    private fun security(arg: String): String {
        return when (val parsed = CameraCommandParse.parse(arg)) {
            is CameraCommandParse.Parsed.Arm -> {
                try { beforePhoto?.invoke() } catch (e: Exception) { }
                val err = SecurityCamera.arm(context, parsed.front)
                if (err != null) "📹 Couldn't arm: $err"
                else "📹 Security camera ARMED (${if (parsed.front) "front" else "back"} " +
                    "camera). Motion will buzz your watch with a snapshot " +
                    "(max 1 alert/min) and save to CybermanServer. " +
                    "Keep the phone plugged in. 'camera off' disarms."
            }
            CameraCommandParse.Parsed.Disarm -> {
                val note = SecurityCamera.disarm(context)
                if (note == null) "📹 Security camera disarmed."
                else "📹 Security camera is off (it $note)."
            }
            CameraCommandParse.Parsed.Status ->
                SecurityCamera.status().format()
            CameraCommandParse.Parsed.Help -> CameraCommandParse.USAGE
            is CameraCommandParse.Parsed.Invalid -> parsed.message
        }
    }

    private fun battery(): String {
        val phone = PhoneBattery.read(context)
        val prefs = Prefs(context)
        val macText = if (prefs.isMacConfigured())
            MacClient(prefs.macHost, prefs.macPort, prefs.macToken,
                prefs.macAgentTlsFingerprint)
                .macBatteryText()
        else null
        return BatteryLogic.format(
            phone.levelPct, phone.charging, macText, prefs.isMacConfigured())
    }


    // --- v1.7: SMS texts ---

    private val smsSession = SmsSession()

    fun hasPendingSms(): Boolean =
        smsSession.isActive(System.currentTimeMillis())

    fun cancelPendingSms() = smsSession.cancel()

    /**
     * Follow-up replies while a text is pending: a number picks from
     * the disambiguation list, yes sends, no cancels. Nothing sends
     * without the yes.
     */
    fun handleSmsFollowup(raw: String): String {
        val now = System.currentTimeMillis()
        val word = DictationText.headWord(raw.trim())
        val number = DictationText.structuredArg(raw).toIntOrNull()
        return when {
            word in setOf("no", "cancel", "stop") -> {
                smsSession.cancel()
                "📱 Text cancelled. Nothing sent."
            }
            word in setOf("yes", "y", "send", "yeah", "yep") -> {
                val confirmed = smsSession.confirmYes(now)
                    ?: return "📱 Nothing waiting to send (it may have expired). " +
                        "Send 'text <name> <message>' again."
                sendSms(confirmed.first, confirmed.second)
            }
            number != null -> {
                val picked = smsSession.choose(number, now)
                    ?: return "📱 Pick a number from the list, or reply no to cancel."
                SmsText.confirmPrompt(picked, smsSession.pendingMessage().orEmpty())
            }
            else -> "📱 Reply yes to send, no to cancel."
        }
    }

    private fun sendSms(candidate: SmsCandidate, message: String): String {
        if (!SmsStore.canSend(context))
            return "📱 SMS permission not granted yet. " + SmsStore.permissionHint()
        return try {
            val parts = SmsStore.send(context, candidate, message)
            "📱 Sending to ${candidate.name} (${candidate.masked})" +
                (if (parts > 1) " in $parts parts" else "") +
                "… I'll confirm here when it goes out."
        } catch (e: SecurityException) {
            "📱 SMS permission was denied. " + SmsStore.permissionHint()
        } catch (e: Exception) {
            "⚠️ Text failed to queue (${e.javaClass.simpleName}). " +
                "Check the phone has signal and try again."
        }
    }

    private fun text(arg: String): String {
        val trimmed = arg.trim()
        if (trimmed.isEmpty()) return SmsCommandParse.USAGE
        // text reply <message>: answer the most recent SMS sender.
        val first = trimmed.substringBefore(' ')
        if (DictationText.headWord(first) == "reply") {
            val message = DictationText.freeText(trimmed.removePrefix(first))
            if (message.isEmpty())
                return "📱 Usage: text reply <message> answers the last person who texted you."
            if (!SmsStore.canRead(context) || !SmsStore.canSend(context))
                return "📱 SMS permission not granted yet. " + SmsStore.permissionHint()
            val sender = SmsStore.mostRecentSender(context)
                ?: return "📱 No recent text to reply to."
            smsSession.offerConfirm(sender, message, System.currentTimeMillis())
            return SmsText.confirmPrompt(sender, message)
        }
        if (!SmsStore.canSend(context))
            return "📱 SMS permission not granted yet. " + SmsStore.permissionHint()
        val contacts = SmsStore.contacts(context)
        return when (val parsed = SmsCommandParse.parse(trimmed, contacts)) {
            is SmsCommandParse.Parsed.Error -> {
                if (contacts.isEmpty() && !SmsStore.canContacts(context) &&
                    !trimmed.first().isDigit() && !trimmed.startsWith("+"))
                    parsed.message + "\n(Contacts access isn't granted, so " +
                        "names can't be looked up — numbers still work. " +
                        SmsStore.permissionHint() + ")"
                else parsed.message
            }
            is SmsCommandParse.Parsed.Choice -> {
                smsSession.offerChoice(
                    parsed.candidates, parsed.message, System.currentTimeMillis())
                SmsText.choicePrompt(parsed.candidates)
            }
            is SmsCommandParse.Parsed.Target -> {
                smsSession.offerConfirm(
                    parsed.candidate, parsed.message, System.currentTimeMillis())
                SmsText.confirmPrompt(parsed.candidate, parsed.message)
            }
        }
    }

    private fun texts(arg: String): String {
        if (!SmsStore.canRead(context))
            return "📱 SMS permission not granted yet. " + SmsStore.permissionHint()
        val name = arg.trim().trim(',', '.', '!', '?')
        if (name.isEmpty()) return SmsFormat.inbox(SmsStore.latestInbox(context))
        // Thread with a contact (or a raw number).
        val contacts = SmsStore.contacts(context)
        val candidate = if (name.first().isDigit() || name.startsWith("+")) {
            val number = name.filter { it.isDigit() || it == '+' }
            contacts.firstOrNull { SmsText.sameNumber(it.number, number) }
                ?: SmsCandidate(SmsText.mask(number), number)
        } else when (val r = ContactMatcher.resolve(contacts, name)) {
            is ContactMatcher.Resolution.One -> r.candidate
            is ContactMatcher.Resolution.Ambiguous ->
                return "📱 More than one match for \"$name\": " +
                    r.candidates.joinToString(", ") { it.name + " (" + it.masked + ")" } +
                    ". Send 'texts <full name>'."
            ContactMatcher.Resolution.None ->
                return "📱 No contact matching \"$name\". " +
                    "Try 'texts' for the latest, or 'texts <number>'."
        }
        return SmsFormat.thread(candidate.name, SmsStore.thread(context, candidate))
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
            append(KeepAlivePolicy.statusLine(
                BridgeService.isWakeLockHeld,
                BridgeWatchdog.batteryExempt(context),
                Prefs(context).lastRestartReason,
                Prefs(context).lastRestartAtMs,
                System.currentTimeMillis())).append("\n")
            val diagPrefs = Prefs(context)
            append(KeepAlivePolicy.diagnosticsLine(
                BridgeWatchdog.exactAlarmGranted(context),
                diagPrefs.lastAliveMs, diagPrefs.lastGapMs,
                diagPrefs.lastGapAtMs, diagPrefs.lastExitSummary,
                System.currentTimeMillis())).append("\n")
            val batt = PhoneBattery.read(context)
            append("Phone battery: ").append(
                batt.levelPct?.let { "$it%" + if (batt.charging) " (charging)" else "" }
                    ?: "unknown"
            ).append("\n")
            append("Camera: ").append(
                if (CameraCapture.hasPermission(context)) "granted (send 'photo')"
                else "not granted (Step 3 in the app)"
            ).append("\n")
            append("Texts: ").append(
                if (SmsStore.canSend(context) && SmsStore.canRead(context))
                    "ready (send 'texts' or 'text Mom hi')"
                else "not granted (Step 3 in the app)"
            ).append("\n")
            append("Clipboard history: ").append(
                ClipHistoryStore.load(context).size
            ).append(" saved (send 'clips')\n")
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
            append("Command Center API: ")
                .append(PhoneApi.statusText(context)).append("\n")
            append("CybermanServer: ").append(prefs.serverHost)
                .append(":").append(prefs.serverPort)
                .append(" (send 'server status')\n")
            val cam = SecurityCamera.status()
            append("Security camera: ").append(
                when {
                    cam.armed -> "ARMED (${if (cam.armedFront) "front" else "rear"}" +
                        (if (cam.motionPaused) ", motion paused — live view " +
                            "on ${if (cam.liveFront) "front" else "rear"}" else "") +
                        ", ${cam.alertCount} alerts; 'camera off' disarms)"
                    cam.live -> "live view only (${if (cam.liveFront) "front" else "rear"})"
                    else -> "off ('camera arm' to start)"
                }
            ).append("\n")
            LightScheduler.timerStatus(context)?.let { append(it).append("\n") }
            if (!nowPlaying.isNullOrBlank()) append("Now playing: ").append(nowPlaying)
            else append("Nothing playing.")
        }
    }

    companion object {
        const val PANDORA_PACKAGE = "com.pandora.android"
        const val CONTROLS_MARKER = "__CONTROLS__"
        const val MENU_MARKER = "__MENU__"
        const val HELP_TEXT = """⌚ CybermanWatch commands:
menu — numbered menu (reply with a number)
pause / play / toggle (pause my music works too)
play Bob Dylan — start that artist (Pandora)
skip / back
vol+ / vol- (volume up / turn it down too)
controls — music menu
video play / video pause / video toggle — website video on phone
video volume up/down / video status
mac video play/pause/toggle — website video on Mac
mac video volume up/down / mac video status (Command Center running)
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
lights on at 1:00 pm / off at 10:30pm — clock timer
mac status/lock/sleep/wake/screenshot
mac say <text> / mac open <app or url>
mac clipboard — read Mac clipboard
mac clip <text> — set Mac clipboard
clip <text> — set phone clipboard
clips — clipboard history (reply with a number to restore)
clips <word> — search saved clips
clip restore <n> / mac clip restore <n> — restore saved clip
clips clear — wipe clipboard history (asks first)
photo / photo front — phone camera to watch
camera arm / camera arm front — security camera motion alerts
camera off — disarm security camera
camera status — armed? last motion?
replay — restart current song
battery — phone + Mac battery
texts — read latest texts
texts <name> — thread with someone
text <name/number> <message> — send a text (asks yes/no first)
text reply <message> — answer last texter (asks yes/no first)
server status — CybermanServer battery/uptime/storage
server files — files hosted on CybermanServer
spark <message> — ask Spark from your wrist
status
help"""
    }
}
