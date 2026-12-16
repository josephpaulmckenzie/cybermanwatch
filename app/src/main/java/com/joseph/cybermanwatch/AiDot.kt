package com.joseph.cybermanwatch

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.net.SocketTimeoutException
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

/**
 * AiDot light control, reimplemented from the protocol documented by
 * python-aidot (MIT, AiDot Development Team, used by Home Assistant's
 * official AiDot integration) and cross-checked against gladys-aidot.
 *
 * Cloud (list/keys only, no cloud commands):
 *   POST https://prod-us-api.arnoo.com/v35/users/loginWithFreeVerification
 *   GET  /houses, /devices?houseId=, /products/<ids>
 * Local (per bulb, TCP port 10000):
 *   frame = magic 0x1EED (u16 BE) + type (i16 BE) + bodyLen (i32 BE)
 *           + AES-ECB/PKCS7(JSON) under the bulb's aesKey (zero-padded 16)
 *   loginReq -> ack.code 200 + ascNumber, then setDevAttrReq with attr
 *   {OnOff, Dimming 0-100, RGBW packed int32, CCT kelvin}.
 * Discovery fallback: UDP broadcast 255.255.255.255:6666, devDiscoveryReq
 * in AES-256-ECB under the fixed protocol key; bulbs answer their devId.
 *
 * Credentials are entered by Joseph in the app only, stored encrypted via
 * Prefs, sent only to AiDot's cloud over HTTPS (password RSA-encrypted
 * with AiDot's published public key, exactly as python-aidot does), and
 * never logged.
 */

// ---------------------------------------------------------------- MiniJson
/** Tiny JSON parser/builder so protocol code is pure-JVM unit-testable. */
object MiniJson {
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        return v
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        fun value(): Any? {
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> num()
            }
        }
        fun expect(word: String) {
            require(s.startsWith(word, i)) { "bad json" }
            i += word.length
        }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++; ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws(); val k = str(); ws()
                require(i < s.length && s[i] == ':') { "bad json" }
                i++; ws(); m[k] = value(); ws()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') { i++; return m }
                throw IllegalArgumentException("bad json")
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++; ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                ws(); l.add(value()); ws()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') { i++; return l }
                throw IllegalArgumentException("bad json")
            }
        }
        fun str(): String {
            require(i < s.length && s[i] == '"') { "bad json" }
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) break
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(i, minOf(i + 4, s.length))
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                                i += hex.length
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("bad json")
        }
        fun num(): Any {
            val start = i
            while (i < s.length && s[i] in "-+0123456789.eE") i++
            val t = s.substring(start, i)
            return t.toLongOrNull() ?: t.toDoubleOrNull()
                ?: throw IllegalArgumentException("bad json number")
        }
    }

    fun stringify(v: Any?): String = when (v) {
        null -> "null"
        is String -> quote(v)
        is Boolean -> v.toString()
        is Int, is Long -> v.toString()
        is Double -> if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") {
            quote(it.key.toString()) + ":" + stringify(it.value)
        }
        is List<*> -> v.joinToString(",", "[", "]") { stringify(it) }
        else -> quote(v.toString())
    }

    fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        return sb.append('"').toString()
    }
}

@Suppress("UNCHECKED_CAST")
fun Any?.asMap(): Map<String, Any?>? = this as? Map<String, Any?>
fun Any?.asList(): List<Any?>? = this as? List<Any?>
fun Any?.asStr(): String? = (this as? String)?.takeIf { it.isNotEmpty() }
fun Any?.asInt(): Int? = when (this) {
    is Number -> toInt()
    is String -> toIntOrNull()
    is Boolean -> if (this) 1 else 0
    else -> null
}

// ------------------------------------------------------------- Light intent
sealed class LightIntent {
    object On : LightIntent()
    object Off : LightIntent()
    object Status : LightIntent()
    object Help : LightIntent()
    data class Brightness(val pct: Int) : LightIntent()
    data class Color(val rgb: Int, val name: String) : LightIntent()
    data class Temp(val kelvin: Int) : LightIntent()
    data class Invalid(val message: String) : LightIntent()
}

object LightCommandParser {
    val COLORS: Map<String, Int> = linkedMapOf(
        "red" to 0xFF0000, "green" to 0x00FF00, "blue" to 0x0000FF,
        "purple" to 0x8000FF, "pink" to 0xFF69B4, "orange" to 0xFF8000,
        "yellow" to 0xFFFF00, "cyan" to 0x00FFFF, "teal" to 0x008080,
        "magenta" to 0xFF00FF, "white" to 0xFFFFFF
    )
    const val USAGE = "💡 Usage:\n" +
        "lights on / lights off\n" +
        "lights 50 — brightness %\n" +
        "lights red (or blue/green/purple/pink/orange/yellow/cyan/teal/magenta/white)\n" +
        "lights warm / lights cool — white temp\n" +
        "lights 3000k — exact temp\n" +
        "lights status"

