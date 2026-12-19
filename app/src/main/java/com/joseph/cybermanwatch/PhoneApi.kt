package com.joseph.cybermanwatch

import android.content.Context
import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

/**
 * Phone-side LAN HTTP API (v1.9) for Cyberman Command Center on the Mac.
 *
 * Transport only: every handler reuses the same logic the watch commands
 * use (CommandHandler / AiDotController / SmsStore / ClipHistoryStore /
 * Spark relay). No shell/terminal endpoint, ever.
 *
 * Security model: home LAN only, pinned TLS (self-signed cert in the
 * AndroidKeyStore; Command Center pins its SHA-256 fingerprint — see
 * PhoneTls), Bearer token on every request. Plain HTTP only via the
 * explicit rollback toggle in Settings, never as a silent fallback.
 * Only the token's SHA-256 hash is
 * stored; the token itself is shown once in settings. Constant-time
 * compare, failed-auth rate limit with lockout. Default OFF; runs only
 * while the bridge runs and Joseph enables it. Never port-forward :8770.
 */
object ApiAuth {
    /** 32 random bytes, hex — shown once, pasted into Command Center. */
    fun generateToken(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashToken(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Constant-time check of a presented token against the stored hash. */
    fun matches(presented: String?, storedHash: String): Boolean {
        if (presented.isNullOrBlank() || storedHash.isBlank()) return false
        val presentedHash = hashToken(presented)
        return MessageDigest.isEqual(
            presentedHash.toByteArray(Charsets.UTF_8),
            storedHash.lowercase().toByteArray(Charsets.UTF_8)
        )
    }

    fun bearerToken(authorizationHeader: String?): String? {
        val h = authorizationHeader?.trim() ?: return null
        if (!h.startsWith("Bearer ", ignoreCase = true)) return null
        return h.substring(7).trim().takeIf { it.isNotEmpty() }
    }
}

/**
 * Failed-auth limiter: [maxFails] failures inside [windowMs] locks the
 * API for [lockoutMs] (even the right token is refused, HTTP 429), so a
 * LAN brute-force gets nowhere. A success clears the failure count.
 */
class AuthLimiter(
    private val maxFails: Int = 10,
    private val windowMs: Long = 60_000,
    private val lockoutMs: Long = 5 * 60_000
) {
    private val failures = ArrayDeque<Long>()
    @Volatile private var lockedUntilMs = 0L

    @Synchronized
    fun isLocked(nowMs: Long): Boolean = nowMs < lockedUntilMs

    @Synchronized
    fun lockoutRemainingMs(nowMs: Long): Long =
        maxOf(0L, lockedUntilMs - nowMs)

    /** Records a failure; returns true if this failure triggered lockout. */
    @Synchronized
    fun recordFailure(nowMs: Long): Boolean {
        while (failures.isNotEmpty() && nowMs - failures.first() > windowMs) {
            failures.removeFirst()
        }
        failures.addLast(nowMs)
        if (failures.size >= maxFails) {
            lockedUntilMs = nowMs + lockoutMs
            failures.clear()
            return true
        }
        return false
    }

    @Synchronized
    fun recordSuccess() {
        failures.clear()
    }

    @Synchronized
    fun recentFailures(nowMs: Long): Int {
        while (failures.isNotEmpty() && nowMs - failures.first() > windowMs) {
            failures.removeFirst()
        }
        return failures.size
    }
}

/** Spark replies seen by the bridge relay loop, for API reply polling. */
object SparkReplyStore {
    private const val MAX = 50
    private const val TTL_MS = 30 * 60_000L
    private val replies = LinkedHashMap<String, Pair<String, Long>>()

    @Synchronized
    fun put(id: String, text: String, nowMs: Long = System.currentTimeMillis()) {
        replies[id] = text to nowMs
        prune(nowMs)
    }

    @Synchronized
    fun get(id: String, nowMs: Long = System.currentTimeMillis()): String? {
        prune(nowMs)
        return replies[id]?.first
    }

    private fun prune(nowMs: Long) {
        val it = replies.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.second > TTL_MS) it.remove()
        }
        while (replies.size > MAX) {
            replies.remove(replies.keys.first())
        }
    }
}

enum class ApiRoute {
    STATUS, BATTERY, RING, PHOTO, LIGHTS_STATUS, LIGHTS, MUSIC,
    TEXTS, TEXTS_THREAD, TEXTS_SEND, CLIPBOARD, CLIPS, SPARK, SPARK_REPLY,
    CAMERA_ARM, CAMERA_DISARM, CAMERA_START, CAMERA_STOP,
    CAMERA_FRAME, CAMERA_STATUS, CAMERA_SENSITIVITY, NOTIFY,
    CAMERA_CAPTURE_MODE, CAMERA_ALERTS, CAMERA_ALERT,
    CAMERA_ALERT_DELETE,
    MUSIC_NOWPLAYING, VIDEO, VIDEO_NOWPLAYING
}

/**
 * Pure routing/validation. Command Center POSTs every action (including
 * reads like battery/texts), so read endpoints accept GET and POST;
 * state-changing endpoints are POST-only. Anything else — /api/shell
 * included — does not exist.
 */
