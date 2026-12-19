package com.joseph.cybermanwatch

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * CybermanMac control from the watch ("mac ..." commands), talking to the
 * CybermanMac agent over the LAN:
 *   GET  /api/ping       -> {ok,name,version,host,os}
 *   GET  /api/status     -> {ok,os,time,host,diskFreeGB,diskTotalGB,
 *                            battery,uptime,volume,wifi} (fields optional)
 *   POST /api/power      {"action":"lock"|"sleep"|"wake"|"displayoff"}
 *   GET  /api/screenshot?w=1280 -> JPEG bytes (or JSON error)
 *   POST /api/say        {"text":"..."}
 *   POST /api/open       {"app":"Safari"} or {"url":"https://..."}
 *   GET  /api/clipboard  -> {ok,text}   (pbpaste)
 *   POST /api/clipboard  {"text":"..."} -> {ok,chars}  (pbcopy)
 * Auth is "Authorization: Bearer <pairing token>"; failures come back as
 * {error:"..."} with 400/401/404/500/501.
 *
 * Transport (v2.4.2): when a Mac-agent TLS fingerprint is paired in
 * Settings, every request is HTTPS with that SHA-256 certificate pin
 * (see TlsPin) and there is NO plaintext fallback — a wrong/absent
 * certificate fails before the token is sent. Blank fingerprint =
 * legacy plain HTTP (agent without TLS yet), warned about in Settings.
 * This pin is distinct from the Command Center LAN-camera pin
 * (Prefs.macTlsFingerprint, :8772); the agent pin is
 * Prefs.macAgentTlsFingerprint (:8765).
 *
 * Verified against the CybermanMac agent v2.0 source; Joseph's Mac runs
 * a newer (~2.3) agent, so every field is treated as optional and unknown
 * fields are ignored rather than assumed. The agent's shell/terminal
 * endpoint is deliberately never called from here.
 *
 * Pure JVM (HttpURLConnection + MiniJson from AiDot.kt, no Android APIs,
 * no org.json) so it is unit-testable. The pairing token is sent only in
 * the Authorization header to the configured host and never logged or
 * included in any reply text.
 */

sealed class MacResult {
    data class Text(val message: String) : MacResult()
    data class Photo(val jpeg: ByteArray, val caption: String) : MacResult() {
        override fun equals(other: Any?): Boolean =
            other is Photo && caption == other.caption &&
                jpeg.contentEquals(other.jpeg)
        override fun hashCode(): Int =
            31 * jpeg.contentHashCode() + caption.hashCode()
    }
}

object MacCommandParser {

    sealed class MacAction {
        object Status : MacAction()
        object Lock : MacAction()
        object Sleep : MacAction()
        object Wake : MacAction()
        object Screenshot : MacAction()
        object Help : MacAction()
        object ClipboardGet : MacAction()
        data class ClipboardSet(val text: String) : MacAction()
        /** `mac clip restore <n>`: resolved to a history entry by
         *  CommandHandler (history lives on the phone), then set. */
        data class ClipboardRestore(val number: Int) : MacAction()
        /** `mac video play|pause|toggle|volume up|down|status`
         *  (v2.1.9): website video on the Mac, served by Command
         *  Center's LAN endpoint — NOT the agent's /api/media
         *  (Spotify/Music only). Resolved by CommandHandler. */
        data class Video(val action: VideoAction,
                         val level: Int? = null) : MacAction()
        data class Say(val text: String) : MacAction()
        data class Open(val target: String) : MacAction()
        data class Invalid(val message: String) : MacAction()
    }

    const val USAGE: String = "🖥️ Usage:\n" +
        "mac status\n" +
        "mac lock / mac sleep / mac wake\n" +
        "mac screenshot\n" +
        "mac say <text>\n" +
        "mac open <app or URL>  (e.g. mac open Safari)\n" +
        "mac clipboard  (read Mac clipboard)\n" +
        "mac clip <text>  (set Mac clipboard)\n" +
        "mac clip restore <n>  (saved clip n -> Mac clipboard)\n" +
        "mac video play / pause / toggle  (website video on Mac)\n" +
        "mac video volume up / volume down / status\n" +
        "mac help"

    /**
     * Parse the argument after "mac" (e.g. "lock", "say Hello There").
     * Verb is case-insensitive; the say/open payload keeps its case.
     * "" and "status" both mean Status.
     */
    fun parse(arg: String): MacAction {
        val trimmed = arg.trim()
        if (trimmed.isEmpty()) return MacAction.Status
        val splitAt = trimmed.indexOfFirst { it.isWhitespace() }
        // Dictation-tolerant verb: "status." / "lock!" / "say," -> status/lock/say.
        // The say/open payload keeps its own punctuation verbatim.
        val verb = DictationText.headWord(
            if (splitAt < 0) trimmed else trimmed.substring(0, splitAt)
        )
        val rest = if (splitAt < 0) "" else DictationText.freeText(trimmed.substring(splitAt))
        val structuredRest = DictationText.structuredArg(rest)
        return when (verb) {
            "status" ->
                if (structuredRest.isEmpty()) MacAction.Status
                else MacAction.Invalid(USAGE)
            "lock" ->
                if (structuredRest.isEmpty()) MacAction.Lock
                else MacAction.Invalid(USAGE)
            "sleep" ->
                if (structuredRest.isEmpty()) MacAction.Sleep
                else MacAction.Invalid(USAGE)
            "wake" ->
                if (structuredRest.isEmpty()) MacAction.Wake
                else MacAction.Invalid(USAGE)
            "screenshot", "screen", "shot" ->
                if (structuredRest.isEmpty()) MacAction.Screenshot
                else MacAction.Invalid(USAGE)
            "help" ->
                if (structuredRest.isEmpty()) MacAction.Help
                else MacAction.Invalid(USAGE)
            "clipboard", "clip" -> when {
                rest.isEmpty() -> MacAction.ClipboardGet
                else -> when (val n = ClipCommandParse.parseRestore(rest)) {
                    null -> MacAction.ClipboardSet(rest)
                    -1 -> MacAction.Invalid(
                        "🖥️ Usage: mac clip restore <n> puts saved clip " +
                            "n on your Mac clipboard. Send 'clips' to see them.")
                    else -> MacAction.ClipboardRestore(n)
                }
            }
            "video" -> when (val v = VideoCommandParse.parse(rest)) {
                is VideoCommandParse.Parsed.Action ->
                    MacAction.Video(v.action, v.level)
                is VideoCommandParse.Parsed.Invalid ->
                    MacAction.Invalid(
                        "📺 Usage: mac video play / pause / toggle / " +
                            "volume up / volume down / status\n$USAGE")
            }
            "say" ->
                if (rest.isEmpty())
                    MacAction.Invalid("🖥️ Usage: mac say <text>\n$USAGE")
                else MacAction.Say(rest)
            "open" ->
                if (rest.isEmpty())
                    MacAction.Invalid("🖥️ Usage: mac open <app or URL>\n$USAGE")
                else MacAction.Open(rest)
            else -> MacAction.Invalid(USAGE)
        }
    }
}