    fun parse(arg: String): LightIntent {
        // Dictation-tolerant: "red." / "off!" / "50%." all parse.
        val a = DictationText.structuredArg(arg).removeSuffix("%").trim()
        if (a.isEmpty() || a == "status") return LightIntent.Status
        return when (a) {
            "on" -> LightIntent.On
            "off" -> LightIntent.Off
            "help" -> LightIntent.Help
            "warm" -> LightIntent.Temp(2700)
            "cool", "daylight" -> LightIntent.Temp(5000)
            in COLORS -> LightIntent.Color(COLORS.getValue(a), a)
            else -> {
                val k = Regex("""^(\d{4})k?$""").matchEntire(a)
                val n = a.toIntOrNull()
                when {
                    a.startsWith("#") && a.length == 7 ->
                        a.substring(1).toIntOrNull(16)
                            ?.let { LightIntent.Color(it, a) }
                            ?: LightIntent.Invalid(USAGE)
                    k != null && k.groupValues[1].toInt() in 1000..10000 ->
                        LightIntent.Temp(k.groupValues[1].toInt())
                    n != null && n in 0..100 -> LightIntent.Brightness(n)
                    else -> LightIntent.Invalid(USAGE)
                }
            }
        }
    }

    /** attr map for setDevAttrReq; brightness/color/temp also turn on. */
    fun attrFor(intent: LightIntent): Map<String, Any?>? = when (intent) {
        LightIntent.On -> mapOf("OnOff" to 1)
        LightIntent.Off -> mapOf("OnOff" to 0)
        is LightIntent.Brightness ->
            if (intent.pct == 0) mapOf("OnOff" to 0)
            else mapOf("Dimming" to intent.pct, "OnOff" to 1)
        is LightIntent.Color ->
            mapOf("RGBW" to AiDotProtocol.packRgbw(intent.rgb), "OnOff" to 1)
        is LightIntent.Temp -> mapOf("CCT" to intent.kelvin, "OnOff" to 1)
        else -> null
    }

    fun describe(intent: LightIntent): String = when (intent) {
        LightIntent.On -> "on"
        LightIntent.Off -> "off"
        is LightIntent.Brightness -> "brightness ${intent.pct}%"
        is LightIntent.Color -> intent.name
        is LightIntent.Temp -> "${intent.kelvin}K"
        else -> ""
    }
}

// ---------------------------------------------------------------- Protocol
object AiDotProtocol {
    const val MAGIC = 0x1EED
    const val TYPE_MESSAGE = 1
    const val TYPE_HEARTBEAT = 2
    const val TCP_PORT = 10000
    const val DISCOVERY_PORT = 6666
    private const val DISCOVERY_KEY_TEXT = "T54uednca587"

    /** aesKey string -> key bytes zero-padded to 16 (24/32 kept as-is). */
    fun aesKeyOf(text: String?): ByteArray? {
        if (text.isNullOrEmpty()) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        return when {
            bytes.size <= 16 -> bytes.copyOf(16)
            bytes.size == 24 || bytes.size == 32 -> bytes
            else -> null
        }
    }

    fun discoveryKey(): ByteArray =
        DISCOVERY_KEY_TEXT.toByteArray(Charsets.US_ASCII).copyOf(32)

    fun aesEncrypt(plain: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(plain)
    }

    fun aesDecrypt(cipherBytes: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(cipherBytes)
    }

    fun frame(type: Int, body: ByteArray): ByteArray {
        val out = ByteArray(8 + body.size)
        out[0] = (MAGIC shr 8).toByte(); out[1] = MAGIC.toByte()
        out[2] = (type shr 8).toByte(); out[3] = type.toByte()
        out[4] = (body.size shr 24).toByte(); out[5] = (body.size shr 16).toByte()
        out[6] = (body.size shr 8).toByte(); out[7] = body.size.toByte()
        body.copyInto(out, 8)
        return out
    }

    fun encodeMessage(json: String, key: ByteArray, type: Int = TYPE_MESSAGE): ByteArray =
        frame(type, aesEncrypt(json.toByteArray(Charsets.UTF_8), key))

    /** Returns (type, body) or null if header invalid/incomplete. */
    fun parseHeader(header: ByteArray): Pair<Int, Int>? {
        if (header.size < 8) return null
        val magic = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
        if (magic != MAGIC) return null
        val type = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        val size = ((header[4].toInt() and 0xFF) shl 24) or
            ((header[5].toInt() and 0xFF) shl 16) or
            ((header[6].toInt() and 0xFF) shl 8) or (header[7].toInt() and 0xFF)
        if (size < 0 || size > 64 * 1024) return null
        return type to size
    }

    fun packRgbw(rgb: Int): Int = ((rgb and 0xFFFFFF) shl 8) // w = 0, signed int32

    fun timestamp(nowMs: Long): String {
        val base = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
        return base + ".%06d".format((nowMs % 1000) * 1000)
    }

    fun loginJson(userId: String, deviceId: String, password: String,
                  seq: String, nowMs: Long): String = MiniJson.stringify(
        linkedMapOf(
            "service" to "device", "method" to "loginReq", "seq" to seq,
            "srcAddr" to userId, "deviceId" to deviceId,
            "payload" to linkedMapOf(
                "userId" to userId, "password" to password,
                "timestamp" to timestamp(nowMs), "ascNumber" to 1
            )
        )
    )

    fun actionJson(method: String, userId: String, deviceId: String,
                   password: String, ascNumber: Int, attr: Any?,
                   seq: String, simpleVersion: String?, nowMs: Long): String {
        val long = simpleVersion != null
        return MiniJson.stringify(
            linkedMapOf(
                "method" to method, "service" to "device",
                "clientId" to if (long) "ha-$userId" else "",
                "srcAddr" to "0.$userId", "seq" to seq,
                "payload" to linkedMapOf(
                    "devId" to if (long) deviceId else "",
                    "parentId" to if (long) deviceId else "",
                    "userId" to if (long) userId else "",
                    "password" to if (long) password else "",
                    "attr" to attr, "channel" to "tcp", "ascNumber" to ascNumber
                ),
                "tst" to nowMs, "deviceId" to deviceId
            )
        )
    }