object ApiRoutes {
    fun resolve(method: String, path: String): ApiRoute? {
        val m = method.uppercase()
        val read = m == "GET" || m == "POST"
        val write = m == "POST"
        // v2.3.1: DELETE /api/camera/alerts/<name> deletes one
        // phone-local alert (photo+video+thumbnail). Any non-empty
        // remainder routes here so a bad/traversal name gets the
        // handler's 400, not a misleading 404. Token auth already
        // ran upstream, same as GET /api/camera/alerts.
        if (path.startsWith(ALERT_DELETE_PREFIX)) {
            return if (m == "DELETE" &&
                path.length > ALERT_DELETE_PREFIX.length)
                ApiRoute.CAMERA_ALERT_DELETE else null
        }
        return when (path) {
            "/api/status" -> if (read) ApiRoute.STATUS else null
            "/api/battery" -> if (read) ApiRoute.BATTERY else null
            "/api/ring" -> if (write) ApiRoute.RING else null
            "/api/photo" -> if (write) ApiRoute.PHOTO else null
            "/api/lights/status" -> if (read) ApiRoute.LIGHTS_STATUS else null
            "/api/lights" -> if (write) ApiRoute.LIGHTS else null
            "/api/music" -> if (write) ApiRoute.MUSIC else null
            "/api/texts" -> if (read) ApiRoute.TEXTS else null
            "/api/texts/thread" -> if (read) ApiRoute.TEXTS_THREAD else null
            "/api/texts/send" -> if (write) ApiRoute.TEXTS_SEND else null
            "/api/clipboard" -> if (write) ApiRoute.CLIPBOARD else null
            "/api/clips" -> if (read) ApiRoute.CLIPS else null
            "/api/spark" -> if (write) ApiRoute.SPARK else null
            "/api/spark/reply" -> if (read) ApiRoute.SPARK_REPLY else null
            // Security camera (v2.0): arm/disarm motion alerts,
            // start/stop live view, poll latest frame, status.
            "/api/camera/arm" -> if (write) ApiRoute.CAMERA_ARM else null
            "/api/camera/disarm" -> if (write) ApiRoute.CAMERA_DISARM else null
            "/api/camera/start" -> if (write) ApiRoute.CAMERA_START else null
            "/api/camera/stop" -> if (write) ApiRoute.CAMERA_STOP else null
            "/api/camera/frame" -> if (read) ApiRoute.CAMERA_FRAME else null
            "/api/camera/status" -> if (read) ApiRoute.CAMERA_STATUS else null
            // v2.1.7: standalone sensitivity (no re-arm needed).
            "/api/camera/sensitivity" ->
                if (write) ApiRoute.CAMERA_SENSITIVITY else null
            // v2.1.8: capture mode + phone-local alert list/file.
            "/api/camera/capture-mode" ->
                if (write) ApiRoute.CAMERA_CAPTURE_MODE else null
            "/api/camera/alerts" ->
                if (read) ApiRoute.CAMERA_ALERTS else null
            "/api/camera/alert" ->
                if (read) ApiRoute.CAMERA_ALERT else null
            // Mac-camera alert -> paired Telegram chat (watch buzz).
            "/api/notify" -> if (write) ApiRoute.NOTIFY else null
            "/api/music/nowplaying" ->
                if (read) ApiRoute.MUSIC_NOWPLAYING else null
            // Website video (v2.1.9): control is POST-only, the
            // browser-session snapshot is a read (GET or POST).
            "/api/video" -> if (write) ApiRoute.VIDEO else null
            "/api/video/nowplaying", "/api/video/status" ->
                if (read) ApiRoute.VIDEO_NOWPLAYING else null
            else -> null
        }
    }

    const val ALERT_DELETE_PREFIX = "/api/camera/alerts/"

    /**
     * The alert name from a DELETE /api/camera/alerts/<name>
     * path, percent-decoded ("+" stays a literal plus in a path
     * segment). Null when the path isn't that shape; the decoded
     * name still goes through strict validation in the handler,
     * so %2e%2e%2f traversal decodes and then fails with 400.
     */
    fun alertDeleteName(path: String): String? {
        if (!path.startsWith(ALERT_DELETE_PREFIX)) return null
        val raw = path.removePrefix(ALERT_DELETE_PREFIX)
        if (raw.isEmpty()) return null
        return try {
            java.net.URLDecoder.decode(
                raw.replace("+", "%2B"), "UTF-8")
        } catch (e: Exception) {
            raw // bad %-escape: validation will refuse it
        }
    }

    /**
     * SMS send gate: refuses unless the body carries confirmed:true
     * (Command Center's confirm dialog sets it; the phone re-checks).
     * Returns an error message, or null when the send may proceed.
     */
    fun textsSendError(body: Map<String, Any?>): String? {
        if (body["confirmed"] != true) {
            return "refused: texts/send requires confirmed:true " +
                "(nothing was sent)"
        }
        if (body["to"].asStr().isNullOrBlank()) return "missing 'to'"
        if (body["message"].asStr().isNullOrBlank()) return "missing 'message'"
        return null
    }

    /**
     * Strict sensitivity from an API body (v2.1.7): only
     * low/medium/high (any case) pass; missing or bogus -> null
     * so the handler 400s. Sensitivity.parse would silently
     * default bogus input to MEDIUM — wrong for an API.
     */
    fun sensitivityArg(body: Map<String, Any?>): Sensitivity? =
        Sensitivity.parseStrict(body["sensitivity"].asStr())

    /**
     * Strict capture mode from an API body (v2.1.8): only
     * photo/photo_video/video pass; missing or bogus -> null so
     * the handler 400s instead of silently defaulting.
     */
    fun captureModeArg(body: Map<String, Any?>): CaptureMode? =
        CaptureMode.parseStrict(body["captureMode"].asStr())

    /** Maps a lights body to the proven watch-command argument. */
    fun lightsArg(body: Map<String, Any?>): String? {
        body["percent"].asInt()?.let {
            return if (it in 1..100) it.toString() else null
        }
        body["kelvin"].asInt()?.let {
            return if (it in 1000..10000) "${it}k" else null
        }
        body["color"].asStr()?.let {
            val c = DictationText.structuredArg(it)
            return if (c in LightCommandParser.COLORS) c else null
        }
        val action = body["action"].asStr()?.let {
            DictationText.structuredArg(it)
        } ?: return null
        return when (action) {
            "on", "off", "movie", "night", "focus", "bright",
            "sunrise", "party", "warm", "cool", "status" -> action
            in LightCommandParser.COLORS -> action
            else -> null
        }
    }

    /** Maps a music body to a watch command, or null if unknown. */
    fun musicCommand(body: Map<String, Any?>): ParsedCommand? {
        val action = body["action"].asStr()?.trim()?.lowercase() ?: return null
        return when (action) {
            "playpause", "toggle" -> ParsedCommand(Command.TOGGLE)
            "play" -> ParsedCommand(Command.PLAY)
            "pause" -> ParsedCommand(Command.PAUSE)
            "next", "skip" -> ParsedCommand(Command.NEXT)
            "previous", "prev", "back" -> ParsedCommand(Command.PREV)
            "replay", "restart" -> ParsedCommand(Command.REPLAY)
            "setvolume", "volume" -> {
                val pct = (body["level"] as? Number)?.toInt()
                    ?: body["level"].asStr()?.toIntOrNull()
                if (pct == null || pct !in 0..100) null
                else ParsedCommand(Command.VOL_SET, pct.toString())
            }
            "volumeup", "volup", "volume+" -> ParsedCommand(Command.VOL_UP)
            "volumedown", "voldown", "volume-" -> ParsedCommand(Command.VOL_DOWN)
            "playsearch", "playartist" -> {
                val query = body["query"].asStr()?.trim()
                if (query.isNullOrBlank()) null
                else ParsedCommand(Command.PLAY_SEARCH, query)
            }
            else -> null
        }
    }

