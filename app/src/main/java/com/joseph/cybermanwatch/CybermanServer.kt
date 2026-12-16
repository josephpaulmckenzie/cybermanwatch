package com.joseph.cybermanwatch

import java.net.HttpURLConnection
import java.net.URL

/**
 * CybermanServer from the wrist (v1.9): the jailbroken iPhone 7 serves
 * JSON at http://<host>:8000/api/status and /api/files (server-v3.py).
 * Plain HTTP on the home LAN — the manifest cleartext flag already
 * permits it (same as Mac control); never port-forward the server.
 * Pure parse/format logic is unit-tested; the client is blocking, call
 * off the UI thread.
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
                "Upload from a browser: http://$hostPort/files/"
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
            append("\nDownload: http://").append(hostPort).append("/files/")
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

/** Blocking LAN client for CybermanServer. Never throws. */
class CybermanServerClient(
    private val host: String,
    private val port: Int
) {
    private val hostPort = "$host:$port"

    /** Browser URL for a server page (dashboard Files/Lights). */
    fun browserUrl(path: String): String = "http://$hostPort$path"

    fun statusText(): String {
        val body = fetch("/api/status")
            ?: return unreachable()
        return ServerFormat.status(body)
            ?: "🖥 CybermanServer answered, but not with v3 status JSON. " +
                "Update it with server-v3.py, then try 'server status' again."
    }

    /** Raw /api/files JSON, or null when unreachable (v2.1.4
     *  camera alerts merge phone snapshots in silently). */
    fun filesJson(): String? = fetch("/api/files")

    /**
     * Downloads one hosted file's bytes (v2.1.4 alert thumbnails /
     * enlarge), capped so a huge file can't exhaust memory.
     * Null when unreachable, missing, or over the cap.
     */
    fun fetchFileBytes(name: String,
                       maxBytes: Int = 15_000_000): ByteArray? {
        val encoded = java.net.URLEncoder.encode(name, "UTF-8")
            .replace("+", "%20")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$hostPort/files/$encoded")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3_000
                readTimeout = 10_000
                useCaches = false
            }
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

    fun filesText(): String {
        val body = fetch("/api/files")
            ?: return unreachable()
        return ServerFormat.files(body, hostPort)
            ?: "🖥 CybermanServer answered, but not with a file list. " +
                "Update it with server-v3.py, then try 'server files' again."
    }

    /**
     * Uploads a JPEG snapshot to /files/upload (multipart, field
     * "file" — server-v3.py). Returns the final saved filename
     * (server renames on collision, never overwrites), or null when
     * unreachable/rejected. Best-effort: callers report honestly.
     */
    fun uploadSnapshot(filename: String, jpeg: ByteArray): String? =
        uploadFile(filename, jpeg, "image/jpeg", readTimeoutMs = 15_000)

    /**
     * Uploads any alert file (JPEG snapshot or MP4 clip, v2.1.8) to
     * /files/upload. Clips get a longer read timeout; callers run
     * this off the alert path so a slow server never delays the buzz.
     */
    fun uploadFile(filename: String, bytes: ByteArray,
                   contentType: String,
                   readTimeoutMs: Int = 60_000): String? {
        val boundary = "----CybermanWatch" + System.nanoTime()
        val head = ("--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; " +
            "filename=\"$filename\"\r\n" +
            "Content-Type: $contentType\r\n\r\n")
            .toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$hostPort/files/upload").openConnection()
                as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3_000
                readTimeout = readTimeoutMs
                doOutput = true
                // Exact length: streaming avoids buffering a whole
                // clip in memory again; wrong length would corrupt it.
                setFixedLengthStreamingMode(
                    head.size + bytes.size + tail.size)
                setRequestProperty(
                    "Content-Type", "multipart/form-data; boundary=$boundary")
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
        "🖥 Can't reach CybermanServer at $hostPort. Check the iPhone 7 " +
            "is plugged in, jailbroken (Dopamine), on the same Wi-Fi, and " +
            "the dashboard loads in a browser. Its IP can change — the " +
            "address is set in CybermanWatch under 'CybermanServer'."

    private fun fetch(path: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$hostPort$path").openConnection()
                as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3_000
                readTimeout = 5_000
                useCaches = false
            }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