    fun discoveryPayload(userId: String, nowMs: Long): ByteArray {
        val msg = linkedMapOf(
            "protocolVer" to "2.0.0", "service" to "device",
            "method" to "devDiscoveryReq",
            "seq" to (nowMs + 1).toString().takeLast(9),
            "srcAddr" to "0.$userId", "tst" to nowMs,
            "payload" to linkedMapOf(
                "extends" to emptyMap<String, Any?>(),
                "localCtrFlag" to 1, "timestamp" to nowMs.toString()
            )
        )
        return aesEncrypt(MiniJson.stringify(msg).toByteArray(Charsets.UTF_8), discoveryKey())
    }

    /** Discovery reply bytes -> devId, or null. */
    fun parseDiscoveryReply(data: ByteArray, length: Int): String? = try {
        val json = MiniJson.parse(
            String(aesDecrypt(data.copyOf(length), discoveryKey()), Charsets.UTF_8)
        ).asMap()
        json?.get("payload").asMap()?.get("devId").asStr()
    } catch (e: Exception) {
        null
    }
}

// ------------------------------------------------------------------- Bulb
data class AiDotBulb(
    val id: String,
    val name: String,
    val modelId: String?,
    val aesKeyText: String?,
    val password: String,
    val ipAddress: String?,
    val simpleVersion: String?,
    /** Last IP that actually answered locally; preferred over cloud IP. */
    val lastGoodIp: String? = null
) {
    val knownIp: String? get() = lastGoodIp ?: ipAddress

    companion object {
        fun fromCloud(device: Map<String, Any?>): AiDotBulb? {
            val id = device["id"].asStr() ?: return null
            val type = device["type"].asStr()
            val aesRaw = device["aesKey"]
            val aesText = when (aesRaw) {
                is List<*> -> aesRaw.firstOrNull().asStr()
                else -> aesRaw.asStr()
            }
            if (type != null && type != "light") return null
            if (aesText == null) return null
            val props = device["properties"].asMap()
            return AiDotBulb(
                id = id,
                name = device["name"].asStr() ?: "AiDot light",
                modelId = device["modelId"].asStr(),
                aesKeyText = aesText,
                password = device["password"].asStr() ?: "",
                ipAddress = props?.get("ipAddress").asStr()
                    ?.takeIf { it.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) },
                simpleVersion = device["simpleVersion"].asStr()
                    ?: props?.get("simpleVersion").asStr()
            )
        }
    }
}

class AiDotException(message: String) : Exception(message)

/** Login refused by the bulb — cached local key may be stale. */
class AiDotLoginRefused(message: String) : Exception(message)

// ------------------------------------------------------------ Cache codec
/**
 * Serializes the AiDot session + bulb list for encrypted storage in Prefs.
 * v1.1 did a full cloud login + houses + devices fetch and a 2.5s UDP
 * discovery wait on EVERY command, which made the first (cold) command
 * take very long. With this cache a command goes straight to the bulb
 * over the LAN; the cloud is only revisited in the background when the
 * cache is stale, or on demand if the bulb refuses the cached key.
 * Pure JVM (MiniJson only) so it is unit-testable.
 */
data class AiDotCache(
    val email: String,
    val userId: String,
    val accessToken: String?,
    val refreshToken: String?,
    val fetchedAtMs: Long,
    val bulbs: List<AiDotBulb>
)

object AiDotCacheCodec {
    /** Cache older than this is refreshed in the background (not blocking). */
    const val STALE_AFTER_MS = 24L * 60 * 60 * 1000

    fun isStale(cache: AiDotCache, nowMs: Long): Boolean =
        nowMs - cache.fetchedAtMs > STALE_AFTER_MS

    fun encode(cache: AiDotCache): String = MiniJson.stringify(linkedMapOf(
        "email" to cache.email,
        "userId" to cache.userId,
        "accessToken" to cache.accessToken,
        "refreshToken" to cache.refreshToken,
        "fetchedAtMs" to cache.fetchedAtMs,
        "bulbs" to cache.bulbs.map { b ->
            linkedMapOf<String, Any?>(
                "id" to b.id, "name" to b.name, "modelId" to b.modelId,
                "aesKeyText" to b.aesKeyText, "password" to b.password,
                "ipAddress" to b.ipAddress, "simpleVersion" to b.simpleVersion,
                "lastGoodIp" to b.lastGoodIp
            )
        }
    ))

    fun decode(json: String): AiDotCache? {
        if (json.isBlank()) return null
        val root = try { MiniJson.parse(json).asMap() } catch (e: Exception) { null }
            ?: return null
        val userId = root["userId"].asStr() ?: return null
        val bulbs = (root["bulbs"].asList() ?: return null).mapNotNull { item ->
            val b = item.asMap() ?: return@mapNotNull null
            val id = b["id"].asStr() ?: return@mapNotNull null
            AiDotBulb(
                id = id,
                name = b["name"].asStr() ?: "AiDot light",
                modelId = b["modelId"].asStr(),
                aesKeyText = b["aesKeyText"].asStr(),
                password = b["password"].asStr() ?: "",
                ipAddress = b["ipAddress"].asStr(),
                simpleVersion = b["simpleVersion"].asStr(),
                lastGoodIp = b["lastGoodIp"].asStr()
            )
        }
        if (bulbs.isEmpty()) return null
        return AiDotCache(
            email = root["email"].asStr() ?: "",
            userId = userId,
            accessToken = root["accessToken"].asStr(),
            refreshToken = root["refreshToken"].asStr(),
            fetchedAtMs = (root["fetchedAtMs"] as? Number)?.toLong() ?: 0L,
            bulbs = bulbs
        )
    }