    /**
     * Strict website-video body (v2.1.9): only
     * play/pause/toggle/volumeUp/volumeDown/setVolume pass
     * (case-insensitive); setVolume needs a level 0-100. Anything
     * else -> null so the handler 400s instead of guessing.
     * Routes through the proven watch command (Command.VIDEO).
     */
    fun videoCommand(body: Map<String, Any?>): ParsedCommand? {
        val action = VideoAction.fromWire(body["action"].asStr())
            ?: return null
        if (action == VideoAction.STATUS) return null
        val level = if (action == VideoAction.SET_VOLUME) {
            val pct = (body["level"] as? Number)?.toInt()
                ?: body["level"].asStr()?.toIntOrNull()
            if (pct == null || pct !in 0..100) return null
            pct
        } else null
        return ParsedCommand(
            Command.VIDEO,
            VideoCommandParse.canonicalArg(action, level))
    }

    /** Parses a "• Name: on, 100%, 3000K" bulb status line. */
    fun parseBulbStatus(text: String): Map<String, Any?> {
        val line = text.lineSequence()
            .firstOrNull { it.trimStart().startsWith("•") } ?: return emptyMap()
        val state = line.substringAfter(":", "").trim().lowercase()
        val out = LinkedHashMap<String, Any?>()
        out["on"] = when {
            state.startsWith("on") -> true
            state.startsWith("off") -> false
            else -> null
        }
        Regex("""(\d+)%""").find(state)?.let {
            out["percent"] = it.groupValues[1].toIntOrNull()
        }
        Regex("""(\d+)k""").find(state)?.let {
            out["kelvin"] = it.groupValues[1].toIntOrNull()
        }
        return out
    }
}

data class ApiResponse(
    val code: Int,
    val contentType: String,
    val body: ByteArray,
    /** Extra response headers (e.g. Content-Range for 206). */
    val extraHeaders: Map<String, String> = emptyMap()
) {
    companion object {
        fun json(code: Int, value: Map<String, Any?>): ApiResponse =
            ApiResponse(
                code, "application/json",
                MiniJson.stringify(value).toByteArray(Charsets.UTF_8)
            )

        fun error(code: Int, message: String): ApiResponse =
            json(code, linkedMapOf("ok" to false, "error" to message))
    }
}

/** Endpoint handlers; every one reuses existing watch-command logic. */
object PhoneApiDispatch {
    // No hardcoded version: status reports the real installed
    // package version (AppVersion) so Command Center's label
    // can't go stale (it sat at 2.0.0 through v2.1.3).

    private val notifyLimiter = NotifyLimiter()

    fun dispatch(
        context: Context,
        handler: CommandHandler,
        method: String,
        path: String,
        query: Map<String, String>,
        body: Map<String, Any?>,
        rangeHeader: String? = null
    ): ApiResponse {
        val route = ApiRoutes.resolve(method, path)
            ?: return ApiResponse.error(404, "no such endpoint: $method $path")
        return try {
            when (route) {
                ApiRoute.STATUS -> status(context, handler)
                ApiRoute.BATTERY -> battery(context)
                ApiRoute.RING -> {
                    val text = synchronized(handler) {
                        handler.execute(ParsedCommand(Command.RING))
                    }
                    ApiResponse.json(200, linkedMapOf(
                        "ok" to true, "message" to text))
                }
                ApiRoute.PHOTO -> photo(handler, body)
                ApiRoute.LIGHTS_STATUS -> lightsStatus(context)
                ApiRoute.LIGHTS -> lights(context, body)
                ApiRoute.MUSIC -> music(handler, body)
                ApiRoute.TEXTS -> texts(context, query, body)
                ApiRoute.TEXTS_THREAD -> textsThread(context, query, body)
                ApiRoute.TEXTS_SEND -> textsSend(context, body)
                ApiRoute.CLIPBOARD -> clipboard(context, body)
                ApiRoute.CLIPS -> clips(context, query, body)
                ApiRoute.SPARK -> spark(context, body)
                ApiRoute.SPARK_REPLY -> sparkReply(query, body)
                ApiRoute.CAMERA_ARM -> cameraArm(context, handler, body)
                ApiRoute.CAMERA_DISARM -> cameraDisarm(context)
                ApiRoute.CAMERA_START -> cameraStart(context, handler, body)
                ApiRoute.CAMERA_STOP -> {
                    SecurityCamera.stopLive()
                    cameraStatusResponse()
                }
                ApiRoute.CAMERA_FRAME -> cameraFrame()
                ApiRoute.CAMERA_STATUS -> cameraStatusResponse()
                ApiRoute.CAMERA_SENSITIVITY ->
                    cameraSensitivity(context, body)
                ApiRoute.CAMERA_CAPTURE_MODE ->
                    cameraCaptureMode(context, body)
                ApiRoute.CAMERA_ALERTS -> ApiResponse.json(200,
                    linkedMapOf<String, Any?>(
                        "ok" to true,
                        "alerts" to CameraAlertsLogic.alertWireMaps(
                            SecurityCamera.localAlerts(context))))
                ApiRoute.CAMERA_ALERT ->
                    cameraAlertFile(context, query, body, rangeHeader)
                ApiRoute.CAMERA_ALERT_DELETE ->
                    cameraAlertDelete(context, path)
                ApiRoute.NOTIFY -> notify(context, body)
                ApiRoute.MUSIC_NOWPLAYING -> ApiResponse.json(200,
                    linkedMapOf<String, Any?>(
                        "ok" to true,
                        "nowPlaying" to handler.nowPlayingMap(includeArt = true)))
                ApiRoute.VIDEO -> video(handler, body)
                ApiRoute.VIDEO_NOWPLAYING -> ApiResponse.json(200,
                    linkedMapOf<String, Any?>(
                        "ok" to true,
                        "nowPlaying" to
                            handler.nowPlayingMap(includeArt = false)))
            }
        } catch (e: Exception) {
            ApiResponse.error(500,
                "phone API failed (${e.javaClass.simpleName})")
        }
    }

