package com.joseph.cybermanwatch

/** Pure logic, unit-tested on the JVM. */

enum class Command {
    PAUSE, PLAY, PLAY_SEARCH, TOGGLE, NEXT, PREV, REPLAY,
    VOL_UP, VOL_DOWN, VOL_SET,
    RING, STOP, FLASHLIGHT_ON, FLASHLIGHT_OFF,
    DND_ON, DND_OFF, DISMISS, CONTROLS, MENU, HELP, STATUS, REPLY, LIGHTS, MAC, SPARK,
    CLIP, CLIPS, PHOTO, BATTERY, TEXT, TEXTS, SERVER, SECURITY, VIDEO, UNKNOWN
}

data class ParsedCommand(val command: Command, val argument: String = "")

/**
 * Dictation tolerance (v1.4.1): watch dictation inserts punctuation and
 * capitalization the typed commands never had — "Lights, movie.",
 * "Pause!", "Menu." Structured words (command heads, lights/mac
 * subcommands) get punctuation stripped; free-text payloads
 * (spark/reply/mac say/mac open) keep their internal punctuation verbatim.
 */
object DictationText {
    private val HEAD_PUNCT = charArrayOf(',', '.', '!', '?', ';', ':', '"', '(', ')', '[', ']')

    /** "Lights," / "light's" / "MENU." -> "lights" / "lights" / "menu". */
    fun headWord(raw: String): String {
        var h = raw.trim().lowercase().replace('’', '\'')
        h = h.trim(*HEAD_PUNCT)
        if (h.endsWith("'s")) h = h.dropLast(2)
        h = h.replace("'", "")
        return h.trim(*HEAD_PUNCT)
    }

    /**
     * Normalize a structured argument: "movie." -> "movie",
     * "off, in 30." -> "off in 30", "red!" -> "red".
     * Keeps '#hex', '50%' and '3000k' intact.
     */
    fun structuredArg(raw: String): String =
        raw.lowercase().replace('’', '\'')
            .replace(Regex("""[,.;!?]+"""), " ")
            .replace("'", "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    /** Strip only the punctuation dictation glued to the previous word: ", hello!" -> "hello!" */
    fun freeText(raw: String): String =
        raw.trim().trimStart(',', '.', ';', ':', '!', '?').trim()
}

/**
 * Play-by-artist query extraction (v1.7.1): "play Bob Dylan" ->
 * "Bob Dylan"; filler that just means resume ("play", "play my
 * music", "play it") -> null. Leading "some"/"me some" is stripped
 * ("play some Bob Dylan"), but a leading "the" is kept — band names
 * (The Beatles) need it. Case is preserved for the search/reply.
 */
object PlayQuery {
    private val FILLER = setOf(
        "", "music", "my music", "the music", "song", "a song",
        "the song", "it", "that", "something", "anything", "please",
        "pandora", "my pandora", "the radio", "radio"
    )