    /** Carry last-known-good IPs over a cloud refresh, matched by bulb id. */
    fun mergeLastGoodIps(fresh: List<AiDotBulb>,
                         previous: List<AiDotBulb>): List<AiDotBulb> {
        val old = previous.associateBy { it.id }
        return fresh.map { b ->
            val prev = old[b.id]
            if (prev?.lastGoodIp != null && b.lastGoodIp == null)
                b.copy(lastGoodIp = prev.lastGoodIp) else b
        }
    }
}

// --------------------------------------------------------- Parallel runner
/** Runs bulb commands concurrently; results keep input order. Pure JVM. */
object ParallelRunner {
    fun <T, R> runAll(items: List<T>, maxThreads: Int = 8,
                       overallTimeoutMs: Long = 12_000,
                       task: (T) -> R): List<R?> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) return listOf(task(items[0]))
        val pool = Executors.newFixedThreadPool(minOf(maxThreads, items.size))
        try {
            val futures = items.map { item ->
                pool.submit(Callable { task(item) })
            }
            val deadline = System.currentTimeMillis() + overallTimeoutMs
            return futures.map { f ->
                val wait = deadline - System.currentTimeMillis()
                try {
                    if (wait <= 0) null else f.get(wait, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    null
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }
}

/** Discovery stop condition: done once every wanted bulb has answered. */
object DiscoveryPolicy {
    fun allFound(foundIds: Set<String>, wantedIds: Set<String>): Boolean =
        wantedIds.isNotEmpty() && foundIds.containsAll(wantedIds)
}

// ----------------------------------------------------------- Local session
/**
 * One short-lived LAN session with a bulb (it evicts older logins):
 * connect, loginReq, then get/set attr. No Android deps, unit/wire
 * testable on the JVM.
 *
 * Latency notes (v1.2): v1.1 read up to 4 response frames with a 2s
 * socket timeout EACH and looped through timeouts, so a set command
 * whose reply carried no attr burned ~8s after the bulb had already
 * obeyed. Here the whole response wait is deadline-bounded and the
 * first timeout ends it; a set command is done on the first reply
 * frame or after a short grace period with no reply.
 */
object AiDotLocalSession {
    const val CONNECT_TIMEOUT_MS = 1_500
    const val LOGIN_TIMEOUT_MS = 2_000
    const val SET_RESPONSE_WAIT_MS = 900
    const val STATUS_RESPONSE_WAIT_MS = 2_000

    private fun readFrame(socket: Socket, key: ByteArray): Map<String, Any?>? {
        val input = socket.getInputStream()
        val header = ByteArray(8)
        var read = 0
        while (read < 8) {
            val n = input.read(header, read, 8 - read)
            if (n < 0) return null
            read += n
        }
        val (_, size) = AiDotProtocol.parseHeader(header) ?: return null
        val body = ByteArray(size)
        read = 0
        while (read < size) {
            val n = input.read(body, read, size - read)
            if (n < 0) return null
            read += n
        }
        return try {
            MiniJson.parse(String(AiDotProtocol.aesDecrypt(body, key), Charsets.UTF_8)).asMap()
        } catch (e: Exception) {
            null
        }
    }

    /** Set soTimeout from a deadline; false if the deadline already passed. */
    private fun armTimeout(socket: Socket, deadlineMs: Long): Boolean {
        val remain = deadlineMs - System.currentTimeMillis()
        if (remain <= 0) return false
        socket.soTimeout = remain.toInt().coerceAtLeast(1)
        return true
    }

    fun talk(userId: String, bulb: AiDotBulb, ip: String,
             attr: Map<String, Any?>?): Map<String, Any?>? {
        val key = AiDotProtocol.aesKeyOf(bulb.aesKeyText)
            ?: throw AiDotException("No local key for ${bulb.name}.")
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, AiDotProtocol.TCP_PORT),
                CONNECT_TIMEOUT_MS)
            val out = socket.getOutputStream()
            val now = System.currentTimeMillis()
            out.write(AiDotProtocol.encodeMessage(
                AiDotProtocol.loginJson(userId, bulb.id, bulb.password,
                    now.toString().takeLast(9), now), key))
            out.flush()
            // Read until the login ack (skipping any heartbeat/notify
            // frames), bounded by one deadline.
            var asc = 1
            var ack: Int? = null
            val loginDeadline = System.currentTimeMillis() + LOGIN_TIMEOUT_MS
            while (armTimeout(socket, loginDeadline)) {
                val resp = try { readFrame(socket, key) }
                           catch (e: SocketTimeoutException) { break }
                    ?: break
                val code = resp["ack"].asMap()?.get("code").asInt()
                if (code != null) {
                    ack = code
                    asc = (resp["payload"].asMap()?.get("ascNumber").asInt() ?: 0) + 1
                    break
                }
            }
            if (ack == null) throw AiDotException("${bulb.name} didn't answer login.")
            if (ack != 200)
                throw AiDotLoginRefused("${bulb.name} refused login (code $ack).")

            val method = if (attr == null) "getDevAttrReq" else "setDevAttrReq"
            // getDevAttrReq: python-aidot sends syncProperties as attr —
            // ["OnOff","Dimming","RGBW","CCT"] for first-gen model, [] else.
            val reqAttr: Any? = attr
                ?: if (bulb.modelId == "lk.WIFI-RGBWLight-D0006")
                    listOf("OnOff", "Dimming", "RGBW", "CCT")
                   else emptyList<String>()
            val seq = "ha93" + "%05d".format((now % 100000).toInt())
            out.write(AiDotProtocol.encodeMessage(
                AiDotProtocol.actionJson(method, userId, bulb.id, bulb.password,
                    asc, reqAttr, seq, bulb.simpleVersion,
                    System.currentTimeMillis()), key))
            out.flush()

            // Deadline-bounded response wait; first timeout ends it.
            val waitMs = if (attr == null) STATUS_RESPONSE_WAIT_MS
                         else SET_RESPONSE_WAIT_MS
            val deadline = System.currentTimeMillis() + waitMs
            var result: Map<String, Any?>? = null
            while (armTimeout(socket, deadline)) {
                val resp = try { readFrame(socket, key) }
                           catch (e: SocketTimeoutException) { break }
                    ?: break
                resp["payload"].asMap()?.get("attr").asMap()?.let { result = it }
                if (result != null) return result
                // Set command: any reply frame is confirmation enough.
                if (attr != null) return null
            }
            return result
        }
    }
}