    private fun status(context: Context, handler: CommandHandler): ApiResponse {
        val batt = PhoneBattery.read(context)
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "version" to AppVersion.versionName(context),
            "battery" to linkedMapOf<String, Any?>(
                "percent" to batt.levelPct,
                "charging" to batt.charging
            ),
            "bridgeRunning" to BridgeService.isRunning,
            "notificationAccess" to (BridgeNotificationListener.instance != null),
            "cameraGranted" to CameraCapture.hasPermission(context),
            "smsGranted" to (SmsStore.canSend(context) &&
                SmsStore.canRead(context)),
            "api" to linkedMapOf<String, Any?>(
                "running" to PhoneApi.isRunning,
                "tls" to PhoneApi.isTls,
                "address" to PhoneApi.boundAddress,
                "lockout" to PhoneApi.lockoutText()
            ),
            "camera" to cameraStatusMap(),
            "nowPlaying" to handler.nowPlayingMap(includeArt = false)
        ))
    }

    private fun battery(context: Context): ApiResponse {
        val batt = PhoneBattery.read(context)
        val prefs = Prefs(context)
        val macText = if (prefs.isMacConfigured()) {
            try {
                MacClient(prefs.macHost, prefs.macPort, prefs.macToken,
                    prefs.macAgentTlsFingerprint)
                    .macBatteryText()
            } catch (e: Exception) {
                null
            }
        } else null
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "percent" to batt.levelPct,
            "charging" to batt.charging,
            "macBattery" to macText
        ))
    }

    private fun photo(handler: CommandHandler, body: Map<String, Any?>): ApiResponse {
        val front = body["front"] == true
        val jpeg = try {
            synchronized(handler) { handler.capturePhotoBytes(front) }
        } catch (e: Exception) {
            return ApiResponse.error(400,
                e.message ?: "photo failed (${e.javaClass.simpleName})")
        }
        // Default: raw JPEG bytes (spec). Command Center asks for
        // format:"json" so its JSON client can display the shot.
        return if (body["format"].asStr() == "json") {
            ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to true,
                "front" to front,
                "photoBase64" to Base64.encodeToString(jpeg, Base64.NO_WRAP)
            ))
        } else {
            ApiResponse(200, "image/jpeg", jpeg)
        }
    }

    private fun lightsStatus(context: Context): ApiResponse {
        val text = AiDotController(context).execute("status")
        val parsed = ApiRoutes.parseBulbStatus(text)
        val ok = parsed.isNotEmpty()
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to ok,
            "on" to parsed["on"],
            "percent" to parsed["percent"],
            "kelvin" to parsed["kelvin"],
            "scene" to LightScheduler.sceneRunning(),
            "timer" to LightScheduler.timerStatus(context),
            "text" to text
        ))
    }

    private fun lights(context: Context, body: Map<String, Any?>): ApiResponse {
        val arg = ApiRoutes.lightsArg(body)
            ?: return ApiResponse.error(400,
                "unknown lights action (on/off/movie/night/focus/" +
                    "sunrise/party/warm/cool, percent, kelvin, color)")
        val text = AiDotController(context).execute(arg)
        val failed = text.contains("isn't set up") ||
            text.contains("Couldn't reach") ||
            text.contains("Usage:")
        return if (failed) {
            ApiResponse.json(400, linkedMapOf<String, Any?>(
                "ok" to false, "error" to text, "state" to text))
        } else {
            ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to true, "state" to text))
        }
    }

    private fun music(handler: CommandHandler, body: Map<String, Any?>): ApiResponse {
        val command = ApiRoutes.musicCommand(body)
            ?: return ApiResponse.error(400,
                "unknown music action (playpause/play/pause/next/" +
                    "previous/replay/volumeUp/volumeDown/setVolume + level/playSearch + query)")
        val text = synchronized(handler) { handler.execute(command) }
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "message" to text,
            "nowPlaying" to handler.nowPlayingTitle()
        ))
    }

    private fun video(handler: CommandHandler,
                      body: Map<String, Any?>): ApiResponse {
        val command = ApiRoutes.videoCommand(body)
            ?: return ApiResponse.error(400,
                "unknown video action (play/pause/toggle/" +
                    "volumeUp/volumeDown/setVolume + level 0-100)")
        val text = synchronized(handler) { handler.execute(command) }
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "message" to text,
            "nowPlaying" to handler.nowPlayingMap(includeArt = false)
        ))
    }

    private fun smsItemsJson(items: List<SmsItem>): List<Map<String, Any?>> =
        items.map {
            linkedMapOf<String, Any?>(
                "from" to it.senderLabel,
                "at" to it.timeLabel,
                "body" to it.body,
                "outgoing" to it.outgoing,
                // Exact address so dashboards can reply to this
                // sender; UIs display from/masked, never log it.
                "address" to it.address,
                "masked" to SmsText.mask(it.address),
                "replyable" to SmsReply.replyable(it.address),
                "replyDisabledReason" to (SmsReply.disabledReason(it.address) ?: "")
            )
        }

    private fun texts(
        context: Context,
        query: Map<String, String>,
        body: Map<String, Any?>
    ): ApiResponse {
        if (!SmsStore.canRead(context)) {
            return ApiResponse.error(400,
                "SMS permission not granted yet. " + SmsStore.permissionHint())
        }
        val limit = (query["limit"]?.toIntOrNull()
            ?: body["limit"].asInt() ?: 5).coerceIn(1, 20)
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "messages" to smsItemsJson(SmsStore.latestInbox(context, limit))
        ))
    }

    /** Resolves a name/number to one candidate, choices, or an error. */
    private sealed class Target {
        data class One(val candidate: SmsCandidate) : Target()
        data class Ambiguous(val candidates: List<SmsCandidate>) : Target()
        data class None(val message: String) : Target()
    }

    private fun resolveTarget(context: Context, to: String): Target {
        val trimmed = to.trim()
        val digits = SmsText.digits(trimmed)
        val looksLikeNumber = digits.length >= 3 &&
            trimmed.all { it.isDigit() || it in "+()-. " }
        val contacts = SmsStore.contacts(context)
        if (looksLikeNumber) {
            val found = contacts.firstOrNull {
                SmsText.sameNumber(it.number, trimmed)
            }
            return Target.One(
                found ?: SmsCandidate(SmsStore.nameFor(context, trimmed), trimmed))
        }
        return when (val r = ContactMatcher.resolve(contacts, trimmed)) {
            is ContactMatcher.Resolution.One -> Target.One(r.candidate)
            is ContactMatcher.Resolution.Ambiguous -> Target.Ambiguous(r.candidates)
            ContactMatcher.Resolution.None -> Target.None(
                if (!SmsStore.canContacts(context))
                    "contacts access isn't granted, so names can't be " +
                        "looked up — use a number. " + SmsStore.permissionHint()
                else "no contact matching \"$trimmed\"")
        }
    }

    private fun choicesJson(candidates: List<SmsCandidate>) =
        candidates.map {
            linkedMapOf<String, Any?>("name" to it.name, "masked" to it.masked)
        }

    private fun textsThread(
        context: Context,
        query: Map<String, String>,
        body: Map<String, Any?>
    ): ApiResponse {
        if (!SmsStore.canRead(context)) {
            return ApiResponse.error(400,
                "SMS permission not granted yet. " + SmsStore.permissionHint())
        }
        val name = query["name"] ?: body["name"].asStr()
            ?: return ApiResponse.error(400, "missing 'name'")
        return when (val target = resolveTarget(context, name)) {
            is Target.One -> ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to true,
                "with" to target.candidate.name,
                "messages" to smsItemsJson(
                    SmsStore.thread(context, target.candidate))
            ))
            is Target.Ambiguous -> ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to false,
                "error" to "more than one match for \"$name\"",
                "choices" to choicesJson(target.candidates)
            ))
            is Target.None -> ApiResponse.error(400, target.message)
        }
    }

    private fun textsSend(context: Context, body: Map<String, Any?>): ApiResponse {
        // Confirmation gate first: nothing sends without confirmed:true.
        ApiRoutes.textsSendError(body)?.let {
            return ApiResponse.error(400, it)
        }
        if (!SmsStore.canSend(context)) {
            return ApiResponse.error(400,
                "SMS permission not granted yet. " + SmsStore.permissionHint())
        }
        val to = body["to"].asStr()!!.trim()
        val message = body["message"].asStr()!!
        return when (val target = resolveTarget(context, to)) {
            is Target.One -> try {
                val parts = SmsStore.send(context, target.candidate, message)
                ApiResponse.json(200, linkedMapOf<String, Any?>(
                    "ok" to true,
                    "sentTo" to target.candidate.name,
                    "masked" to target.candidate.masked,
                    "parts" to parts
                ))
            } catch (e: Exception) {
                ApiResponse.error(400,
                    "text failed to queue (${e.javaClass.simpleName}); " +
                        "check the phone has signal")
            }
            is Target.Ambiguous -> ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to false,
                "error" to "more than one match for \"$to\" — nothing sent",
                "choices" to choicesJson(target.candidates)
            ))
            is Target.None -> ApiResponse.error(400, target.message)
        }
    }

    private fun clipboard(context: Context, body: Map<String, Any?>): ApiResponse {
        val text = body["text"] as? String
            ?: return ApiResponse.error(400, "missing 'text'")
        if (text.isEmpty()) return ApiResponse.error(400, "empty 'text'")
        return if (PhoneClipboard.set(context, text)) {
            ClipHistoryStore.record(context, text, ClipSource.PHONE)
            ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to true, "chars" to text.length))
        } else {
            ApiResponse.error(400,
                "couldn't set the phone clipboard (try with phone unlocked)")
        }
    }

    private fun clips(
        context: Context,
        query: Map<String, String>,
        body: Map<String, Any?>
    ): ApiResponse {
        val q = query["q"] ?: body["q"].asStr() ?: ""
        val results = ClipHistoryLogic.search(ClipHistoryStore.load(context), q)
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "clips" to results.map { (number, entry) ->
                linkedMapOf<String, Any?>(
                    "number" to number,
                    "text" to entry.text,
                    "source" to entry.source.label,
                    "atMs" to entry.atMs
                )
            }
        ))
    }

    private fun spark(context: Context, body: Map<String, Any?>): ApiResponse {
        val message = body["message"].asStr()?.trim()
        if (message.isNullOrBlank()) {
            return ApiResponse.error(400, "missing 'message'")
        }
        val prefs = Prefs(context)
        val topic = prefs.relayTopic
        if (!RelayTopic.isValid(topic)) {
            return ApiResponse.error(400,
                "Spark relay isn't set up yet — open CybermanWatch, " +
                    "'Talk to Spark', create the relay topic and give it to Spark")
        }
        val id = RelayCodec.newId()
        return if (RelayClient(topic).sendToSpark(message, id)) {
            ApiResponse.json(200, linkedMapOf<String, Any?>(
                "ok" to true, "id" to id))
        } else {
            ApiResponse.error(400,
                "couldn't reach the relay (ntfy.envs.net); " +
                    "check the phone's internet")
        }
    }

    // --- Security camera (v2.0) ---

    private fun cameraStatusMap(): Map<String, Any?> {
        val s = SecurityCamera.status()
        return linkedMapOf<String, Any?>(
            "armed" to s.armed,
            "live" to s.live,
            "front" to s.front,
            "armedFront" to s.armedFront,
            "liveFront" to s.liveFront,
            "liveFacing" to if (s.liveFront) "front" else "rear",
            "armedFacing" to if (s.armedFront) "front" else "rear",
            "motionPaused" to s.motionPaused,
            "sensitivity" to s.sensitivity.name.lowercase(),
            "captureMode" to s.captureMode.wire,
            "recording" to s.recording,
            "lastVideoNote" to s.lastVideoNote,
            "sessionRunning" to s.sessionRunning,
            "arming" to s.arming,
            "lastFrameAtMs" to s.lastFrameAtMs,
            "lastMotionAtMs" to s.lastMotionAtMs,
            "alertCount" to s.alertCount,
            "lastError" to s.lastError,
            "lastAlertNote" to s.lastAlertNote,
            "frameAtMs" to SecurityCamera.frameAtMs(),
            "frameSeq" to SecurityCamera.frameSeq()
        )
    }

    private fun cameraStatusResponse(): ApiResponse =
        ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true, "camera" to cameraStatusMap()))

    private fun cameraArm(
        context: Context, handler: CommandHandler, body: Map<String, Any?>
    ): ApiResponse {
        val front = body["front"] == true
        val sens = body["sensitivity"].asStr()?.let { Sensitivity.parse(it) }
        try { handler.beforePhoto?.invoke() } catch (e: Exception) { }
        val err = SecurityCamera.arm(context, front, sens)
        return if (err != null) ApiResponse.error(400, err)
        else cameraStatusResponse()
    }

    /**
     * POST /api/camera/sensitivity {"sensitivity":"low|medium|high"}
     * (v2.1.7): applies live + persists via
     * SecurityCamera.setSensitivity, armed or not. Invalid or
     * missing value -> 400, nothing changed.
     */
    private fun cameraSensitivity(
        context: Context, body: Map<String, Any?>
    ): ApiResponse {
        val sens = ApiRoutes.sensitivityArg(body)
            ?: return ApiResponse.error(400,
                "sensitivity must be \"low\", \"medium\", or \"high\"")
        SecurityCamera.setSensitivity(context, sens)
        return cameraStatusResponse()
    }

    /**
     * POST /api/camera/capture-mode
     * {"captureMode":"photo"|"photo_video"|"video"} (v2.1.8):
     * applies live + persists via SecurityCamera.setCaptureMode,
     * armed or not. Invalid or missing value -> 400.
     */
    private fun cameraCaptureMode(
        context: Context, body: Map<String, Any?>
    ): ApiResponse {
        val mode = ApiRoutes.captureModeArg(body)
            ?: return ApiResponse.error(400,
                "captureMode must be \"photo\", \"photo_video\", " +
                    "or \"video\"")
        SecurityCamera.setCaptureMode(context, mode)
        return cameraStatusResponse()
    }

    /**
     * GET /api/camera/alert?name=cyberman-motion-...jpg|.mp4
     * (v2.1.8): raw bytes of one phone-local alert file (a paired
     * jpg / -thumb.jpg name is allowed so CC can fetch thumbnails).
     * Strict basename validation, size caps (jpg 8MB, mp4 32MB),
     * Range support (206) so CC can proxy/seek video.
     */
    private fun cameraAlertFile(
        context: Context,
        query: Map<String, String>,
        body: Map<String, Any?>,
        rangeHeader: String?
    ): ApiResponse {
        val rawName = query["name"] ?: body["name"].asStr()
        val name = CameraAlertsLogic.validLocalAlertName(rawName)
            ?: return ApiResponse.error(400,
                "name must be a cyberman-motion-*.jpg or .mp4 file name")
        val dir = SecurityCamera.alertsDir(context)
        val file = java.io.File(dir, name)
        // Belt and braces: resolved path must stay in the alerts dir.
        val canonicalDir = dir.canonicalPath
        if (!file.canonicalPath.startsWith(canonicalDir + java.io.File.separator)) {
            return ApiResponse.error(400, "invalid alert name")
        }
        if (!file.isFile) {
            return ApiResponse.error(404, "no such alert file: $name")
        }
        val total = file.length()
        val cap = CameraAlertsLogic.localAlertCapBytes(name)
        if (total > cap) {
            return ApiResponse.error(413,
                "alert file too large (${total} bytes, cap $cap)")
        }
        val contentType = if (CameraAlertsLogic.isVideoName(name)) {
            "video/mp4"
        } else "image/jpeg"
        if (CameraAlertsLogic.rangeUnsatisfiable(rangeHeader, total)) {
            return ApiResponse(416, "application/json",
                MiniJson.stringify(linkedMapOf<String, Any?>(
                    "ok" to false,
                    "error" to "range not satisfiable"))
                    .toByteArray(Charsets.UTF_8),
                mapOf("Content-Range" to "bytes */$total",
                    "Accept-Ranges" to "bytes"))
        }
        val range = CameraAlertsLogic.parseRange(rangeHeader, total)
        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1)
        val length = if (total == 0L) 0 else (end - start + 1).toInt()
        val bytes = ByteArray(length)
        if (length > 0) {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                raf.readFully(bytes)
            }
        }
        val headers = mutableMapOf("Accept-Ranges" to "bytes")
        if (range != null) {
            headers["Content-Range"] = "bytes $start-$end/$total"
        }
        return ApiResponse(
            if (range != null) 206 else 200, contentType, bytes, headers)
    }

    /**
     * DELETE /api/camera/alerts/<name> (v2.3.1): deletes that
     * phone-local alert's photo+video+thumbnail files. Same
     * bearer-token auth + lockout as every endpoint (applied
     * before routing, so no/bad token is 401). Invalid or
     * traversal name -> 400, nothing deleted; valid name with
     * no files on the phone -> 404; success -> 200 JSON with
     * the deleted file names.
     */
    private fun cameraAlertDelete(
        context: Context, path: String
    ): ApiResponse {
        val name = ApiRoutes.alertDeleteName(path)
        val result = SecurityCamera.deleteLocalAlert(context, name)
            ?: return ApiResponse.error(400,
                "name must be a cyberman-motion-*.jpg or .mp4 " +
                    "file name")
        if (result.deleted.isEmpty() && result.failed.isEmpty()) {
            return ApiResponse.error(404,
                "no such alert file: $name")
        }
        if (result.failed.isNotEmpty()) {
            return ApiResponse.json(500, linkedMapOf<String, Any?>(
                "ok" to false,
                "error" to "could not delete: " +
                    result.failed.joinToString(", "),
                "name" to name,
                "deleted" to result.deleted,
                "failed" to result.failed))
        }
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "name" to name,
            "deleted" to result.deleted))
    }

    private fun cameraDisarm(context: Context): ApiResponse {
        SecurityCamera.disarm(context)
        return cameraStatusResponse()
    }

    private fun cameraStart(
        context: Context, handler: CommandHandler, body: Map<String, Any?>
    ): ApiResponse {
        // Accept {"facing":"front"|"rear"} or legacy {"front":bool}.
        // Live facing never changes the armed facing (v2.0.3).
        val facingRaw = body["facing"].asStr()
        val front = if (facingRaw != null) {
            LiveFacingPolicy.parseFacing(facingRaw)
                ?: return ApiResponse.error(400,
                    "facing must be \"front\" or \"rear\"")
        } else body["front"] == true
        try { handler.beforePhoto?.invoke() } catch (e: Exception) { }
        val err = SecurityCamera.startLive(context, front)
        return if (err != null) ApiResponse.error(400, err)
        else cameraStatusResponse()
    }

    private fun cameraFrame(): ApiResponse {
        val s = SecurityCamera.status()
        if (!s.sessionRunning) {
            return ApiResponse.error(409,
                "camera is off — start live view or arm it first")
        }
        val jpeg = SecurityCamera.frameJpeg()
            ?: return ApiResponse.error(409,
                "no frame yet — camera just started, poll again")
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "frameBase64" to Base64.encodeToString(jpeg, Base64.NO_WRAP),
            "frameAtMs" to SecurityCamera.frameAtMs(),
            "frameSeq" to SecurityCamera.frameSeq(),
            "camera" to cameraStatusMap()
        ))
    }

    /**
     * POST /api/notify {text, photoBase64?, caption?}: forwards to
     * the paired Telegram chat so a Mac-camera motion alert buzzes
     * the watch. Token auth + lockout already applied upstream;
     * rate-limited here so a stuck caller can't spam.
     */
    private fun notify(context: Context, body: Map<String, Any?>): ApiResponse {
        NotifyValidation.error(body)?.let {
            return ApiResponse.error(400, it)
        }
        if (!notifyLimiter.allow(System.currentTimeMillis())) {
            return ApiResponse.error(429,
                "notify rate limit — max 6 alerts/minute")
        }
        val prefs = Prefs(context)
        if (!prefs.isConfigured()) {
            return ApiResponse.error(400,
                "bot not configured on the phone — pair CybermanWatch first")
        }
        val text = body["text"].asStr()?.trim()
        val caption = body["caption"].asStr()?.trim() ?: text
        val photoB64 = body["photoBase64"].asStr()?.trim()
        val api = TelegramApi(prefs.botToken)
        var sentPhoto = false
        if (!photoB64.isNullOrEmpty()) {
            val jpeg = try {
                Base64.decode(photoB64, Base64.DEFAULT)
            } catch (e: Exception) {
                return ApiResponse.error(400, "photoBase64 is not valid base64")
            }
            sentPhoto = api.sendPhoto(prefs.chatId, jpeg, caption.orEmpty())
            if (!sentPhoto && text.isNullOrEmpty()) {
                return ApiResponse.error(502,
                    "Telegram sendPhoto failed: ${api.lastError}")
            }
        }
        var sentText = false
        if (!sentPhoto && !text.isNullOrEmpty()) {
            sentText = api.sendMessage(prefs.chatId, text)
            if (!sentText) {
                return ApiResponse.error(502,
                    "Telegram send failed: ${api.lastError}")
            }
        }
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true, "sentPhoto" to sentPhoto, "sentText" to sentText))
    }

    private fun sparkReply(
        query: Map<String, String>,
        body: Map<String, Any?>
    ): ApiResponse {
        val id = query["id"] ?: body["id"].asStr()
            ?: return ApiResponse.error(400, "missing 'id'")
        val text = SparkReplyStore.get(id)
        return ApiResponse.json(200, linkedMapOf<String, Any?>(
            "ok" to true,
            "ready" to (text != null),
            "text" to text
        ))
    }
}

