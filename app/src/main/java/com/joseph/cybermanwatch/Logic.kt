package com.joseph.cybermanwatch

/** Pure logic, unit-tested on the JVM. */

enum class Command {
    PAUSE, PLAY, TOGGLE, NEXT, PREV, VOL_UP, VOL_DOWN,
    RING, STOP, FLASHLIGHT_ON, FLASHLIGHT_OFF,
    DND_ON, DND_OFF, DISMISS, CONTROLS, MENU, HELP, STATUS, REPLY, LIGHTS, MAC, SPARK, UNKNOWN
}

data class ParsedCommand(val command: Command, val argument: String = "")

object CommandParser {
    fun parse(raw: String): ParsedCommand {
        val text = raw.trim()
        if (text.isEmpty()) return ParsedCommand(Command.UNKNOWN)
        // Strip leading slash and optional @botname suffix: "/pause@MyBot" -> "pause"
        var head = text.substringBefore(' ').substringBefore('\n')
        val rest = text.removePrefix(head).trim()
        head = head.removePrefix("/").substringBefore('@').lowercase()
        return when (head) {
            "pause" -> ParsedCommand(Command.PAUSE)
            "play", "resume" -> ParsedCommand(Command.PLAY)
            "toggle", "playpause" -> ParsedCommand(Command.TOGGLE)
            "skip", "next", "fwd" -> ParsedCommand(Command.NEXT)
            "back", "prev", "previous", "rewind" -> ParsedCommand(Command.PREV)
            "vol+", "volume+", "louder", "volup" -> ParsedCommand(Command.VOL_UP)
            "vol-", "volume-", "quieter", "voldown" -> ParsedCommand(Command.VOL_DOWN)
            "ring", "find", "findphone" -> ParsedCommand(Command.RING)
            "stop" -> ParsedCommand(Command.STOP)
            "flashlight", "torch" -> when (rest.lowercase()) {
                "off" -> ParsedCommand(Command.FLASHLIGHT_OFF)
                else -> ParsedCommand(Command.FLASHLIGHT_ON)
            }
            "dnd" -> when (rest.lowercase()) {
                "off" -> ParsedCommand(Command.DND_OFF)
                else -> ParsedCommand(Command.DND_ON)
            }
            "dismiss", "clear" -> ParsedCommand(Command.DISMISS)
            "controls", "music", "remote" -> ParsedCommand(Command.CONTROLS)
            "menu", "gui", "buttons", "panel" -> ParsedCommand(Command.MENU)
            "help", "start" -> ParsedCommand(Command.HELP)
            "status", "ping" -> ParsedCommand(Command.STATUS)
            "reply", "r" -> ParsedCommand(Command.REPLY, rest)
            "lights", "light", "bulb", "bulbs" -> ParsedCommand(Command.LIGHTS, rest)
            "mac" -> ParsedCommand(Command.MAC, rest)
            "spark" -> ParsedCommand(Command.SPARK, rest)
            "ask" -> ParsedCommand(
                Command.SPARK,
                rest.removePrefix("spark ").removePrefix("Spark ").trim()
            )
            else -> ParsedCommand(Command.UNKNOWN, text)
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
enum class MenuScreen { MAIN, LIGHTS, MUSIC, PHONE, MAC }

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
            act("✨ Spark", screen, "spark")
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
            nav("⬅ Menu", MenuScreen.MAIN)
        )
        MenuScreen.MAC -> listOf(
            act("📊 Status", screen, "mac status"),
            act("🔒 Lock", screen, "mac lock"),
            act("😴 Sleep", screen, "mac sleep"),
            act("⏰ Wake", screen, "mac wake"),
            act("📸 Screenshot", screen, "mac screenshot"),
            act("🗣 Say hi", screen, "mac say Hello from the watch"),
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
        "phone" to "Phone menu",
        "mac" to "Mac menu / mac status, lock, screenshot...",
        "spark" to "Ask Spark (spark <message>)",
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