/** Pure helpers (URL normalization, error text, status summary) for tests. */
object MacHttp {

    /**
     * "scheme://host:port" from whatever the user typed as host: trims
     * spaces, strips an http:// or https:// prefix, drops any trailing
     * slash/path/query, and strips userinfo. A port embedded in the
     * host input ("192.168.1.5:9000", "http://mac.local:9000/") wins
     * over [port]; otherwise [port] is used as given (default-port
     * choice is the caller's). Blank host yields "" so the caller can
     * report setup. IPv6 literals work bracketed ("[::1]") or bare
     * ("::1").
     *
     * Scheme is decided ONLY by [tlsFingerprint]: non-blank (even if
     * malformed — MacClient rejects that before any request) means
     * https, never http; blank means legacy plain HTTP. A scheme
     * typed into the host field can never downgrade a pinned client.
     */
    fun baseUrl(host: String, port: Int,
                tlsFingerprint: String = ""): String {
        val (cleanHost, effectivePort) = parseHostPort(host, port)
        if (cleanHost.isEmpty()) return ""
        val scheme = if (tlsFingerprint.isBlank()) "http" else "https"
        return "$scheme://$cleanHost:$effectivePort"
    }

    /** True when a Mac-agent fingerprint is set: pinned HTTPS only. */
    fun agentTlsPinned(tlsFingerprint: String): Boolean =
        tlsFingerprint.isNotBlank()

    /**
     * Settings warning/status text for the Mac-agent transport.
     * Blank fingerprint keeps legacy HTTP working but must say so
     * plainly; a set fingerprint states the no-downgrade rule.
     */
    fun agentTransportText(tlsFingerprint: String): String =
        if (tlsFingerprint.isBlank())
            "⚠️ Mac agent TLS fingerprint is blank, so Mac control " +
                "uses legacy plain HTTP on your LAN — the pairing " +
                "token and commands are not encrypted. When the " +
                "CybermanMac agent prints a TLS fingerprint, paste " +
                "it here to switch to pinned HTTPS."
        else
            "🔒 Mac agent TLS fingerprint set: Mac control uses " +
                "pinned HTTPS only and will never fall back to " +
                "plain HTTP. Clear the field only to return to " +
                "legacy HTTP."

    /**
     * Like [baseUrl], but [fixedPort] always wins: a port embedded in
     * the host input (the CybermanMac agent port, e.g. ":8765") is
     * stripped, never carried over. For sibling services on the same
     * Mac at their own fixed port (Command Center LAN camera :8772).
     */
    fun baseUrlFixedPort(host: String, fixedPort: Int): String {
        val (cleanHost, _) = parseHostPort(host, fixedPort)
        if (cleanHost.isEmpty()) return ""
        return "http://$cleanHost:$fixedPort"
    }

    /** Display form matching [baseUrlFixedPort], for error text. */
    internal fun displayHostFixedPort(host: String, fixedPort: Int): String {
        val (cleanHost, _) = parseHostPort(host, fixedPort)
        return if (cleanHost.isEmpty()) "your Mac"
            else "$cleanHost:$fixedPort"
    }

    /** Display form "host:port" matching [baseUrl], for error text. */
    internal fun displayHostPort(host: String, port: Int): String {
        val (cleanHost, effectivePort) = parseHostPort(host, port)
        return if (cleanHost.isEmpty()) "your Mac" else "$cleanHost:$effectivePort"
    }

    private fun parseHostPort(host: String, port: Int): Pair<String, Int> {
        var h = host.trim()
        val lower = h.lowercase(Locale.US)
        h = when {
            lower.startsWith("http://") -> h.substring(7)
            lower.startsWith("https://") -> h.substring(8)
            else -> h
        }.trim()
        // Drop path/query/fragment: everything from the first / ? # that
        // is outside an IPv6 bracket.
        val bracketEnd = if (h.startsWith("[")) h.indexOf(']') else -1
        val cut = h.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (cut >= 0 && cut > bracketEnd) h = h.substring(0, cut)
        // Drop userinfo ("user@host"); auth is the pairing token header.
        val at = h.lastIndexOf('@')
        if (at >= 0) h = h.substring(at + 1)
        h = h.trim().trimEnd('.')
        if (h.isEmpty()) return "" to port

        if (h.startsWith("[")) {
            // [ipv6] or [ipv6]:port
            val end = h.indexOf(']')
            if (end > 0) {
                val inside = h.substring(1, end)
                val tail = h.substring(end + 1)
                val embedded = if (tail.startsWith(":"))
                    tail.substring(1).toIntOrNull() else null
                return "[$inside]" to (embedded ?: port)
            }
            return h to port
        }
        val colons = h.count { it == ':' }
        if (colons > 1) return "[$h]" to port // bare IPv6 literal
        if (colons == 1) {
            val name = h.substringBefore(':')
            val embedded = h.substringAfter(':').toIntOrNull()
            if (name.isNotEmpty() && embedded != null) return name to embedded
        }
        return h to port
    }