/**
 * The LAN HTTP server itself. Lifecycle: BridgeService registers its
 * CommandHandler and calls [refresh] on start; settings toggle/token
 * changes call [refresh] too; bridge destroy stops it. Port-busy or any
 * bind failure is recorded in [lastError] and surfaced — never a crash.
 */
object PhoneApi {
    const val PORT = 8770
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 64 * 1024
    // /api/notify carries a base64 JPEG snapshot (Mac camera alert).
    private const val MAX_NOTIFY_BODY_BYTES = 5 * 1024 * 1024

    @Volatile var isRunning: Boolean = false
        private set
    /** True when the running server is TLS; false = rollback HTTP. */
    @Volatile var isTls: Boolean = false
        private set
    @Volatile var boundAddress: String? = null
        private set
    @Volatile var lastError: String? = null
        private set

    private val limiter = AuthLimiter()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var handlerRef: CommandHandler? = null
    @Volatile private var appContext: Context? = null
    private val lock = Any()

    fun registerHandler(context: Context, handler: CommandHandler) {
        appContext = context.applicationContext
        handlerRef = handler
    }

    fun unregisterHandler() {
        handlerRef = null
        stop()
    }

    /** Start/stop to match settings + bridge state. Safe to call often. */
    fun refresh(context: Context) {
        appContext = context.applicationContext
        val prefs = Prefs(context)
        val shouldRun = prefs.phoneApiEnabled && BridgeService.isRunning &&
            handlerRef != null
        if (!shouldRun) {
            stop()
            return
        }
        // Phone rejoined Wi-Fi with a new IP: rebind to the new LAN
        // address instead of listening on a dead one.
        val lanIp = lanIpv4()
        if (isRunning && lanIp != null && boundAddress != null &&
            lanIp != boundAddress) {
            stop()
        }
        // TLS/rollback toggle flipped while running: restart in the
        // newly selected transport.
        val wantTls = PhoneTlsLogic.useTls(prefs.phoneApiHttpRollback)
        if (isRunning && isTls != wantTls) stop()
        start()
    }