    fun parse(rest: String): String? {
        var q = DictationText.freeText(rest)
            .trim().trim('"', '“', '”')
            .trimEnd('.', '!', '?', ',').trim()
            .replace(Regex("""\s+"""), " ")
        // Trailing politeness: "play Bob Dylan please".
        if (q.lowercase().endsWith(" please")) q = q.dropLast(7).trim()
        val lower = q.lowercase()
        q = when {
            lower.startsWith("me some ") -> q.substring(8)
            lower.startsWith("some ") -> q.substring(5)
            lower.startsWith("me ") -> q.substring(3)
            else -> q
        }.trim().trimEnd('.', '!', '?', ',').trim()
        return if (q.lowercase() in FILLER) null else q
    }
}

object CommandParser {
    fun parse(raw: String): ParsedCommand {
        val text = raw.trim()
        if (text.isEmpty()) return ParsedCommand(Command.UNKNOWN)
        // Strip leading slash and optional @botname suffix: "/pause@MyBot" -> "pause"
        var head = text.substringBefore(' ').substringBefore('\n')
        val rest = text.removePrefix(head).trim()
        head = DictationText.headWord(head.removePrefix("/").substringBefore('@'))
        return when (head) {
            "pause" -> ParsedCommand(Command.PAUSE)
            // "play Bob Dylan" -> play-from-search; "play" / "play my
            // music" / "resume" -> resume whatever was playing.
            "play" -> PlayQuery.parse(rest)?.let {
                ParsedCommand(Command.PLAY_SEARCH, it)
            } ?: ParsedCommand(Command.PLAY)
            "resume" -> ParsedCommand(Command.PLAY)
            "listen" -> {
                val r = DictationText.freeText(rest)
                val stripped = if (DictationText.headWord(
                        r.substringBefore(' ')
                    ) == "to"
                ) r.substringAfter(' ', "") else r
                PlayQuery.parse(stripped)?.let {
                    ParsedCommand(Command.PLAY_SEARCH, it)
                } ?: ParsedCommand(Command.PLAY)
            }
            "toggle", "playpause" -> ParsedCommand(Command.TOGGLE)
            "skip", "next", "fwd" -> ParsedCommand(Command.NEXT)
            "back", "prev", "previous", "rewind" -> ParsedCommand(Command.PREV)
            "replay", "restart" -> ParsedCommand(Command.REPLAY)
            "vol+", "volume+", "louder", "volup" -> ParsedCommand(Command.VOL_UP)
            "vol-", "volume-", "quieter", "voldown" -> ParsedCommand(Command.VOL_DOWN)
            // Natural volume phrases: "volume up", "turn it down".
            "volume", "vol" -> volumePhrase(rest)
            "turn" -> volumePhrase(rest)
            "ring", "find", "findphone" -> ParsedCommand(Command.RING)
            "stop" -> ParsedCommand(Command.STOP)
            "flashlight", "torch" -> when (DictationText.structuredArg(rest)) {
                "off" -> ParsedCommand(Command.FLASHLIGHT_OFF)
                else -> ParsedCommand(Command.FLASHLIGHT_ON)
            }
            "dnd" -> when (DictationText.structuredArg(rest)) {
                "off" -> ParsedCommand(Command.DND_OFF)
                else -> ParsedCommand(Command.DND_ON)
            }
            "dismiss", "clear" -> ParsedCommand(Command.DISMISS)
            "controls", "music", "remote" -> ParsedCommand(Command.CONTROLS)
            "menu", "gui", "buttons", "panel" -> ParsedCommand(Command.MENU)
            "help", "start" -> ParsedCommand(Command.HELP)
            "status", "ping" -> ParsedCommand(Command.STATUS)
            // Free text: keep the message's own punctuation verbatim.
            "reply", "r" -> ParsedCommand(Command.REPLY, DictationText.freeText(rest))
            // Structured: normalize so "Lights, movie." -> LIGHTS "movie".
            "lights", "light", "bulb", "bulbs" ->
                ParsedCommand(Command.LIGHTS, DictationText.structuredArg(rest))
            // Mac: verb normalized in MacControl.parse; say/open payload verbatim.
            "mac" -> ParsedCommand(Command.MAC, DictationText.freeText(rest))
            "spark" -> ParsedCommand(Command.SPARK, DictationText.freeText(rest))
            // Clipboard: payload is free text, punctuation/case preserved.
            "clip", "clipboard" ->
                ParsedCommand(Command.CLIP, DictationText.freeText(rest))
            // Clipboard Time Machine (v1.8): list/search/clear history.
            "clips" ->
                ParsedCommand(Command.CLIPS, DictationText.freeText(rest))
            // Camera: structured arg ("front." -> "front"). One-shot
            // photo stays "camera" / "camera front"; security-camera
            // verbs route to SECURITY ("camera arm", "camera off").
            "photo", "snap", "picture" ->
                ParsedCommand(Command.PHOTO, DictationText.structuredArg(rest))
            "camera" -> {
                val arg = DictationText.structuredArg(rest)
                if (CameraCommandParse.isSecurityArg(arg))
                    ParsedCommand(Command.SECURITY, arg)
                else ParsedCommand(Command.PHOTO, arg)
            }
            "security", "seccam" ->
                ParsedCommand(Command.SECURITY, DictationText.structuredArg(rest))
            "arm" -> ParsedCommand(
                Command.SECURITY, "arm " + DictationText.structuredArg(rest))
            "disarm" -> ParsedCommand(Command.SECURITY, "off")
            "battery" -> ParsedCommand(Command.BATTERY)
            // SMS (v1.7): payload free text (name/number + message),
            // punctuation/case preserved; confirmation happens later.
            "text", "sms" -> ParsedCommand(Command.TEXT, DictationText.freeText(rest))
            "texts" -> ParsedCommand(Command.TEXTS, DictationText.freeText(rest).trimEnd('.', '!', '?'))
            // CybermanServer (v1.9): "server status" / "server files",
            // dictation punctuation normalized ("Server, status.").
            "server", "cybermanserver" ->
                ParsedCommand(Command.SERVER, DictationText.structuredArg(rest))
            // Website video (v2.1.9): structured arg, dictation-
            // tolerant ("Video, pause." -> VIDEO "pause"; bare
            // "video" -> VIDEO "" = status/help in the handler).
            "video" ->
                ParsedCommand(Command.VIDEO, DictationText.structuredArg(rest))
            "ask" -> ParsedCommand(Command.SPARK, askSparkMessage(rest))
            else -> ParsedCommand(Command.UNKNOWN, text)
        }
    }

