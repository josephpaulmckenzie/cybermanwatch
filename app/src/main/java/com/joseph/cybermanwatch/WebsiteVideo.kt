package com.joseph.cybermanwatch

/**
 * Website-video control (v2.1.9): play/pause/volume for a video
 * playing in a browser — on the phone (browser MediaSession) or on
 * the Mac (Command Center LAN endpoint, see MacCameraLanClient).
 * Pure logic, unit-tested on the JVM.
 */

/** One website-video action. [wire] is the Command Center LAN /
 *  phone-API spelling. */
enum class VideoAction(val wire: String) {
    PLAY("play"), PAUSE("pause"), TOGGLE("toggle"),
    VOLUME_UP("volumeUp"), VOLUME_DOWN("volumeDown"),
    SET_VOLUME("setVolume"), STATUS("status");

    companion object {
        fun fromWire(raw: String?): VideoAction? =
            values().firstOrNull {
                it.wire.equals(raw?.trim(), ignoreCase = true)
            }
    }
}

/**
 * Watch-command parsing for `video ...` / `mac video ...`.
 * Dictation-tolerant via DictationText.structuredArg, so
 * "Video, pause.", "video volume up!" and "video vol+" all parse.
 * Bare `video` (and `video status`) is STATUS; the handler replies
 * with the current state plus the command list.
 */
object VideoCommandParse {
    const val USAGE: String =
        "📺 Usage: video play / video pause / video toggle / " +
            "video volume up / video volume down / video status " +
            "(Mac: mac video play / pause / volume up / volume down)"

    sealed class Parsed {
        data class Action(val action: VideoAction,
                          val level: Int? = null) : Parsed()
        data class Invalid(val message: String) : Parsed()
    }

    fun parse(rawArg: String): Parsed {
        val arg = DictationText.structuredArg(rawArg)
        if (arg.isEmpty()) return Parsed.Action(VideoAction.STATUS)
        val tokens = arg.split(' ').filter { it.isNotEmpty() }
        // Absolute level: "volume 50" / "vol 50%" / "setvolume 50".
        if (tokens.size == 2 &&
            tokens[0] in setOf("volume", "vol", "setvolume", "set") &&
            tokens[1].removeSuffix("%").toIntOrNull() != null
        ) {
            val pct = tokens[1].removeSuffix("%").toIntOrNull()
            return if (pct != null && pct in 0..100)
                Parsed.Action(VideoAction.SET_VOLUME, pct)
            else Parsed.Invalid(
                "📺 Volume level must be 0-100 (e.g. video volume 50).")
        }
        return when (arg) {
            "play", "resume", "start" ->
                Parsed.Action(VideoAction.PLAY)
            "pause", "stop" -> Parsed.Action(VideoAction.PAUSE)
            "toggle", "play pause", "playpause", "pause play" ->
                Parsed.Action(VideoAction.TOGGLE)
            "volume up", "vol up", "vol+", "vol +", "volume+", "volume +",
            "louder", "up" -> Parsed.Action(VideoAction.VOLUME_UP)
            "volume down", "vol down", "vol-", "vol -", "volume-",
            "volume -", "quieter", "down" ->
                Parsed.Action(VideoAction.VOLUME_DOWN)
            "status", "whats playing", "what is playing", "playing",
            "help" -> Parsed.Action(VideoAction.STATUS)
            else -> Parsed.Invalid(USAGE)
        }
    }

    /** Canonical watch-command argument for a parsed action, so the
     *  phone API and dashboard can route through CommandHandler. */
    fun canonicalArg(action: VideoAction, level: Int? = null): String =
        when (action) {
            VideoAction.PLAY -> "play"
            VideoAction.PAUSE -> "pause"
            VideoAction.TOGGLE -> "toggle"
            VideoAction.VOLUME_UP -> "volume up"
            VideoAction.VOLUME_DOWN -> "volume down"
            VideoAction.SET_VOLUME -> "setvolume ${level ?: 0}"
            VideoAction.STATUS -> "status"
        }
}

/**
 * Packages whose media session counts as "website video" on the
 * phone: the browsers, plus the YouTube app (same remote-control
 * shape, and where a lot of website video actually plays).
 */
object BrowserVideoApps {
    private val labels = linkedMapOf(
        "com.android.chrome" to "Chrome",
        "org.mozilla.firefox" to "Firefox",
        "com.brave.browser" to "Brave",
        "com.microsoft.emmx" to "Edge",
        "com.opera.browser" to "Opera",
        "com.sec.android.app.sbrowser" to "Samsung Internet",
        "com.google.android.youtube" to "YouTube"
    )