// ----------------------------------------------------------------- Client
class AiDotClient(private val context: Context, private val prefs: Prefs) {

    private var userId: String? = null
    private var accessToken: String? = null
    private var refreshToken: String? = null

    /** Cache loaded from Prefs (if it matches the configured account). */
    val cache: AiDotCache? = synchronized(CACHE_LOCK) {
        AiDotCacheCodec.decode(prefs.aidotCacheJson)
            ?.takeIf { it.email == prefs.aidotEmail.trim() }
    }

    init {
        // Reuse the cached session so local control needs no cloud login.
        cache?.let {
            userId = it.userId
            accessToken = it.accessToken
            refreshToken = it.refreshToken
        }
    }

    /** Bulbs from cache, or null if there is no usable cache. */
    fun cachedBulbs(): List<AiDotBulb>? = cache?.bulbs?.takeIf { it.isNotEmpty() }

    private fun saveCache(bulbs: List<AiDotBulb>) {
        val uid = userId ?: return
        val merged = AiDotCacheCodec.mergeLastGoodIps(
            bulbs, cache?.bulbs ?: emptyList())
        synchronized(CACHE_LOCK) {
            prefs.aidotCacheJson = AiDotCacheCodec.encode(AiDotCache(
                email = prefs.aidotEmail.trim(),
                userId = uid,
                accessToken = accessToken,
                refreshToken = refreshToken,
                fetchedAtMs = System.currentTimeMillis(),
                bulbs = merged
            ))
        }
    }

    /** Remember an IP that answered, so later commands skip discovery. */
    fun rememberGoodIp(bulbId: String, ip: String) {
        synchronized(CACHE_LOCK) {
            val current = AiDotCacheCodec.decode(prefs.aidotCacheJson) ?: return
            if (current.bulbs.none { it.id == bulbId && it.lastGoodIp != ip }) return
            prefs.aidotCacheJson = AiDotCacheCodec.encode(current.copy(
                bulbs = current.bulbs.map {
                    if (it.id == bulbId) it.copy(lastGoodIp = ip) else it
                }
            ))
        }
    }

