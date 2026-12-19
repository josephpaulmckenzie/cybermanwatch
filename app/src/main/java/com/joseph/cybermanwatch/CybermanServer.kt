package com.joseph.cybermanwatch

import java.net.HttpURLConnection
import java.net.URL

/**
 * CybermanServer from the wrist: the jailbroken iPhone 7 serves
 * JSON at https://<host>:8000/api/status and /api/files
 * (server-v5.py). v2.3.0: TLS with the certificate fingerprint
 * pinned at pairing plus a bearer token on every request, fail
 * closed — no plain-HTTP or trust-all fallback, and nothing is
 * sent until both are paired. Never port-forward the server.
 * Pure parse/format logic is unit-tested; the client is blocking,
 * call off the UI thread.
 */
object ServerCommandParse {
    sealed class Parsed {
        object Status : Parsed()
        object Files : Parsed()
        object Help : Parsed()
        data class Invalid(val message: String) : Parsed()
    }

    const val USAGE = "🖥 Usage:\n" +
        "server status — CybermanServer battery/uptime/storage\n" +
        "server files — files hosted on CybermanServer"

    fun parse(arg: String): Parsed =
        when (DictationText.structuredArg(arg)) {
            "", "status", "check", "health" -> Parsed.Status
            "files", "file", "list", "downloads" -> Parsed.Files
            "help" -> Parsed.Help
            else -> Parsed.Invalid(USAGE)
        }
}

object ServerFormat {
    fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        else -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    }

    /** Formats /api/status JSON, or null if it isn't recognisable. */
    fun status(json: String): String? {
        val root = try {
            MiniJson.parse(json).asMap()
        } catch (e: Exception) {
            null
        } ?: return null
        if (root["ok"] != true) return null
        val battery = root["battery"].asMap()
        val storage = root["storage"].asMap()
        val load = root["load"].asList()
            ?.mapNotNull { (it as? Number)?.toDouble() }
        return buildString {
            append("🖥 CybermanServer ONLINE")
            val pct = battery?.get("percent").asInt()
            if (pct != null) {
                append("\n🔋 ").append(pct).append("%")
                val text = battery?.get("text").asStr()
                if (!text.isNullOrBlank()) append(" ").append(text)
                else {
                    if (battery?.get("charging") == true) append(" charging")
                    battery?.get("health").asInt()?.let {
                        append(" · health ").append(it).append("%")
                    }
                    battery?.get("cycles").asInt()?.let {
                        append(" · ").append(it).append(" cycles")
                    }
                }
            }
            root["uptimeText"].asStr()?.let {
                append("\n⏱ Uptime ").append(it)
            }
            val spct = storage?.get("percent").asInt()
            if (spct != null) {
                append("\n💾 Storage ").append(spct).append("%")
                storage?.get("text").asStr()?.let {
                    append(" (").append(it).append(")")
                }
            }
            if (!load.isNullOrEmpty()) {
                append("\n📈 Load ").append(
                    load.joinToString(" ") { "%.2f".format(it) })
            }
            val address = root["address"].asStr()
            val port = root["port"].asInt()
            if (address != null) {
                append("\n🌐 ").append(address)
                if (port != null) append(":").append(port)
            }
        }
    }

    /** Formats /api/files JSON, or null if it isn't recognisable. */
    fun files(json: String, hostPort: String): String? {
        val root = try {
            MiniJson.parse(json).asMap()
        } catch (e: Exception) {
            null
        } ?: return null
        if (root["ok"] != true) return null
        val files = root["files"].asList().orEmpty()
            .mapNotNull { it.asMap() }
            .mapNotNull { f ->
                val name = f["name"].asStr() ?: return@mapNotNull null
                name to ((f["size"] as? Number)?.toLong() ?: 0L)
            }
        if (files.isEmpty()) {
            return "📁 No files on CybermanServer yet.\n" +
                "Upload from a browser: https://$hostPort/files/"
        }
        val shown = files.take(15)
        return buildString {
            append("📁 CybermanServer files (").append(files.size).append("):")
            for ((name, size) in shown) {
                append("\n• ").append(name)
                    .append(" (").append(humanSize(size)).append(")")
            }
            if (files.size > shown.size) {
                append("\n… and ").append(files.size - shown.size).append(" more")
            }
            append("\nDownload: https://").append(hostPort).append("/files/")
        }
    }

    /**
     * Final saved name from the upload-complete page (first
     * /files/<name> link), URL-decoded; null if not recognisable.
     */
    fun uploadedName(html: String): String? {
        val m = Regex("""href="/files/([^"]+)"""").find(html) ?: return null
        return try {
            java.net.URLDecoder.decode(m.groupValues[1], "UTF-8")
        } catch (e: Exception) {
            m.groupValues[1]
        }
    }
}