    /** "spark, what's up?" / "Spark what's up?" -> "what's up?" (message verbatim). */
    private fun askSparkMessage(rest: String): String {
        val r = DictationText.freeText(rest)
        val first = r.substringBefore(' ').substringBefore('\n')
        return if (DictationText.headWord(first) == "spark") {
            DictationText.freeText(r.removePrefix(first))
        } else r
    }

    /** "up" / "it up" / "the music down" -> VOL_UP/DOWN; else UNKNOWN
     *  (so "turn lights off" is not hijacked into a volume change). */
    private fun volumePhrase(rest: String): ParsedCommand {
        // "volume 50" sets an absolute level (0-100%).
        rest.trim().toIntOrNull()?.let { pct ->
            if (pct in 0..100) return ParsedCommand(Command.VOL_SET, pct.toString())
        }
        val tokens = DictationText.structuredArg(rest)
            .split(' ').filter { it.isNotEmpty() }
        if (tokens.any { it in setOf("lights", "light", "bulb", "bulbs") }) {
            return ParsedCommand(Command.UNKNOWN, "turn $rest".trim())
        }
        return when {
            tokens.any { it in setOf("up", "louder", "higher", "+") } ->
                ParsedCommand(Command.VOL_UP)
            tokens.any { it in setOf("down", "quieter", "lower", "-") } ->
                ParsedCommand(Command.VOL_DOWN)
            else -> ParsedCommand(Command.UNKNOWN, "volume $rest".trim())
        }
    }
}

/** Collapses identical notifications repeated within a window. */
class Deduper(private val windowMs: Long = 60_000) {
    private val seen = HashMap<String, Long>()

    @Synchronized
    fun shouldSend(key: String, nowMs: Long): Boolean {
        // Prune old entries so the map stays small.
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value > windowMs) it.remove()
        }
        val last = seen[key]
        if (last != null && nowMs - last <= windowMs) return false
        seen[key] = nowMs
        return true
    }

    /** Forgets a key (e.g. its send ultimately failed). */
    @Synchronized
    fun unmark(key: String) {
        seen.remove(key)
    }
}

object NotificationFormatter {
    fun format(appLabel: String, title: String?, text: String?): String {
        val sb = StringBuilder()
        sb.append("📱 ").append(appLabel.ifBlank { "App" })
        val t = title?.trim().orEmpty()
        val body = text?.trim().orEmpty()
        if (t.isNotEmpty()) sb.append("\n").append(t)
        if (body.isNotEmpty() && body != t) sb.append("\n").append(body)
        var out = sb.toString()
        // Telegram hard limit is 4096 chars; leave headroom.
        if (out.length > 3900) {
            var cut = 3900
            // Don't split a surrogate pair (emoji) at the cut point.
            if (Character.isHighSurrogate(out[cut - 1])) cut--
            out = out.substring(0, cut) + "…"
        }
        return out
    }