    // ---- cloud ----
    private fun http(method: String, path: String, body: String?,
                     withToken: Boolean): Pair<Int, String> {
        val conn = URL(BASE_URL + path).openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 6_000
            conn.readTimeout = 6_000
            conn.setRequestProperty("Appid", APP_ID)
            conn.setRequestProperty("Terminal", "app")
            conn.setRequestProperty("Accept", "application/json")
            if (withToken) accessToken?.let { conn.setRequestProperty("Token", it) }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun rsaEncryptPassword(password: String): String {
        val der = Base64.decode(PUBLIC_KEY_B64, Base64.DEFAULT)
        val key = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(der))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return Base64.encodeToString(
            cipher.doFinal(password.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
        )
    }

    private fun terminalId(): String {
        var raw = prefs.aidotTerminalId
        if (raw.isBlank()) {
            raw = UUID.randomUUID().toString()
            prefs.aidotTerminalId = raw
        }
        val md5 = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md5.joinToString("") { "%02x".format(it) }
    }

    fun login() {
        val email = prefs.aidotEmail.trim()
        val password = prefs.aidotPassword
        if (email.isBlank() || password.isBlank())
            throw AiDotException("AiDot login not set up — open CybermanWatch on the phone and enter your AiDot email + password.")
        val body = MiniJson.stringify(linkedMapOf(
            "countryKey" to "region:United States",
            "username" to email,
            "password" to rsaEncryptPassword(password),
            "terminalId" to terminalId(),
            "webVersion" to "0.5.0",
            "area" to "Asia/Shanghai",
            "UTC" to "UTC+8"
        ))
        val (code, text) = http("POST", "/users/loginWithFreeVerification", body, false)
        val json = try { MiniJson.parse(text).asMap() } catch (e: Exception) { null }
        if (json?.get("code").asInt() == 560080)
            throw AiDotException("AiDot said wrong email or password. Check them in CybermanWatch settings (same login as the AiDot app).")
        if (code !in 200..299 || json == null)
            throw AiDotException("AiDot cloud login failed (HTTP $code).")
        userId = json["id"].asStr()
            ?: throw AiDotException("AiDot cloud login gave no user id.")
        accessToken = json["accessToken"].asStr()
            ?: throw AiDotException("AiDot cloud login gave no token.")
        refreshToken = json["refreshToken"].asStr()
    }

    private fun refresh(): Boolean {
        val rt = refreshToken ?: return false
        return try {
            val (code, text) = http("POST", "/users/refreshToken",
                MiniJson.stringify(mapOf("refreshToken" to rt)), false)
            val json = MiniJson.parse(text).asMap() ?: return false
            if (code !in 200..299) return false
            accessToken = json["accessToken"].asStr() ?: return false
            json["refreshToken"].asStr()?.let { refreshToken = it }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun getJson(path: String, retried: Boolean = false): Any? {
        if (accessToken == null) login()
        val (code, text) = http("GET", path, null, true)
        if (code in 200..299) return MiniJson.parse(text)
        val errCode = try { MiniJson.parse(text).asMap()?.get("code").asInt() }
                      catch (e: Exception) { null }
        if (!retried && errCode == 21026) {
            // Refresh token dead/expired: fall back to full login with the
            // stored credentials instead of failing permanently.
            if (refresh()) return getJson(path, true)
            accessToken = null
            login()
            return getJson(path, true)
        }
        if (!retried && (errCode in listOf(21025, 21027, 21041) || code == 401)) {
            accessToken = null
            login()
            return getJson(path, true)
        }
        throw AiDotException("AiDot cloud request failed (HTTP $code).")
    }

    /** All light bulbs on the account (owned houses only). */
    fun fetchBulbs(): List<AiDotBulb> {
        if (userId == null) login()
        val houses = getJson("/houses").asList()
            ?: throw AiDotException("AiDot cloud gave no house list.")
        val bulbs = ArrayList<AiDotBulb>()
        for (house in houses) {
            val h = house.asMap() ?: continue
            if (h["isOwner"] == false) continue
            val houseId = h["id"].asStr() ?: continue
            val devices = getJson("/devices?houseId=$houseId").asList() ?: continue
            for (d in devices) {
                val dev = d.asMap() ?: continue
                AiDotBulb.fromCloud(dev)?.let { bulbs.add(it) }
            }
        }
        val deduped = bulbs.distinctBy { it.id }
        if (deduped.isNotEmpty()) saveCache(deduped)
        return deduped
    }

    // ---- local ----
    /**
     * UDP discovery: devId -> IP for bulbs that answer. Best effort.
     * Only used when a bulb has no known IP or its known IP didn't
     * answer; exits as soon as every wanted bulb has replied instead
     * of always burning the full wait (v1.1 waited 2.5s every command).
     */
    fun discoverIps(wantedIds: Set<String> = emptySet(),
                    timeoutMs: Long = 1_200): Map<String, String> {
        val uid = userId ?: return emptyMap()
        val found = HashMap<String, String>()
        var lock: WifiManager.MulticastLock? = null
        var socket: DatagramSocket? = null
        try {
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            lock = wifi?.createMulticastLock("cybermanwatch-aidot")?.apply {
                setReferenceCounted(false); acquire()
            }
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 200
            }
            val payload = AiDotProtocol.discoveryPayload(uid, System.currentTimeMillis())
            socket.send(DatagramPacket(payload, payload.size,
                InetAddress.getByName("255.255.255.255"), AiDotProtocol.DISCOVERY_PORT))
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline &&
                   !DiscoveryPolicy.allFound(found.keys, wantedIds)) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val devId = AiDotProtocol.parseDiscoveryReply(packet.data, packet.length)
                    if (devId != null) found[devId] = packet.address.hostAddress ?: continue
                } catch (e: Exception) {
                    // timeout tick; loop until deadline
                }
            }
        } catch (e: Exception) {
            // discovery is a fallback only
        } finally {
            try { socket?.close() } catch (e: Exception) {}
            try { if (lock?.isHeld == true) lock.release() } catch (e: Exception) {}
        }
        return found
    }

    /** Short-lived LAN session with one bulb; see AiDotLocalSession. */
    fun talkToBulb(bulb: AiDotBulb, ip: String,
                   attr: Map<String, Any?>?): Map<String, Any?>? {
        val uid = userId ?: throw AiDotException("Not logged in to AiDot.")
        return AiDotLocalSession.talk(uid, bulb, ip, attr)
    }

    companion object {
        private val CACHE_LOCK = Any()
        // python-aidot's published app id / RSA public key (login_const.py).
        private const val APP_ID = "1383974540041977857"
        private const val BASE_URL = "https://prod-us-api.arnoo.com/v35"
        private const val PUBLIC_KEY_B64 =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQCtQAnPCi8ksPnS1Du6z96PsKfN" +
            "p2Gp/f/bHwlrAdplbX3p7/TnGpnbJGkLq8uRxf6cw+vOthTsZjkPCF7CatRvRnTj" +
            "c9fcy7yE0oXa5TloYyXD6GkxgftBbN/movkJJGQCc7gFavuYoAdTRBOyQoXBtm0m" +
            "kXMSjXOldI/290b9BQIDAQAB"
    }
}

// ------------------------------------------------------------- Controller
class AiDotController(private val context: Context) {

    private data class BulbResult(
        val ok: Boolean,
        val line: String,
        val loginRefused: Boolean = false
    )