    fun isBrowserVideoPackage(pkg: String?): Boolean =
        pkg != null && pkg in labels

    /** Display label ("Chrome"), or null for a non-browser package. */
    fun labelFor(pkg: String?): String? = labels[pkg]

    val packages: Set<String> get() = labels.keys
}

/** Session choice for website video, as pure index logic so the
 *  preference order is unit-testable without MediaControllers. */
object VideoSessionPick {
    /**
     * Index of the session to control: a playing browser session
     * first, then any browser session, then any playing session,
     * then the first session. Null when there are no sessions.
     * [packages]/[playing] are parallel lists in system order.
     */
    fun pickIndex(packages: List<String?>,
                  playing: List<Boolean>): Int? {
        if (packages.isEmpty()) return null
        fun firstWhere(browser: Boolean, mustPlay: Boolean): Int? =
            packages.indices.firstOrNull { i ->
                BrowserVideoApps.isBrowserVideoPackage(packages[i]) ==
                    browser &&
                    (!mustPlay || playing.getOrElse(i) { false })
            }
        return firstWhere(browser = true, mustPlay = true)
            ?: firstWhere(browser = true, mustPlay = false)
            ?: firstWhere(browser = false, mustPlay = true)
            ?: 0
    }

    /** The browser session alone (playing first), or null. */
    fun browserIndex(packages: List<String?>,
                     playing: List<Boolean>): Int? {
        val browsers = packages.indices.filter {
            BrowserVideoApps.isBrowserVideoPackage(packages[it])
        }
        if (browsers.isEmpty()) return null
        return browsers.firstOrNull { playing.getOrElse(it) { false } }
            ?: browsers.first()
    }
}

/** Reply/status formatting for website video (watch + dashboard). */
object VideoText {
    /**
     * One-line phone status for the dashboard card, from the
     * nowPlayingMap video fields. Honest empty state, never an
     * invented title.
     */
    fun phoneStatusLine(hasVideoSession: Boolean, videoApp: String?,
                        videoTitle: String?,
                        videoPlaying: Boolean): String {
        if (!hasVideoSession) return "No browser video on phone"
        val app = videoApp?.takeIf { it.isNotBlank() } ?: "Browser"
        val title = videoTitle?.trim()?.takeIf { it.isNotEmpty() }
        return buildString {
            append(app)
            if (title != null) append(" · ").append(title)
            append(" · ").append(if (videoPlaying) "playing" else "paused")
        }
    }

    /**
     * Watch/dashboard reply for a Mac website-video result from
     * Command Center: {ok,action,frontmostApp,isBrowser,volume,
     * method,message} or {ok:false,error}. The server's own
     * message wins; otherwise compose from the fields, and never
     * claim success on an error map.
     */
    fun macReply(resp: Map<String, Any?>): String {
        if (resp["ok"] != true) {
            val err = resp["error"].asStr()
                ?: "Command Center didn't answer."
            return "📺 Mac video: $err"
        }
        val message = resp["message"].asStr()?.trim()
        if (!message.isNullOrEmpty()) {
            return if (message.startsWith("📺")) message
            else "📺 $message"
        }
        val app = resp["frontmostApp"].asStr()
        val volume = resp["volume"].asInt()
        return buildString {
            append("📺 Mac video")
            resp["action"].asStr()?.let { append(" ").append(it) }
            append(" done")
            if (app != null) {
                append(" — ").append(app)
                if (resp["isBrowser"] == false)
                    append(" (not a browser)")
            }
            if (volume != null) append(" · volume ").append(volume)
            append(".")
        }
    }

    /** Status reply for `mac video status`:
     *  {ok,frontmostApp,isBrowser,volume} or {ok:false,error}. */
    fun macStatusReply(resp: Map<String, Any?>): String {
        if (resp["ok"] != true) {
            val err = resp["error"].asStr()
                ?: "Command Center didn't answer."
            return "📺 Mac video: $err"
        }
        val app = resp["frontmostApp"].asStr()
        val volume = resp["volume"].asInt()
        return buildString {
            append("📺 Mac: ")
            if (app == null) append("frontmost app unknown")
            else {
                append(app)
                append(if (resp["isBrowser"] == true) " (browser)"
                else " (not a browser — open a video in a browser " +
                    "for mac video play/pause)")
            }
            if (volume != null) append(" · volume ").append(volume)
            append(".")
        }
    }
}