    fun dedupeKey(pkg: String, title: String?, text: String?): String =
        pkg + "|" + (title ?: "") + "|" + (text ?: "")
}

object NoiseFilter {
    private val systemNoise = setOf(
        "android",
        "com.android.systemui",
        "com.android.providers.downloads",
        "com.google.android.gms",
        "com.google.android.packageinstaller",
        "com.android.vending" // Play Store update spam; user can re-enable in filter UI
    )

    fun isDefaultDenied(pkg: String): Boolean = pkg in systemNoise

    // Official + common third-party Telegram clients: forwarding their
    // notifications would loop bot messages back to the bot.
    private val telegramClients = setOf(
        "org.thunderdog.challegram", // Telegram X
        "tw.nekomimi.nekogram",
        "it.owlgram.android",
        "org.telegram.plus" // Plus Messenger
    )

    fun isTelegram(pkg: String): Boolean =
        pkg == "org.telegram.messenger" || pkg.startsWith("org.telegram.") ||
            pkg in telegramClients
}

/**
 * Menu GUI for the watch. Mercury (the watch Telegram client) does NOT
 * render Telegram inline keyboards, so the primary watch GUI is a
 * numbered text menu: send `menu`, reply with a number. The same entry
 * list also builds an inline keyboard, which works in Telegram on the
 * phone. Callback data scheme (Telegram limit: 64 bytes):
 *   "menu:<screen>"            -> navigate to a screen
 *   "do:<screen>:<command>"    -> run a typed-command equivalent, then
 *                                 re-show <screen> under the result text
 * Legacy v1.0-v1.2 music-control callbacks ("prev", "toggle", ...) are
 * still understood so old button messages keep working.
 */
enum class MenuScreen { MAIN, LIGHTS, MUSIC, PHONE, MAC, CAMERA, VIDEO }

data class MenuButton(val label: String, val callbackData: String)

sealed class MenuCallback {
    data class Nav(val screen: MenuScreen) : MenuCallback()
    data class Action(val screen: MenuScreen, val commandText: String) : MenuCallback()
}

/** Result of resolving a bare-number reply against the active menu. */
sealed class MenuChoice {
    data class Nav(val screen: MenuScreen) : MenuChoice()
    data class Action(val screen: MenuScreen, val commandText: String) : MenuChoice()
    object Close : MenuChoice()
    object Invalid : MenuChoice()
}

object Menu {
    fun title(screen: MenuScreen): String = when (screen) {
        MenuScreen.MAIN -> "⌚ CybermanWatch"
        MenuScreen.LIGHTS -> "💡 Lights"
        MenuScreen.MUSIC -> "🎵 Music"
        MenuScreen.PHONE -> "📱 Phone"
        MenuScreen.MAC -> "🖥 Mac"
        MenuScreen.CAMERA -> "📹 Security"
        MenuScreen.VIDEO -> "📺 Website Video"
    }

    private fun nav(label: String, screen: MenuScreen) =
        MenuButton(label, "menu:" + screen.name.lowercase())

    private fun act(label: String, screen: MenuScreen, command: String) =
        MenuButton(label, "do:" + screen.name.lowercase() + ":" + command)