    fun execute(arg: String): String {
        // Dictation-tolerant (v1.4.1): "movie." / "off in 30." / "red!".
        val a = DictationText.structuredArg(arg)
        // Scenes + timers (v1.4) intercept before the plain parser.
        if (LightTimerParser.isCancel(a)) {
            return if (LightScheduler.cancelTimer(context))
                "⏰ Lights timer cancelled."
            else "⏰ No lights timer was pending."
        }
        // Absolute time (v1.7): "on at 1:00 pm" / "off at 10:30pm" /
        // dictated "on at one". Passed times roll to tomorrow.
        if (LightClockParser.looksLike(a)) {
            val now = System.currentTimeMillis()
            val absolute = LightClockParser.parse(a, now)
                ?: return LightClockParser.USAGE
            if (notSetUp()) return SETUP_MESSAGE
            val replaced = LightScheduler.scheduleTimer(
                context, absolute.toRequest(now))
            return "⏰ Timer set: lights ${absolute.action} " +
                LightClockParser.formatDeadline(absolute.deadlineMs, now) +
                " (in " + LightTimerParser.formatDelay(absolute.deadlineMs - now) + ")" +
                if (replaced) " — replaced the previous timer." else "."
        }
        LightTimerParser.parse(a)?.let { request ->
            if (notSetUp()) return SETUP_MESSAGE
            val replaced = LightScheduler.scheduleTimer(context, request)
            return "⏰ Timer set: lights ${request.action} in " +
                LightTimerParser.formatDelay(request.delayMs) +
                if (replaced) " (replaced the previous timer)." else "."
        }
        if (LightScenes.isScene(a)) {
            if (notSetUp()) return SETUP_MESSAGE
            val steps = LightScenes.scene(a) ?: return LightCommandParser.USAGE
            LightScheduler.startScene(context, a, steps)
            return "💡 Scene '$a' started — ${LightScenes.describe(a)}\n" +
                "Any other lights command cancels it."
        }
        val intent = LightCommandParser.parse(arg)
        if (intent is LightIntent.Help) return LightCommandParser.USAGE + SCENE_USAGE
        if (intent is LightIntent.Invalid) return intent.message + SCENE_USAGE
        if (notSetUp()) return SETUP_MESSAGE
        // A manual lights command cancels a running scene (not a timer).
        LightScheduler.cancelScene()
        return executeInternal(intent, LightCommandParser.attrFor(intent))
    }

    /** Applies a raw attr map (scene steps). Returns a result summary. */
    fun executeAttr(attr: Map<String, Any?>): String {
        if (notSetUp()) return SETUP_MESSAGE
        return executeInternal(null, attr)
    }

    private fun notSetUp(): Boolean {
        val prefs = Prefs(context)
        return prefs.aidotEmail.isBlank() || prefs.aidotPassword.isBlank()
    }

    private fun executeInternal(
        intent: LightIntent?,
        attr: Map<String, Any?>?
    ): String {
        val prefs = Prefs(context)
        return try {
            val client = AiDotClient(context, prefs)
            // Fast path: cached session + bulbs, straight to the LAN.
            // Cloud is only hit when there is no cache yet; a stale
            // cache refreshes in the background without blocking.
            val cached = client.cachedBulbs()
            val all = cached ?: client.fetchBulbs()
            if (all.isEmpty())
                return "💡 AiDot login worked, but no light bulbs were found on the account."
            if (cached != null && client.cache != null &&
                AiDotCacheCodec.isStale(client.cache, System.currentTimeMillis()))
                refreshInBackground(context)

            var targets = selectTargets(all, prefs)
            if (targets.isEmpty())
                return "💡 None of your selected bulbs were found. " +
                    "Open CybermanWatch and re-check the bulb selection " +
                    "(or clear it to control all bulbs)."
            var results = runTargets(client, targets, intent, attr)

            // Cached local key refused (rotated?): refresh from cloud
            // once and retry, instead of failing until cache expiry.
            if (cached != null && results.none { it.ok } &&
                results.any { it.loginRefused }) {
                val fresh = try { client.fetchBulbs() } catch (e: Exception) { emptyList() }
                if (fresh.isNotEmpty()) {
                    targets = selectTargets(fresh, prefs)
                    results = runTargets(client, targets, intent, attr)
                }
            }

            val okCount = results.count { it.ok }
            val head = when {
                intent is LightIntent.Status -> "💡 Lights:"
                okCount > 0 && intent != null ->
                    "💡 Lights ${LightCommandParser.describe(intent)} " +
                    "($okCount/${targets.size} bulb${if (targets.size == 1) "" else "s"})"
                okCount > 0 -> "💡 Scene step applied " +
                    "($okCount/${targets.size} bulb${if (targets.size == 1) "" else "s"})"
                else -> "💡 Couldn't reach any bulb. Phone and bulb must be on " +
                    "the same Wi-Fi, and the bulb powered at the switch."
            }
            val extra = mutableListOf<String>()
            if (intent is LightIntent.Status) {
                LightScheduler.timerStatus(context)?.let { extra.add(it) }
                LightScheduler.sceneRunning()?.let {
                    extra.add("🎬 Scene running: $it (any lights command cancels)")
                }
            }
            (listOf(head) + results.map { it.line } + extra).joinToString("\n")
        } catch (e: AiDotException) {
            "💡 ${e.message}"
        } catch (e: Exception) {
            "💡 AiDot failed (${e.javaClass.simpleName}). Check phone internet/Wi-Fi."
        }
    }

    private fun selectTargets(all: List<AiDotBulb>, prefs: Prefs): List<AiDotBulb> {
        val selected = prefs.aidotSelectedBulbIds
        // Explicit selection that matches nothing must NOT silently
        // widen to all bulbs; caller reports it.
        return if (selected.isEmpty()) all
               else all.filter { it.id in selected }
    }