    /**
     * Watch-sized text for a transport-level IOException (no HTTP reply
     * at all). A cleartext-blocked request gets its own wording: that
     * was the 1.4.0–1.5.0 bug (manifest missing
     * usesCleartextTraffic), and if it ever regresses the message
     * should say so instead of blaming the network. Other failures
     * hint at the usual LAN culprits, firewall included.
     */
    fun requestFailureMessage(where: String, e: IOException): String {
        val detail = e.message?.takeIf { it.isNotBlank() }
        if (detail != null && detail.contains("cleartext", ignoreCase = true))
            return "🖥️ Mac request to $where was blocked by Android's " +
                "cleartext-HTTP policy — that's an app bug, not your " +
                "Mac. Update CybermanWatch. ($detail)"
        return "🖥️ Mac request to $where failed " +
            "(${e.javaClass.simpleName}" +
            (detail?.let { ": ${it.take(120)}" } ?: "") +
            "). Same Wi-Fi? Agent running? Mac firewall allowing it?"
    }

    /** Server {"error":"..."} text from a response body, if present. */
    internal fun serverError(body: String): String? {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            MiniJson.parse(trimmed).asMap()?.get("error").asStr()?.trim()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Honest, watch-sized error text for a non-2xx agent reply. Surfaces
     * the server's own error text when it sent one.
     */
    fun errorMessage(code: Int, body: String, host: String, port: Int): String {
        val where = displayHostPort(host, port)
        val server = serverError(body)
        val detail = when {
            server != null -> " Agent said: $server"
            body.isNotBlank() && code >= 500 ->
                " Agent said: ${body.trim().replace(Regex("\\s+"), " ").take(160)}"
            else -> ""
        }
        return when (code) {
            401, 403 ->
                "🔒 Mac auth failed (HTTP $code) at $where — the pairing " +
                    "token was rejected. Check the token in CybermanWatch " +
                    "matches the CybermanMac agent on your Mac.$detail"
            404 ->
                "🖥️ Mac agent at $where answered HTTP 404 — that endpoint " +
                    "is missing, so the agent may be too old (or a newer " +
                    "agent version moved it). Update CybermanMac on the " +
                    "Mac and try again.$detail"
            501 ->
                "🖥️ Mac agent at $where can't do that (HTTP 501 — not " +
                    "implemented there, e.g. not running on macOS).$detail"
            400 ->
                "🖥️ Mac agent at $where rejected the request (HTTP 400).$detail"
            in 500..599 ->
                "🖥️ Mac agent at $where failed (HTTP $code).$detail"
            else ->
                "🖥️ Mac agent at $where answered HTTP $code.$detail"
        }
    }

    /**
     * Readable summary from /api/ping and/or /api/status maps; only
     * fields actually present are shown, types are tolerated (numbers
     * or numeric strings, pmset-style battery text, uptime string or
     * uptimeSeconds).
     */
    fun summarizeStatus(ping: Map<String, Any?>?,
                        status: Map<String, Any?>?): String {
        if (ping == null && status == null)
            return "🖥️ Mac: the agent answered but sent no status info."
        val host = status?.get("host").asStr() ?: ping?.get("host").asStr()
        val name = ping?.get("name").asStr()
        val version = ping?.get("version").asStr()
            ?: (ping?.get("version") as? Number)?.let { formatNumber(it) }
        val os = status?.get("os").asStr() ?: ping?.get("os").asStr()

        val lines = ArrayList<String>()
        lines.add("🖥️ ${host ?: name ?: "Mac"} — online")
        val agentBits = listOfNotNull(
            name,
            version?.let { "v$it" },
            os?.let { if (it.equals("darwin", true)) "macOS" else it }
        )
        if (agentBits.isNotEmpty())
            lines.add("Agent: ${agentBits.joinToString(" · ")}")

        status?.let { s ->
            batteryText(s["battery"])?.let { lines.add("Battery: $it") }
            wifiText(s["wifi"])?.let { lines.add("Wi-Fi: $it") }
            diskText(s)?.let { lines.add("Disk: $it") }
            volumeText(s["volume"])?.let { lines.add("Volume: $it") }
            uptimeText(s)?.let { lines.add("Uptime: $it") }
            timeText(s["time"])?.let { lines.add("Mac time: $it") }
        }
        return lines.joinToString("\n")
    }

    private fun formatNumber(n: Number): String {
        val d = n.toDouble()
        return if (d == d.toLong().toDouble()) d.toLong().toString()
               else String.format(Locale.US, "%.1f", d)
    }

    private fun asDouble(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    internal fun batteryText(v: Any?): String? {
        asDouble(v)?.let { return "${formatNumber(it)}%" }
        val raw = v.asStr()?.trim() ?: return null
        // pmset line: "-InternalBattery-0 (id=…) 85%; discharging; 4:12 …"
        val m = Regex("""(\d{1,3})%\s*;\s*([^;]+)""").find(raw)
        if (m != null) return "${m.groupValues[1]}% (${m.groupValues[2].trim()})"
        Regex("""(\d{1,3})%""").find(raw)?.let { return "${it.groupValues[1]}%" }
        return raw.take(80)
    }

    private fun wifiText(v: Any?): String? {
        val raw = v.asStr()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.contains("not associated", true) ||
            raw.contains("not connected", true)) return "not connected"
        return raw.removePrefix("Current Wi-Fi Network:").trim()
            .takeIf { it.isNotEmpty() }?.take(60)
    }

    private fun diskText(s: Map<String, Any?>): String? {
        val free = asDouble(s["diskFreeGB"]) ?: return null
        val total = asDouble(s["diskTotalGB"])
        return if (total != null && total > 0)
            "${formatNumber(free)} GB free of ${formatNumber(total)} GB"
        else "${formatNumber(free)} GB free"
    }

    private fun volumeText(v: Any?): String? =
        asDouble(v)?.let { "${formatNumber(it)}%" }

    private fun uptimeText(s: Map<String, Any?>): String? {
        s["uptime"].asStr()?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            // "10:23 up 3 days, 4:12, 2 users, load averages: …" — keep
            // the up part, drop clock/users/load noise for the watch.
            var t = raw
            val upAt = t.indexOf(" up ")
            if (upAt >= 0) t = t.substring(upAt + 4)
            val loadAt = t.indexOf("load average")
            if (loadAt >= 0) t = t.substring(0, loadAt)
            t = t.trim().trimEnd(',').trim()
            val users = Regex(""",\s*\d+\s+users?$""").find(t)
            if (users != null) t = t.substring(0, users.range.first).trim()
            return t.take(60).takeIf { it.isNotEmpty() }
        }
        val secs = asDouble(s["uptimeSeconds"])?.toLong() ?: return null
        val days = secs / 86_400
        val hours = (secs % 86_400) / 3_600
        val mins = (secs % 3_600) / 60
        return when {
            days > 0 -> "${days}d ${hours}h"
            hours > 0 -> "${hours}h ${mins}m"
            else -> "${mins}m"
        }
    }