    /**
     * Single source of truth for a screen, in display order. Submenus end
     * with a Back entry: shown as "0" in the text menu, as a button in
     * the inline keyboard.
     */
    fun entries(screen: MenuScreen): List<MenuButton> = when (screen) {
        MenuScreen.MAIN -> listOf(
            nav("💡 Lights", MenuScreen.LIGHTS),
            nav("🎵 Music", MenuScreen.MUSIC),
            nav("📱 Phone", MenuScreen.PHONE),
            act("📊 Status", screen, "status"),
            nav("🖥 Mac", MenuScreen.MAC),
            act("✨ Spark", screen, "spark"),
            act("📷 Photo", screen, "photo"),
            act("🔋 Battery", screen, "battery"),
            act("💬 Texts", screen, "texts"),
            act("🖥 Server", screen, "server status"),
            // v2.0 append: 11 Security (1-10 unchanged).
            nav("📹 Security", MenuScreen.CAMERA),
            // v2.1.9 append: 12 Website Video (1-11 unchanged).
            nav("📺 Web Video", MenuScreen.VIDEO)
        )
        MenuScreen.LIGHTS -> listOf(
            act("💡 On", screen, "lights on"),
            act("🌑 Off", screen, "lights off"),
            act("🔅 50%", screen, "lights 50"),
            act("🕯 Warm", screen, "lights warm"),
            act("❄️ Cool", screen, "lights cool"),
            act("🔴 Red", screen, "lights red"),
            act("🔵 Blue", screen, "lights blue"),
            act("🟢 Green", screen, "lights green"),
            act("🟣 Purple", screen, "lights purple"),
            act("⚪ White", screen, "lights white"),
            act("📊 Status", screen, "lights status"),
            act("🎬 Movie", screen, "lights movie"),
            act("🌅 Sunrise", screen, "lights sunrise"),
            act("🎉 Party", screen, "lights party"),
            act("🌙 Night", screen, "lights night"),
            act("☀️ Focus", screen, "lights focus"),
            act("⏰ Off in 30", screen, "lights off in 30"),
            nav("⬅ Menu", MenuScreen.MAIN)
        )
        MenuScreen.MUSIC -> listOf(
            act("⏯ Play/Pause", screen, "toggle"),
            act("⏭ Skip", screen, "skip"),
            act("⏮ Prev", screen, "prev"),
            act("🔊 Vol+", screen, "vol+"),
            act("🔉 Vol-", screen, "vol-"),
            act("🔁 Replay", screen, "replay"),
            nav("⬅ Menu", MenuScreen.MAIN)
        )
        MenuScreen.PHONE -> listOf(
            act("🔔 Ring", screen, "ring"),
            act("🔕 Stop ring", screen, "stop"),
            act("🔦 Light on", screen, "flashlight on"),
            act("🔦 Light off", screen, "flashlight off"),
            act("🌙 DND on", screen, "dnd on"),
            act("☀️ DND off", screen, "dnd off"),
            act("🧹 Dismiss", screen, "dismiss"),
            act("📷 Photo", screen, "photo"),
            act("🔋 Battery", screen, "battery"),
            act("💬 Texts", screen, "texts"),
            nav("⬅ Menu", MenuScreen.MAIN)
        )
        MenuScreen.MAC -> listOf(
            act("📊 Status", screen, "mac status"),
            act("🔒 Lock", screen, "mac lock"),
            act("😴 Sleep", screen, "mac sleep"),
            act("⏰ Wake", screen, "mac wake"),
            act("📸 Screenshot", screen, "mac screenshot"),
            act("🗣 Say hi", screen, "mac say Hello from the watch"),
            act("📋 Clipboard", screen, "mac clipboard"),
            act("🕰 Clips", screen, "clips"),
            nav("⬅ Menu", MenuScreen.MAIN)
        )
        MenuScreen.VIDEO -> listOf(
            act("📱 Phone ▶/❚❚", screen, "video toggle"),
            act("🔊 Phone Vol+", screen, "video vol+"),
            act("🔉 Phone Vol-", screen, "video vol-"),
            act("🖥 Mac ▶/❚❚", screen, "mac video toggle"),
            act("🔊 Mac Vol+", screen, "mac video volume up"),
            act("🔉 Mac Vol-", screen, "mac video volume down"),
            nav("⬅ Menu", MenuScreen.MAIN)
        )
        MenuScreen.CAMERA -> listOf(
            act("🔴 Arm rear", screen, "camera arm"),
            act("🔴 Arm front", screen, "camera arm front"),
            act("⚪ Disarm", screen, "camera off"),
            act("📊 Status", screen, "camera status"),
            act("📷 Photo", screen, "photo"),
            act("🤳 Front photo", screen, "photo front"),
            nav("⬅ Menu", MenuScreen.MAIN)
        )
    }

    /** Inline keyboard (phone Telegram): max 2 buttons per row. */
    fun buttons(screen: MenuScreen): List<List<MenuButton>> =
        entries(screen).chunked(2)