/**
 * Blocking pinned-HTTPS client for CybermanServer v5. Never throws.
 * Trust comes only from the pinned SHA-256 certificate fingerprint
 * (see TlsPin); the bearer token is sent only inside that TLS
 * connection. Missing/invalid pin or token = fail closed before
 * anything is sent.
 */
class CybermanServerClient(
    private val host: String,
    private val port: Int,
    private val fingerprint: String,
    private val token: String
) {
    private val hostPort = "$host:$port"

    /** Browser URL for a server page (dashboard Files/Lights).
     *  HTTPS; the browser warns about the self-signed cert and
     *  asks for the token once (30-day cookie). */
    fun browserUrl(path: String): String = "https://$hostPort$path"

    /** Why no request may be sent, or null when paired. */
    fun pairingError(): String? = when {
        host.isBlank() ->
            "🖥 No CybermanServer address saved — set it in " +
                "CybermanWatch Settings (CybermanServer section). " +
                "Nothing was sent."
        !TlsPin.isValid(fingerprint) ->
            "🖥 CybermanServer TLS fingerprint not paired yet — " +
                "run the server-v5 update, note the fingerprint " +
                "it prints, and enter it in CybermanWatch " +
                "Settings (CybermanServer section). Nothing was sent."
        token.isBlank() ->
            "🖥 CybermanServer token not paired yet — enter the " +
                "token the server-v5 update printed in " +
                "CybermanWatch Settings (CybermanServer section). " +
                "Nothing was sent."
        else -> null
    }

    fun statusText(): String {
        val outcome = fetch("/api/status")
        val body = outcome.body ?: return outcome.error ?: unreachable()
        return ServerFormat.status(body)
            ?: "🖥 CybermanServer answered, but not with v5 status " +
                "JSON. Update it with server-v5.py, then try " +
                "'server status' again."
    }

    /** Raw /api/files JSON, or null when unreachable/unpaired
     *  (camera alerts merge phone snapshots in silently). */
    fun filesJson(): String? = fetch("/api/files").body

    /**
     * Downloads one hosted file's bytes (alert thumbnails /
     * enlarge), capped so a huge file can't exhaust memory.
     * Null when unpaired, unreachable, missing, or over the cap.
     */
    fun fetchFileBytes(name: String,
                       maxBytes: Int = 15_000_000): ByteArray? {
        if (pairingError() != null) return null
        val encoded = java.net.URLEncoder.encode(name, "UTF-8")
            .replace("+", "%20")
        var conn: HttpURLConnection? = null
        return try {
            conn = open("/files/$encoded", "GET",
                connectTimeoutMs = 3_000, readTimeoutMs = 10_000)
            if (conn.responseCode !in 200..299) return null
            if (conn.contentLength > maxBytes) return null
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16_384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) return null
                }
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * DELETE /api/files/<name> (server v6, v2.3.2): returns HTTP
     * code (200 deleted, 404 already gone, 401/429 auth), or -1
     * when unpaired/unreachable/invalid name — nothing sent then.
     */
    fun deleteFile(name: String): Int {
        if (pairingError() != null) return -1
        val safe = CameraAlertsLogic.validRemoteAlertName(name)
            ?: return -1
        val encoded = java.net.URLEncoder.encode(safe, "UTF-8")
            .replace("+", "%20")
        var conn: HttpURLConnection? = null
        return try {
            conn = open("/api/files/$encoded", "DELETE",
                connectTimeoutMs = 3_000, readTimeoutMs = 5_000)
            conn.responseCode
        } catch (e: Exception) {
            -1
        } finally {
            conn?.disconnect()
        }
    }

    fun filesText(): String {
        val outcome = fetch("/api/files")
        val body = outcome.body ?: return outcome.error ?: unreachable()
        return ServerFormat.files(body, hostPort)
            ?: "🖥 CybermanServer answered, but not with a file " +
                "list. Update it with server-v5.py, then try " +
                "'server files' again."
    }

    /**
     * Uploads a JPEG snapshot to /files/upload (multipart, field
     * "file" — server-v5.py). Returns the final saved filename
     * (server renames on collision, never overwrites), or null
     * when unpaired/unreachable/rejected.
     */
    fun uploadSnapshot(filename: String, jpeg: ByteArray): String? =
        uploadFile(filename, jpeg, "image/jpeg", readTimeoutMs = 15_000)

    /**
     * Uploads any alert file (JPEG snapshot or MP4 clip) to
     * /files/upload. Clips get a longer read timeout; callers run
     * this off the alert path so a slow server never delays the buzz.
     */
    fun uploadFile(filename: String, bytes: ByteArray,
                   contentType: String,
                   readTimeoutMs: Int = 60_000): String? {
        if (pairingError() != null) return null
        val boundary = "----CybermanWatch" + System.nanoTime()
        val head = ("--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; " +
            "filename=\"$filename\"\r\n" +
            "Content-Type: $contentType\r\n\r\n")
            .toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        return try {
            conn = open("/files/upload", "POST",
                connectTimeoutMs = 3_000,
                readTimeoutMs = readTimeoutMs).apply {
                doOutput = true
                setFixedLengthStreamingMode(
                    head.size + bytes.size + tail.size)
                setRequestProperty(
                    "Content-Type",
                    "multipart/form-data; boundary=$boundary")
            }
            conn.outputStream.use { out ->
                out.write(head)
                out.write(bytes)
                out.write(tail)
            }
            if (conn.responseCode !in 200..299) return null
            val html = conn.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            ServerFormat.uploadedName(html) ?: filename
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun unreachable(): String =
        "🖥 Can't reach CybermanServer at $hostPort. Check the " +
            "iPhone 7 is plugged in, jailbroken (Dopamine), on " +
            "the same Wi-Fi, and the dashboard loads in a " +
            "browser (https). Its IP can change — the address " +
            "is set in CybermanWatch under 'CybermanServer'."

    private data class FetchOutcome(
        val body: String?, val error: String?)

    private fun fetch(path: String): FetchOutcome {
        pairingError()?.let { return FetchOutcome(null, it) }
        var conn: HttpURLConnection? = null
        return try {
            conn = open(path, "GET",
                connectTimeoutMs = 3_000, readTimeoutMs = 5_000)
            when (val code = conn.responseCode) {
                in 200..299 -> FetchOutcome(
                    conn.inputStream.bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }, null)
                401, 403 -> FetchOutcome(null,
                    "🖥 CybermanServer rejected the token " +
                        "(HTTP $code) at $hostPort — check the " +
                        "token in CybermanWatch Settings matches " +
                        "the one server-v5 printed.")
                429 -> FetchOutcome(null,
                    "🖥 CybermanServer locked out requests " +
                        "(HTTP 429, too many failed logins) at " +
                        "$hostPort — wait a minute, then check " +
                        "the token matches.")
                else -> FetchOutcome(null,
                    "🖥 CybermanServer at $hostPort answered " +
                        "HTTP $code.")
            }
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            FetchOutcome(null,
                "🖥 CybermanServer certificate doesn't match " +
                    "the pinned fingerprint — its certificate " +
                    "may have rotated, or something else " +
                    "answered. Check fingerprint.txt on the " +
                    "iPhone and re-pair it in CybermanWatch " +
                    "Settings (CybermanServer section). Nothing " +
                    "was sent. (${e.javaClass.simpleName})")
        } catch (e: Exception) {
            FetchOutcome(null, unreachable())
        } finally {
            conn?.disconnect()
        }
    }

    /** Pinned HTTPS connection; token only inside TLS. */
    private fun open(path: String, method: String,
                     connectTimeoutMs: Int,
                     readTimeoutMs: Int): HttpURLConnection {
        val conn = (URL("https://$hostPort$path").openConnection()
            as javax.net.ssl.HttpsURLConnection)
        // Pinning is the trust decision (self-signed cert, IP
        // host): the TrustManager verified the exact fingerprint
        // + validity during the handshake.
        conn.sslSocketFactory = TlsPin.socketFactory(fingerprint)
        conn.hostnameVerifier =
            javax.net.ssl.HostnameVerifier { _, _ -> true }
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Authorization", authHeader(token))
        conn.setRequestProperty("User-Agent", "CybermanWatch")
        return conn
    }

    companion object {
        fun authHeader(token: String): String =
            "Bearer " + token.trim()

        fun requestUrl(host: String, port: Int, path: String): String =
            "https://$host:$port$path"

        /**
         * Settings validation for pairing; returns an error
         * message or null when host/port/fingerprint/token are
         * all usable. Fingerprint and token are required —
         * server v5 has no unauthenticated mode to fall back to.
         */
        fun validateSettings(host: String, port: Int,
                             fingerprint: String,
                             token: String): String? = when {
            host.isBlank() ->
                "Enter the CybermanServer IP first."
            port !in 1..65535 ->
                "Port must be 1-65535 (dashboard default is 8000)."
            !TlsPin.isValid(fingerprint) ->
                "CybermanServer TLS fingerprint must be 64 hex " +
                    "characters (colons/spaces OK) — copy it " +
                    "exactly from the server-v5 update output."
            token.isBlank() ->
                "Enter the CybermanServer token the server-v5 " +
                    "update printed."
            token.any { it.isWhitespace() } ->
                "CybermanServer token must not contain spaces — " +
                    "paste it exactly as printed."
            else -> null
        }
    }
}