    private fun timeText(v: Any?): String? {
        val raw = v.asStr()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // RFC3339 "2026-12-13T20:16:52-05:00" -> "20:16"
        val m = Regex("""T(\d{2}:\d{2})""").find(raw)
        return m?.groupValues?.get(1) ?: raw.take(40)
    }
}

/**
 * Blocking client for one CybermanMac agent. Call off the UI thread.
 * [execute] never throws: every failure comes back as MacResult.Text
 * with a plain-language reason.
 */
class MacClient(private val host: String,
                private val port: Int,
                private val token: String,
                /** Mac-agent TLS pin (v2.4.2): non-blank = pinned
                 *  HTTPS only, never downgrade; blank = legacy HTTP. */
                private val tlsFingerprint: String = "",
                /** Clipboard Time Machine hook (v1.8): called with the
                 *  clip text after a successful Mac clipboard get/set
                 *  so CommandHandler can record it in phone history. */
                private val onClipboard: ((String) -> Unit)? = null) {

    fun execute(action: MacCommandParser.MacAction): MacResult {
        // Help/invalid never touch the network or need setup.
        when (action) {
            is MacCommandParser.MacAction.Help ->
                return MacResult.Text(MacCommandParser.USAGE)
            is MacCommandParser.MacAction.Invalid ->
                return MacResult.Text(action.message)
            else -> Unit
        }
        if (host.isBlank() || MacHttp.baseUrl(host, port).isEmpty())
            return MacResult.Text(
                "🖥️ Mac isn't set up yet. Open CybermanWatch on your " +
                    "phone and enter your Mac's address (IP or hostname) " +
                    "and the CybermanMac pairing token.")
        if (port !in 1..65535)
            return MacResult.Text(
                "🖥️ Mac port $port isn't valid (1–65535). Check the Mac " +
                    "settings in CybermanWatch (agent default is 8765).")
        if (token.isBlank())
            return MacResult.Text(
                "🖥️ No Mac pairing token saved. Open CybermanWatch on " +
                    "your phone and enter the token shown by the " +
                    "CybermanMac agent on your Mac.")
        if (tlsFingerprint.isNotBlank() && !TlsPin.isValid(tlsFingerprint))
            return MacResult.Text(
                "🔒 Mac agent TLS fingerprint saved in Settings is " +
                    "not 64 hex characters, so nothing was sent — " +
                    "CybermanWatch will not fall back to plain HTTP " +
                    "while a fingerprint is set. Re-paste the " +
                    "fingerprint the CybermanMac agent prints, or " +
                    "clear the field for legacy HTTP.")

        return try {
            when (action) {
                is MacCommandParser.MacAction.Status -> doStatus()
                is MacCommandParser.MacAction.Lock -> doPower("lock")
                is MacCommandParser.MacAction.Sleep -> doPower("sleep")
                is MacCommandParser.MacAction.Wake -> doPower("wake")
                is MacCommandParser.MacAction.Screenshot -> doScreenshot()
                is MacCommandParser.MacAction.Say -> doSay(action.text)
                is MacCommandParser.MacAction.Open -> doOpen(action.target)
                is MacCommandParser.MacAction.ClipboardGet -> doClipboardGet()
                is MacCommandParser.MacAction.ClipboardSet ->
                    doClipboardSet(action.text)
                is MacCommandParser.MacAction.ClipboardRestore ->
                    MacResult.Text(MacCommandParser.USAGE) // resolved upstream
                is MacCommandParser.MacAction.Video ->
                    // Website video lives on Command Center's LAN
                    // endpoint, not the agent; CommandHandler routes
                    // it there before ever calling this client.
                    MacResult.Text(
                        "📺 Mac video goes through Command Center " +
                            "on your Mac — make sure it's running, " +
                            "then try 'mac video pause' again.")
                else -> MacResult.Text(MacCommandParser.USAGE) // unreachable
            }
        } catch (e: UnknownHostException) {
            unreachable("that hostname didn't resolve")
        } catch (e: ConnectException) {
            unreachable(null)
        } catch (e: NoRouteToHostException) {
            unreachable(null)
        } catch (e: SocketTimeoutException) {
            // Sleep can drop the reply as the Mac goes down; say so
            // instead of claiming it failed.
            if (action is MacCommandParser.MacAction.Sleep) sleepUnconfirmed()
            else unreachable("timed out waiting for the agent")
        } catch (e: SocketException) {
            if (action is MacCommandParser.MacAction.Sleep) sleepUnconfirmed()
            else unreachable(null)
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            MacResult.Text(
                "🔒 Mac agent certificate doesn't match the pinned " +
                    "TLS fingerprint at ${where()} — the agent's " +
                    "certificate may have rotated, it may not serve " +
                    "TLS yet, or something else answered. Check the " +
                    "fingerprint the CybermanMac agent prints and " +
                    "re-pair it in CybermanWatch Settings (Mac " +
                    "control). Nothing was sent and no plain-HTTP " +
                    "fallback was attempted. " +
                    "(${e.javaClass.simpleName})")
        } catch (e: IOException) {
            MacResult.Text(MacHttp.requestFailureMessage(where(), e))
        } catch (e: Exception) {
            MacResult.Text(
                "🖥️ Mac command failed (${e.javaClass.simpleName}). " +
                    "Check the Mac address/token in CybermanWatch.")
        }
    }

    private fun where(): String = MacHttp.displayHostPort(host, port)

    private fun unreachable(why: String?): MacResult.Text = MacResult.Text(
        "🖥️ Mac unreachable at ${where()} — same Wi-Fi? Is the " +
            "CybermanMac agent running on the Mac?" +
            (why?.let { " ($it)" } ?: ""))

    private fun sleepUnconfirmed(): MacResult.Text = MacResult.Text(
        "😴 Sleep command sent to ${where()}, but no confirmation came " +
            "back — the Mac may already be asleep.")

    // ------------------------------------------------------------ actions

    private fun doStatus(): MacResult {
        val ping = fetchJson("/api/ping")
        if (ping.map == null) {
            // A very old/newer agent might lack /api/ping but still
            // answer /api/status; try it before giving up on a 404 or
            // an unreadable ping reply. Auth errors are final.
            if (ping.code == 404 || ping.malformed) {
                val statusOnly = fetchJson("/api/status")
                if (statusOnly.map != null)
                    return MacResult.Text(
                        MacHttp.summarizeStatus(null, statusOnly.map))
            }
            return MacResult.Text(ping.errorText(host, port))
        }
        val status = fetchJson("/api/status")
        val summary = MacHttp.summarizeStatus(ping.map, status.map)
        return if (status.map != null) MacResult.Text(summary)
        else MacResult.Text(
            summary + "\n(status details unavailable — " +
                (if (status.malformed) "unreadable reply"
                 else "HTTP ${status.code}") + ")")
    }

    private fun doPower(powerAction: String): MacResult {
        val resp = postJson("/api/power", linkedMapOf("action" to powerAction))
        resp.map ?: return MacResult.Text(resp.errorText(host, port))
        val head = when (powerAction) {
            "lock" -> "🔒 Mac locked."
            "sleep" -> "😴 Mac going to sleep."
            "wake" -> "☀️ Wake sent to your Mac."
            else -> "🖥️ Mac: $powerAction done."
        }
        val note = resp.map["note"].asStr()?.trim()
        return MacResult.Text(
            if (note.isNullOrEmpty()) head else "$head\nNote: $note")
    }

    private fun doSay(text: String): MacResult {
        val resp = postJson("/api/say", linkedMapOf("text" to text))
        resp.map ?: return MacResult.Text(resp.errorText(host, port))
        val echo = if (text.length > 120) text.take(117) + "…" else text
        return MacResult.Text("🗣️ Mac said: \"$echo\"")
    }

    private fun doOpen(target: String): MacResult {
        val lower = target.lowercase(Locale.US)
        val isUrl = lower.startsWith("http://") || lower.startsWith("https://")
        // Bare domain ("example.com") almost certainly means a web page,
        // not an app literally named that; the agent only opens http(s).
        val looksLikeDomain = !isUrl && !target.contains(' ') &&
            target.matches(Regex("""[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(/\S*)?""")) &&
            target.substringBefore('/').substringAfterLast('.')
                .matches(Regex("""[A-Za-z]{2,}"""))
        val body = when {
            isUrl -> linkedMapOf<String, Any?>("url" to target)
            looksLikeDomain ->
                linkedMapOf<String, Any?>("url" to "https://$target")
            else -> linkedMapOf<String, Any?>("app" to target)
        }
        val resp = postJson("/api/open", body)
        resp.map ?: return MacResult.Text(resp.errorText(host, port))
        val what = body["url"].asStr() ?: target
        return MacResult.Text("🖥️ Opening $what on your Mac.")
    }

    private fun doClipboardGet(): MacResult {
        val resp = fetchJson("/api/clipboard")
        val map = resp.map ?: return MacResult.Text(resp.errorText(host, port))
        val text = map["text"].asStr()
            ?: return MacResult.Text(
                "📋 Mac agent answered but sent no clipboard text — " +
                    "its version may differ from what CybermanWatch expects.")
        if (text.isEmpty()) return MacResult.Text("📋 Mac clipboard is empty.")
        onClipboard?.invoke(text)
        return MacResult.Text("📋 Mac clipboard:\n" + ClipText.truncate(text))
    }

    private fun doClipboardSet(text: String): MacResult {
        val resp = postJson("/api/clipboard", linkedMapOf("text" to text))
        resp.map ?: return MacResult.Text(resp.errorText(host, port))
        onClipboard?.invoke(text)
        return MacResult.Text(
            "📋 On your Mac clipboard (${text.length} chars). Paste away.")
    }

    /**
     * Mac battery text for the 'battery' command, or null when the Mac
     * is unreachable / reports none. Never throws.
     */
    fun macBatteryText(): String? {
        if (host.isBlank() || token.isBlank() || port !in 1..65535) return null
        if (tlsFingerprint.isNotBlank() &&
            !TlsPin.isValid(tlsFingerprint)) return null
        return try {
            val resp = fetchJson("/api/status")
            resp.map?.let { MacHttp.batteryText(it["battery"]) }
        } catch (e: Exception) {
            null
        }
    }

    private fun doScreenshot(): MacResult {
        val resp = request("GET", "/api/screenshot?w=1280", null,
            READ_TIMEOUT_SCREENSHOT_MS, MAX_SCREENSHOT_BYTES)
        if (resp.code !in 200..299)
            return MacResult.Text(MacHttp.errorMessage(
                resp.code, String(resp.bytes, Charsets.UTF_8), host, port))
        val bytes = resp.bytes
        val isJpeg = bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8 &&
            (bytes[2].toInt() and 0xFF) == 0xFF
        if (!isJpeg || bytes.size < MIN_SCREENSHOT_BYTES) {
            // 200 but not a real JPEG: maybe a JSON error in disguise.
            val asText = String(bytes, Charsets.UTF_8)
            val server = MacHttp.serverError(asText)
            return MacResult.Text(
                "🖥️ Mac screenshot failed — the agent at ${where()} sent " +
                    "${bytes.size} bytes that aren't a JPEG image" +
                    (server?.let { ". Agent said: $it" } ?: ".") +
                    " Check Screen Recording permission for the agent " +
                    "on the Mac.")
        }
        val time = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        return MacResult.Photo(bytes, "🖥️ Mac screenshot — ${where()}, $time")
    }

    // --------------------------------------------------------------- HTTP

    private class JsonReply(val code: Int, val map: Map<String, Any?>?,
                            val bodyText: String, val malformed: Boolean,
                            val okFalse: Boolean = false) {
        fun errorText(host: String, port: Int): String = when {
            malformed ->
                "🖥️ Mac agent at ${MacHttp.displayHostPort(host, port)} " +
                    "sent a reply I couldn't read (malformed JSON). The " +
                    "agent version may differ from what CybermanWatch " +
                    "expects — check for a CybermanMac update."
            okFalse ->
                MacHttp.errorMessage(
                    if (code in 200..299) 500 else code, bodyText, host, port)
            else -> MacHttp.errorMessage(code, bodyText, host, port)
        }
    }

    private fun fetchJson(path: String): JsonReply =
        jsonReply(request("GET", path, null, READ_TIMEOUT_MS, MAX_JSON_BYTES))

    private fun postJson(path: String, body: Map<String, Any?>): JsonReply =
        jsonReply(request("POST", path, MiniJson.stringify(body),
            READ_TIMEOUT_MS, MAX_JSON_BYTES))

    private fun jsonReply(resp: RawReply): JsonReply {
        val text = String(resp.bytes, Charsets.UTF_8)
        if (resp.code !in 200..299) return JsonReply(resp.code, null, text, false)
        val map = try {
            MiniJson.parse(text).asMap()
        } catch (e: Exception) {
            null
        }
        if (map == null) return JsonReply(resp.code, null, text, true)
        // Tolerate a missing "ok" (version drift); honor explicit false.
        if (map["ok"] == false)
            return JsonReply(resp.code, null, text, false, okFalse = true)
        return JsonReply(resp.code, map, text, false)
    }

    private class RawReply(val code: Int, val bytes: ByteArray)

    private fun request(method: String, path: String, jsonBody: String?,
                        readTimeoutMs: Int, maxBytes: Int): RawReply {
        // Fingerprint set => https URL + pinned socket factory below;
        // blank => legacy http. No retry/downgrade path exists here.
        val url = URL(MacHttp.baseUrl(host, port, tlsFingerprint) + path)
        val conn = url.openConnection() as HttpURLConnection
        try {
            if (tlsFingerprint.isNotBlank()) {
                val https = conn as javax.net.ssl.HttpsURLConnection
                // Pinning is the trust decision (self-signed cert,
                // IP host): the TrustManager verifies the exact
                // SHA-256 fingerprint + validity in the handshake,
                // before the Authorization header is sent.
                https.sslSocketFactory =
                    TlsPin.socketFactory(tlsFingerprint)
                https.hostnameVerifier =
                    javax.net.ssl.HostnameVerifier { _, _ -> true }
            }
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Authorization", "Bearer ${token.trim()}")
            conn.setRequestProperty("Accept", "application/json, image/jpeg")
            conn.setRequestProperty("User-Agent", "CybermanWatch")
            if (jsonBody != null) {
                val payload = jsonBody.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty(
                    "Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            // -1 means whatever answered on that port isn't speaking
            // HTTP (wrong device/service), not an agent reply.
            if (code < 1)
                throw IOException("invalid HTTP response — is that " +
                    "really the CybermanMac agent?")
            val stream = if (code in 200..299) conn.inputStream
                         else conn.errorStream
            val bytes = stream?.use { input ->
                val buf = ByteArray(16 * 1024)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes)
                        throw IOException("reply too large (>${maxBytes} bytes)")
                }
                out.toByteArray()
            } ?: ByteArray(0)
            return RawReply(code, bytes)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_SCREENSHOT_MS = 20_000
        private const val MAX_JSON_BYTES = 1_000_000
        private const val MAX_SCREENSHOT_BYTES = 25_000_000
        /** A real 1280px-wide JPEG is far bigger; smaller means junk. */
        private const val MIN_SCREENSHOT_BYTES = 1_024
    }
}

/**
 * Client for Command Center's LAN endpoints (CC v1.8.2 Mac
 * camera, v2.1.9 Mac website video; port 8772). Auth is the CybermanMac pairing
 * token the phone already holds; CC compares it in constant time
 * against the Mac token in its own settings.
 *
 * Failures are never swallowed: every call returns a map, and a
 * failure map carries ok=false plus an "error" naming the exact
 * transport exception or HTTP code (auth and lockout called out
 * separately) so the dashboard shows the real reason instead of a
 * generic "unreachable". The token is trimmed like MacClient does
 * and never appears in any error text.
 */
object MacCameraLanClient {
    const val PORT = 8772
    /** ~48M chars of JSON ≈ 36MB of clip; phone clips are ~2-3MB. */
    private const val MAX_RESPONSE_CHARS = 48_000_000

    fun status(host: String, token: String, fingerprint: String): Map<String, Any?> =
        request(host, token, fingerprint, "GET", "/api/lan/maccamera/status", null)

    fun setArmed(host: String, token: String, fingerprint: String,
                 armed: Boolean): Map<String, Any?> =
        request(host, token, fingerprint, "POST", "/api/lan/maccamera/arm",
            MiniJson.stringify(linkedMapOf("armed" to armed)))

    /** Mac camera motion sensitivity (v2.1.7 / CC v1.8.7):
     *  "low"|"medium"|"high", applies live + persists on the Mac. */
    fun setSensitivity(host: String, token: String, fingerprint: String,
                       sensitivity: String): Map<String, Any?> =
        request(host, token, fingerprint, "POST", "/api/lan/maccamera/sensitivity",
            MiniJson.stringify(
                linkedMapOf("sensitivity" to sensitivity)))

    /** Mac camera capture mode (v2.1.8): "photo"|"photo_video"|"video",
     *  applies live + persists on the Mac. Status replies carry
     *  captureMode/recording in the macCamera map. */
    fun setCaptureMode(host: String, token: String, fingerprint: String,
                       captureMode: String): Map<String, Any?> =
        request(host, token, fingerprint, "POST", "/api/lan/maccamera/capture-mode",
            MiniJson.stringify(
                linkedMapOf("captureMode" to captureMode)))

    /** Live-view session; auto-expires server-side if frames stop.
     *  (Wire path keeps Command Center's /preview name.) */
    fun setLiveView(host: String, token: String, fingerprint: String,
                   on: Boolean): Map<String, Any?> =
        request(host, token, fingerprint, "POST", "/api/lan/maccamera/preview",
            MiniJson.stringify(linkedMapOf("on" to on)))

    fun frame(host: String, token: String, fingerprint: String): Map<String, Any?> =
        request(host, token, fingerprint, "GET", "/api/lan/maccamera/frame", null)

    /** Camera alert list (v2.1.4): {ok,alerts:[{name,timeUnixMs,
     *  size,source}]}. Same host normalization + token auth. */
    fun alerts(host: String, token: String, fingerprint: String,
               limit: Int = CameraAlertsLogic.MAX_ALERTS):
            Map<String, Any?> =
        request(host, token, fingerprint, "GET",
            CameraAlertsLogic.alertsPath(limit), null)

    /** One alert image (v2.1.4): {ok,name,imageBase64}. Also used
     *  with a video alert's thumbnailName for its tile. */
    fun alertImage(host: String, token: String, fingerprint: String,
                   name: String): Map<String, Any?> =
        request(host, token, fingerprint, "GET",
            CameraAlertsLogic.alertPath(name), null)

    /** One alert clip (v2.1.8): GET with an .mp4 name returns
     *  {ok,name,type:"video",videoBase64}. Longer read timeout:
     *  a 12s clip base64s to a few MB over the LAN. */
    fun alertVideo(host: String, token: String, fingerprint: String,
                   name: String): Map<String, Any?> =
        request(host, token, fingerprint, "GET",
            CameraAlertsLogic.alertPath(name), null,
            readTimeoutMs = 30_000)

    /** Delete one Mac-local alert (v2.3.2): POST
     *  /api/lan/camera/alert/delete {name,thumbnailName?} on the
     *  Mac-token-guarded LAN mux; CC removes paired files. */
    fun deleteAlert(host: String, token: String, fingerprint: String,
                    alert: CameraAlert): Map<String, Any?> {
        if (CameraAlertsLogic.remoteDeleteNames(alert).isEmpty()) {
            return failure("Invalid alert name — nothing was sent.")
        }
        val map = linkedMapOf<String, Any?>("name" to alert.name)
        alert.thumbnailName?.let { map["thumbnailName"] = it }
        return request(host, token, fingerprint, "POST",
            "/api/lan/camera/alert/delete", MiniJson.stringify(map))
    }

    /**
     * Mac website video (v2.1.9): POST /api/lan/video/mac
     * {action:play|pause|toggle|volumeUp|volumeDown|setVolume,
     * level?} -> {ok,action,frontmostApp,isBrowser,volume,method,
     * message}; errors {ok:false,error}. Same :8772 + Mac-token
     * auth as the camera routes. Unknown actions / bad levels are
     * refused here, before any request is sent.
     */
    fun videoMac(host: String, token: String, fingerprint: String, action: String,
                 level: Int? = null): Map<String, Any?> {
        val body = videoBody(action, level)
            ?: return failure(
                "Unknown Mac video action '$action' (play/pause/" +
                    "toggle/volumeUp/volumeDown/setVolume + level " +
                    "0-100). Nothing was sent.")
        return request(host, token, fingerprint, "POST", "/api/lan/video/mac",
            body, feature = "Mac-video")
    }

    /** GET /api/lan/video/mac/status ->
     *  {ok,frontmostApp,isBrowser,volume}. */
    fun videoMacStatus(host: String, token: String,
                       fingerprint: String): Map<String, Any?> =
        request(host, token, fingerprint, "GET", "/api/lan/video/mac/status",
            null, feature = "Mac-video")

    /** Validated JSON body for [videoMac], or null when the action
     *  is unknown or a setVolume level is missing/out of range.
     *  Level is only sent for setVolume. */
    internal fun videoBody(action: String, level: Int?): String? {
        val parsed = VideoAction.fromWire(action) ?: return null
        if (parsed == VideoAction.STATUS) return null
        if (parsed == VideoAction.SET_VOLUME &&
            (level == null || level !in 0..100)) return null
        val map = linkedMapOf<String, Any?>("action" to parsed.wire)
        if (parsed == VideoAction.SET_VOLUME) map["level"] = level
        return MiniJson.stringify(map)
    }

    /** Normalized request URL; embedded agent port never overrides 8772. */
    internal fun requestUrl(host: String, path: String): String {
        // TLS only (Command Center PR #3): https, pinned cert,
        // never a plain-HTTP fallback.
        val base = MacHttp.baseUrlFixedPort(host, PORT)
            .replaceFirst("http://", "https://")
        return if (base.isEmpty()) "" else base + path
    }

    internal fun authHeader(token: String): String =
        "Bearer ${token.trim()}"

    private fun failure(error: String, httpCode: Int? = null):
            Map<String, Any?> {
        val map = linkedMapOf<String, Any?>("ok" to false, "error" to error)
        if (httpCode != null) map["httpCode"] = httpCode
        return map
    }

    /** Scrub the token out of any diagnostic text, just in case. */
    private fun scrub(text: String, token: String): String {
        val t = token.trim()
        return if (t.isEmpty()) text else text.replace(t, "•••")
    }

    internal fun transportError(host: String, e: Exception,
                                token: String,
                                feature: String = "Mac-camera"): String {
        val where = MacHttp.displayHostFixedPort(host, PORT)
        val detail = e.message?.takeIf { it.isNotBlank() }
            ?.let { scrub(it, token).take(160) }
        val running = if (feature == "Mac-video")
            "Is Command Center running on your Mac (it must be " +
                "for Mac video), same Wi-Fi?"
        else "Is Command Center v1.8.2+ running on your Mac, " +
            "same Wi-Fi?"
        return "Command Center at $where didn't answer " +
            "(${e.javaClass.simpleName}" +
            (detail?.let { ": $it" } ?: "") +
            "). $running"
    }

    internal fun httpError(code: Int, body: String, host: String,
                           token: String,
                           feature: String = "Mac-camera"): String {
        val where = MacHttp.displayHostFixedPort(host, PORT)
        val server = MacHttp.serverError(body)
            ?.let { scrub(it, token) }
        val detail = server?.let { " Command Center said: $it" } ?: ""
        return when (code) {
            401, 403 -> "Command Center rejected the Mac token " +
                "(HTTP $code, auth) at $where — check the Mac token " +
                "in CybermanWatch Settings matches Command Center's " +
                "Mac token.$detail"
            429 -> "Command Center locked out $feature requests " +
                "(HTTP 429, too many failed logins) at $where — " +
                "wait a few minutes, then check the Mac token " +
                "matches.$detail"
            404 -> if (feature == "Mac-video")
                "Command Center at $where answered HTTP 404 — " +
                    "that Mac-video endpoint is missing, so " +
                    "Command Center needs the website-video " +
                    "update. Update it on your Mac.$detail"
            else "Command Center at $where answered HTTP 404 — " +
                "that Mac-camera endpoint is missing, so Command " +
                "Center is older than v1.8.2. Update it on your " +
                "Mac.$detail"
            else -> "Command Center at $where answered HTTP $code.$detail"
        }
    }

    private fun request(host: String, token: String, fingerprint: String, method: String,
                        path: String, body: String?,
                        readTimeoutMs: Int = 8_000,
                        feature: String = "Mac-camera"):
            Map<String, Any?> {
        val urlText = requestUrl(host, path)
        if (urlText.isEmpty())
            return failure("No Mac address saved — set up Mac " +
                "control in Settings first.")
        if (token.trim().isEmpty())
            return failure("No Mac token saved — set up Mac " +
                "control in Settings first.")
        if (!TlsPin.isValid(fingerprint))
            return failure("Mac camera TLS fingerprint not paired " +
                "yet — update Command Center on your Mac, note the " +
                "fingerprint it prints at startup, and enter it in " +
                "CybermanWatch Settings (Mac section). Nothing was " +
                "sent.")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlText).openConnection()
                as javax.net.ssl.HttpsURLConnection).apply {
                // Pinning is the trust decision (self-signed cert,
                // IP host): the TrustManager already verified the
                // exact fingerprint + validity in the handshake.
                sslSocketFactory = TlsPin.socketFactory(fingerprint)
                hostnameVerifier =
                    javax.net.ssl.HostnameVerifier { _, _ -> true }
                requestMethod = method
                connectTimeout = 3_000
                readTimeout = readTimeoutMs
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Authorization", authHeader(token))
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "CybermanWatch")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type",
                        "application/json; charset=utf-8")
                    setFixedLengthStreamingMode(
                        body.toByteArray(Charsets.UTF_8).size)
                }
            }
            if (body != null) conn.outputStream.use {
                it.write(body.toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code < 1) return failure(
                transportError(host,
                    IOException("invalid HTTP response"), token,
                    feature))
            val stream = if (code in 200..299) conn.inputStream
                else conn.errorStream
            // Bounded read: a clip's videoBase64 is a few MB; refuse
            // anything absurd instead of exhausting memory.
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { r ->
                val sb = StringBuilder()
                val buf = CharArray(16_384)
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    if (sb.length > MAX_RESPONSE_CHARS) {
                        return failure(
                            "Command Center sent an alert reply that " +
                                "is too large to load on the phone " +
                                "(over ${MAX_RESPONSE_CHARS / 1_000_000} MB).",
                            code)
                    }
                }
                sb.toString()
            } ?: ""
            if (code !in 200..299)
                return failure(
                    httpError(code, text, host, token, feature), code)
            val map = try {
                MiniJson.parse(text).asMap()
            } catch (e: Exception) { null }
            map ?: failure(
                "Command Center at " +
                    "${MacHttp.displayHostFixedPort(host, PORT)} " +
                    "sent a reply I couldn't read (HTTP $code, " +
                    "malformed JSON).", code)
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            failure("Mac camera certificate doesn't match the " +
                "pinned fingerprint — Command Center's certificate " +
                "may have rotated, or something else answered. " +
                "Check the fingerprint Command Center prints at " +
                "startup and re-pair it in CybermanWatch Settings " +
                "(Mac section). Nothing was sent. " +
                "(${e.javaClass.simpleName})")
        } catch (e: Exception) {
            failure(transportError(host, e, token, feature))
        } finally {
            conn?.disconnect()
        }
    }
}