    /** Entries selectable by number (everything except submenu Back). */
    fun numberedEntries(screen: MenuScreen): List<MenuButton> =
        entries(screen).filterNot {
            screen != MenuScreen.MAIN && it.callbackData == "menu:main"
        }

    /** Numbered text menu — the watch GUI (Mercury hides inline buttons). */
    fun text(screen: MenuScreen): String = buildString {
        append(title(screen))
        numberedEntries(screen).forEachIndexed { i, entry ->
            append("\n").append(i + 1).append(" ").append(entry.label)
        }
        append("\n0 ").append(if (screen == MenuScreen.MAIN) "✖ Close" else "⬅ Back")
        append("\nReply with a number")
    }

    /** Resolve a bare-number reply on [screen]. 0 = back (main: close). */
    fun resolveNumber(screen: MenuScreen, number: Int): MenuChoice {
        if (number == 0) {
            return if (screen == MenuScreen.MAIN) MenuChoice.Close
            else MenuChoice.Nav(MenuScreen.MAIN)
        }
        val entry = numberedEntries(screen).getOrNull(number - 1)
            ?: return MenuChoice.Invalid
        return when (val cb = parseCallback(entry.callbackData)) {
            is MenuCallback.Nav -> MenuChoice.Nav(cb.screen)
            is MenuCallback.Action -> MenuChoice.Action(cb.screen, cb.commandText)
            null -> MenuChoice.Invalid
        }
    }

    private fun screenOf(name: String): MenuScreen? =
        MenuScreen.values().firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun parseCallback(data: String): MenuCallback? {
        val text = data.trim()
        // Legacy callbacks from the old `controls` keyboard.
        when (text) {
            "prev" -> return MenuCallback.Action(MenuScreen.MUSIC, "prev")
            "toggle" -> return MenuCallback.Action(MenuScreen.MUSIC, "toggle")
            "next" -> return MenuCallback.Action(MenuScreen.MUSIC, "skip")
            "vol-" -> return MenuCallback.Action(MenuScreen.MUSIC, "vol-")
            "vol+" -> return MenuCallback.Action(MenuScreen.MUSIC, "vol+")
            "ring" -> return MenuCallback.Action(MenuScreen.PHONE, "ring")
            "flashlight" -> return MenuCallback.Action(MenuScreen.PHONE, "flashlight on")
        }
        val parts = text.split(":", limit = 3)
        return when (parts.getOrNull(0)) {
            "menu" -> screenOf(parts.getOrNull(1) ?: "")?.let { MenuCallback.Nav(it) }
            "do" -> {
                val screen = screenOf(parts.getOrNull(1) ?: "") ?: return null
                val command = parts.getOrNull(2)?.trim().orEmpty()
                if (command.isEmpty()) null else MenuCallback.Action(screen, command)
            }
            else -> null
        }
    }
}

/** Bot command list registered via setMyCommands so clients that show a
 *  command menu offer taps. Pure JSON builder (no org.json on JVM tests). */
object BotCommands {
    val list: List<Pair<String, String>> = listOf(
        "menu" to "Numbered menu (reply with a number)",
        "lights" to "Lights menu / lights on, off, red...",
        "music" to "Music menu",
        "play" to "Play artist (play Bob Dylan) / resume",
        "phone" to "Phone menu",
        "mac" to "Mac menu / mac status, lock, screenshot...",
        "spark" to "Ask Spark (spark <message>)",
        "photo" to "Snap phone camera photo to watch",
        "battery" to "Phone + Mac battery",
        "text" to "Text someone (text Mom on my way)",
        "texts" to "Read latest texts",
        "clip" to "Put text on phone clipboard",
        "clips" to "Clipboard history (clips, clips <word>)",
        "server" to "CybermanServer status / server files",
        "security" to "Security camera (security arm / off / status)",
        "video" to "Website video (video pause / volume up; mac video pause)",
        "replay" to "Replay current song from the start",
        "status" to "Bridge status",
        "help" to "All commands"
    )

    fun json(): String {
        val cmds = list.joinToString(",") { (name, desc) ->
            "{\"command\":\"$name\",\"description\":\"$desc\"}"
        }
        return "{\"commands\":[$cmds]}"
    }
}
