package com.joseph.cybermanwatch

/** Pure logic, unit-tested on the JVM. */

enum class Command {
    PAUSE, PLAY, TOGGLE, NEXT, PREV, VOL_UP, VOL_DOWN,
    RING, STOP, FLASHLIGHT_ON, FLASHLIGHT_OFF,
    DND_ON, DND_OFF, DISMISS, CONTROLS, HELP, STATUS, REPLY, LIGHTS, UNKNOWN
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
            "help", "start" -> ParsedCommand(Command.HELP)
            "status", "ping" -> ParsedCommand(Command.STATUS)
            "reply", "r" -> ParsedCommand(Command.REPLY, rest)
            "lights", "light", "bulb", "bulbs" -> ParsedCommand(Command.LIGHTS, rest)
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
        if (out.length > 3900) out = out.substring(0, 3900) + "…"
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

    fun isTelegram(pkg: String): Boolean =
        pkg == "org.telegram.messenger" || pkg.startsWith("org.telegram.")
}