    /** All target bulbs in parallel; offline ones don't delay the rest. */
    private fun runTargets(client: AiDotClient, targets: List<AiDotBulb>,
                           intent: LightIntent?,
                           attr: Map<String, Any?>?): List<BulbResult> {
        // One shared discovery scan, only if some bulb actually needs it
        // (no known IP, or known IP didn't answer).
        val discovery = object {
            private var result: Map<String, String>? = null
            @Synchronized fun get(): Map<String, String> =
                result ?: client.discoverIps(targets.map { it.id }.toSet())
                    .also { result = it }
        }
        val results = ParallelRunner.runAll(targets) { bulb ->
            runBulb(client, bulb, intent, attr) { discovery.get() }
        }
        return targets.mapIndexed { i, bulb ->
            results[i] ?: BulbResult(false, "• ${bulb.name}: unreachable (timeout)")
        }
    }

    private fun runBulb(client: AiDotClient, bulb: AiDotBulb,
                        intent: LightIntent?, attr: Map<String, Any?>?,
                        discover: () -> Map<String, String>): BulbResult {
        val knownIp = bulb.knownIp
        if (knownIp != null) {
            try {
                val state = client.talkToBulb(bulb, knownIp, attr)
                client.rememberGoodIp(bulb.id, knownIp)
                return BulbResult(true, "• ${bulb.name}: ${stateText(intent, state)}")
            } catch (e: AiDotLoginRefused) {
                return BulbResult(false,
                    "• ${bulb.name}: unreachable (${e.message})", loginRefused = true)
            } catch (e: Exception) {
                // Known IP didn't answer (DHCP move?): fall through to
                // one discovery scan and retry at the discovered IP.
                val discoveredIp = discover()[bulb.id]
                if (discoveredIp == null || discoveredIp == knownIp)
                    return BulbResult(false,
                        "• ${bulb.name}: unreachable (${shortError(e)})")
                return tryDiscovered(client, bulb, discoveredIp, intent, attr)
            }
        }
        val discoveredIp = discover()[bulb.id]
            ?: return BulbResult(false, "• ${bulb.name}: no address (offline?)")
        return tryDiscovered(client, bulb, discoveredIp, intent, attr)
    }

    private fun tryDiscovered(client: AiDotClient, bulb: AiDotBulb, ip: String,
                              intent: LightIntent?,
                              attr: Map<String, Any?>?): BulbResult =
        try {
            val state = client.talkToBulb(bulb, ip, attr)
            client.rememberGoodIp(bulb.id, ip)
            BulbResult(true, "• ${bulb.name}: ${stateText(intent, state)}")
        } catch (e: AiDotLoginRefused) {
            BulbResult(false, "• ${bulb.name}: unreachable (${e.message})",
                loginRefused = true)
        } catch (e: Exception) {
            BulbResult(false, "• ${bulb.name}: unreachable (${shortError(e)})")
        }

    private fun stateText(intent: LightIntent?, state: Map<String, Any?>?): String {
        if (intent !is LightIntent.Status) return "done"
        if (state == null) return "answered (no state reported)"
        val on = state["OnOff"].asInt()
        val dim = state["Dimming"].asInt()
        val cct = state["CCT"].asInt()
        return buildString {
            append(if (on == 1) "on" else if (on == 0) "off" else "unknown")
            if (dim != null) append(", $dim%")
            if (cct != null) append(", ${cct}K")
        }
    }

    private fun shortError(e: Exception): String = when (e) {
        is AiDotException -> e.message ?: "error"
        is java.net.SocketTimeoutException -> "timeout"
        is java.net.ConnectException -> "connection refused"
        is java.net.NoRouteToHostException -> "no route"
        else -> e.javaClass.simpleName
    }

    companion object {
        private const val SETUP_MESSAGE =
            "💡 AiDot isn't set up yet. Open CybermanWatch on your phone, " +
            "scroll to AiDot lights, enter your AiDot email + password, " +
            "tap 'Save AiDot login' then 'Find my bulbs'."
        private const val SCENE_USAGE = "\nlights movie/sunrise/party/night/focus — scenes" +
            "\nlights off in 30 — timer (also 'on in 15', 'off in 1h')" +
            "\nlights on at 1:00 pm — clock timer (passed = tomorrow)" +
            "\nlights timer cancel"

        private val refreshing = AtomicBoolean(false)

        /**
         * Warm the cache off the command path (bridge start / stale
         * cache) so the first lights command after an app update or
         * reboot is already fast. Best effort, never blocks.
         */
        fun refreshInBackground(context: Context) {
            if (!refreshing.compareAndSet(false, true)) return
            val appContext = context.applicationContext
            Thread {
                try {
                    val prefs = Prefs(appContext)
                    if (prefs.aidotEmail.isNotBlank() &&
                        prefs.aidotPassword.isNotBlank())
                        AiDotClient(appContext, prefs).fetchBulbs()
                } catch (e: Exception) {
                    // Cached data (if any) keeps working; next command retries.
                } finally {
                    refreshing.set(false)
                }
            }.apply { isDaemon = true; name = "aidot-refresh"; start() }
        }

        /** Prewarm only when there is no cache or it is stale. */
        fun prewarm(context: Context) {
            try {
                val prefs = Prefs(context)
                if (prefs.aidotEmail.isBlank() || prefs.aidotPassword.isBlank()) return
                val client = AiDotClient(context, prefs)
                val cache = client.cache
                if (cache == null ||
                    AiDotCacheCodec.isStale(cache, System.currentTimeMillis()))
                    refreshInBackground(context)
            } catch (e: Exception) {
                // Prewarm is best effort only.
            }
        }
    }
}