    fun lockoutText(nowMs: Long = System.currentTimeMillis()): String? {
        val remaining = limiter.lockoutRemainingMs(nowMs)
        if (remaining > 0) {
            return "locked out after failed logins — " +
                "${(remaining + 59_999) / 60_000} min left"
        }
        val fails = limiter.recentFailures(nowMs)
        return if (fails > 0) "$fails recent failed login(s)" else null
    }

    /** Human status for the settings card / watch `status`. */
    fun statusText(context: Context): String {
        val prefs = Prefs(context)
        return when {
            !prefs.phoneApiEnabled -> "off (enable in Command Center card)"
            prefs.phoneApiTokenHash.isBlank() ->
                "on, but no token yet — generate one in the app"
            isRunning -> "running at ${if (isTls) "https" else "http"}://" +
                "${boundAddress ?: lanIpv4() ?: "?"}:$PORT" +
                (if (isTls) " (TLS pinned)" else " (HTTP rollback)") +
                (lockoutText()?.let { " ($it)" } ?: "")
            !BridgeService.isRunning -> "on, waiting for bridge to start"
            lastError != null -> "on, but failed to start: $lastError"
            else -> "on, starting…"
        }
    }

    /** Phone's LAN IPv4 (Wi-Fi first), for display + binding. */
    fun lanIpv4(): String? {
        return try {
            val candidates = ArrayList<Pair<String, Inet4Address>>()
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        candidates.add(iface.name to addr)
                    }
                }
            }
            (candidates.firstOrNull { it.first.startsWith("wlan") }
                ?: candidates.firstOrNull())?.second?.hostAddress
        } catch (e: Exception) {
            null
        }
    }

    private fun start() {
        synchronized(lock) {
            if (isRunning) return
            val context = appContext ?: return
            val handler = handlerRef ?: return
            try {
                val lanIp = lanIpv4()
                val useTls = PhoneTlsLogic.useTls(
                    Prefs(context).phoneApiHttpRollback)
                // TLS on: cert failure throws and the API stays down
                // (fail closed) — never a silent HTTP fallback. The
                // rollback toggle is the only way to plain HTTP.
                val socket: ServerSocket = if (useTls) {
                    PhoneTls.init(context)
                    val ssl = PhoneTls.serverSocketFactory()
                        .createServerSocket() as SSLServerSocket
                    ssl.enabledProtocols =
                        PhoneTls.enabledProtocols(ssl.supportedProtocols)
                    ssl.needClientAuth = false
                    ssl
                } else {
                    ServerSocket()
                }
                socket.reuseAddress = true
                // Bind the LAN interface when we can identify it; the
                // token is the real gate either way (LAN-only warning
                // in UI/README: never port-forward).
                if (lanIp != null) {
                    socket.bind(InetSocketAddress(InetAddress.getByName(lanIp), PORT))
                } else {
                    socket.bind(InetSocketAddress(PORT))
                }
                serverSocket = socket
                boundAddress = lanIp
                isTls = useTls
                isRunning = true
                lastError = null
                val pool = Executors.newFixedThreadPool(4) { r ->
                    Thread(r, "phone-api-worker").apply { isDaemon = true }
                }
                thread(name = "phone-api-accept", isDaemon = true) {
                    while (isRunning && serverSocket === socket) {
                        try {
                            val client = socket.accept()
                            pool.execute { handleClient(context, handler, client) }
                        } catch (e: Exception) {
                            if (isRunning && serverSocket === socket) {
                                android.util.Log.w(
                                    "CybermanWatch", "phone API accept failed", e)
                            }
                            break
                        }
                    }
                    pool.shutdown()
                }
                android.util.Log.i(
                    "CybermanWatch",
                    "phone API listening on ${lanIp ?: "*"}:$PORT " +
                        if (useTls) "(TLS)" else "(HTTP rollback)")
            } catch (e: Exception) {
                // Port busy / cert failure etc.: honest error, bridge
                // keeps running, API stays down (fail closed).
                isRunning = false
                isTls = false
                serverSocket = null
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                android.util.Log.w("CybermanWatch", "phone API start failed", e)
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            isRunning = false
            isTls = false
            boundAddress = null
            try {
                serverSocket?.close()
            } catch (e: Exception) {
            }
            serverSocket = null
        }
    }

    private fun handleClient(context: Context, handler: CommandHandler, client: Socket) {
        try {
            client.soTimeout = 15_000
            val input = BufferedInputStream(client.getInputStream())
            val headerBytes = readHeaders(input) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            if (requestLine.size < 2) return
            val method = requestLine[0]
            val rawTarget = requestLine[1]
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] =
                        line.substring(idx + 1).trim()
                }
            }
            val path = rawTarget.substringBefore('?')
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val maxBody = if (path == "/api/notify") MAX_NOTIFY_BODY_BYTES
                else MAX_BODY_BYTES
            if (contentLength < 0 || contentLength > maxBody) {
                writeResponse(client, ApiResponse.error(413, "body too large"))
                return
            }
            val bodyBytes = readExactly(input, contentLength)
            val query = parseQuery(rawTarget.substringAfter('?', ""))
            val body = if (bodyBytes.isEmpty()) emptyMap() else try {
                MiniJson.parse(String(bodyBytes, Charsets.UTF_8)).asMap()
                    ?: emptyMap()
            } catch (e: Exception) {
                writeResponse(client, ApiResponse.error(400, "bad JSON body"))
                return
            }

            // Auth on EVERY request, before routing.
            val now = System.currentTimeMillis()
            if (limiter.isLocked(now)) {
                writeResponse(client, ApiResponse.error(429,
                    "too many failed logins — API locked for " +
                        "${(limiter.lockoutRemainingMs(now) + 59_999) / 60_000} min"))
                return
            }
            val prefs = Prefs(context)
            val presented = ApiAuth.bearerToken(headers["authorization"])
            if (!ApiAuth.matches(presented, prefs.phoneApiTokenHash)) {
                val locked = limiter.recordFailure(now)
                android.util.Log.w("CybermanWatch",
                    "phone API auth failure from ${client.inetAddress}" +
                        if (locked) " (lockout triggered)" else "")
                writeResponse(client, ApiResponse.error(401,
                    if (prefs.phoneApiTokenHash.isBlank())
                        "no API token generated yet — open CybermanWatch, " +
                            "Command Center card, Generate token"
                    else "unauthorized (check token)"))
                return
            }
            limiter.recordSuccess()

            val response = PhoneApiDispatch.dispatch(
                context, handler, method, path, query, body,
                rangeHeader = headers["range"])
            writeResponse(client, response)
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch", "phone API request failed", e)
        } finally {
            try {
                client.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun readHeaders(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (out.size() <= MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            matched = if (b.toByte() == terminator[matched]) matched + 1
                else if (b == 13) 1 else 0
            if (matched == terminator.size) return out.toByteArray()
        }
        return null
    }

    private fun readExactly(input: BufferedInputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buf, read, count - read)
            if (n < 0) break
            read += n
        }
        return if (read == count) buf else buf.copyOf(read)
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in qs.split('&')) {
            if (pair.isBlank()) continue
            val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            out[key] = value
        }
        return out
    }

    private fun writeResponse(client: Socket, response: ApiResponse) {
        val head = buildString {
            append("HTTP/1.1 ${response.code} ${reason(response.code)}\r\n")
            append("Content-Type: ${response.contentType}\r\n")
            append("Content-Length: ${response.body.size}\r\n")
            for ((k, v) in response.extraHeaders) {
                append("$k: $v\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = client.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(response.body)
        out.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        else -> "Status"
    }
}
