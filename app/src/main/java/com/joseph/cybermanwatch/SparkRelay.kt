package com.joseph.cybermanwatch

import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom

/**
 * Spark relay over ntfy.envs.net, used as a dumb pipe between the watch/phone and
 * Spark.
 *
 * Channels: for a secret relay topic `cw-<32 lowercase hex>`, outbound
 * (app -> Spark) messages are POSTed to `<topic>-up` and inbound replies are
 * polled from `<topic>-down`. Each ntfy message body is a JSON string:
 * `{"id":"...","text":"...","ts":<epoch ms>}`.
 *
 * Security: ntfy.envs.net is a public service and the topic is the ONLY secret.
 * Anyone who learns the topic can read replies and post fake messages, so
 * the topic (and message text) must never be logged, shared, or put in URLs
 * sent anywhere else. This file deliberately does no logging at all.
 * Messages are not end-to-end encrypted; treat the relay as suitable only
 * for text that is acceptable to pass through a public relay.
 */

data class RelayMessage(val id: String, val text: String, val tsMs: Long)

object RelayTopic {
    private val PATTERN = Regex("^cw-[0-9a-f]{32}$")

    /** "cw-" + 32 lowercase hex chars (16 random bytes = 128 bits). */
    fun generate(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return "cw-" + bytes.toHex()
    }

    fun isValid(topic: String): Boolean = PATTERN.matches(topic)

    fun upTopic(topic: String): String = topic + "-up"

    fun downTopic(topic: String): String = topic + "-down"
}

object RelayCodec {
    /** 16 lowercase hex chars (8 random bytes). */
    fun newId(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        return bytes.toHex()
    }

    fun encode(msg: RelayMessage): String = MiniJson.stringify(
        linkedMapOf<String, Any?>(
            "id" to msg.id,
            "text" to msg.text,
            "ts" to msg.tsMs,
        )
    )

    /**
     * Decode one relay JSON string. Returns null on malformed JSON, missing
     * fields, a blank id, or blank text. Extra fields are tolerated; `ts`
     * must be a JSON number (epoch milliseconds).
     */
    fun decode(json: String): RelayMessage? {
        val trimmed = json.trim()
        // MiniJson.parse ignores trailing garbage, so require the whole
        // input to be a single JSON object.
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        val map = try {
            MiniJson.parse(trimmed).asMap()
        } catch (e: Exception) {
            null
        } ?: return null
        val id = map["id"].asStr()?.takeIf { it.isNotBlank() } ?: return null
        val text = map["text"].asStr()?.takeIf { it.isNotBlank() } ?: return null
        val ts = (map["ts"] as? Number)?.toLong() ?: return null
        return RelayMessage(id = id, text = text, tsMs = ts)
    }

    /**
     * Parse the newline-delimited JSON returned by ntfy's poll endpoint.
     * Returns (ntfy event time in epoch seconds, message) for each
     * `event == "message"` line whose `message` payload decodes as a
     * [RelayMessage], preserving order. Open/keepalive events, blank lines,
     * garbage lines, and undecodable payloads are skipped.
     */
    fun parseNtfyPoll(body: String): List<Pair<Long, RelayMessage>> {
        val out = ArrayList<Pair<Long, RelayMessage>>()
        for (line in body.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) continue
            val map = try {
                MiniJson.parse(trimmed).asMap()
            } catch (e: Exception) {
                null
            } ?: continue
            if (map["event"].asStr() != "message") continue
            val timeSec = (map["time"] as? Number)?.toLong() ?: continue
            val payload = map["message"] as? String ?: continue
            val msg = decode(payload) ?: continue
            out.add(timeSec to msg)
        }
        return out
    }
}

private fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v ushr 4])
        sb.append("0123456789abcdef"[v and 0x0F])
    }
    return sb.toString()
}

/**
 * Bounded duplicate filter for relay message ids. [firstSeen] returns true
 * the first time an id is presented and false on repeats, until the id is
 * evicted FIFO once more than [maxIds] ids are remembered. A non-positive
 * [maxIds] remembers nothing (every call returns true).
 */
class RelayDeduper(private val maxIds: Int = 200) {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun firstSeen(id: String): Boolean {
        if (maxIds <= 0) return true
        if (!seen.add(id)) return false
        while (seen.size > maxIds) {
            val it = seen.iterator()
            it.next()
            it.remove()
        }
        return true
    }
}

/**
 * Blocking HTTP client for the relay. Call from a background thread.
 * Neither method throws and neither logs the topic or message text.
 */
class RelayClient(
    private val topic: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    companion object {
        /**
         * Public ntfy instance both sides can reach. (ntfy.sh itself is
         * unreachable from Spark's environment, which silently broke
         * replies in 1.4.0/1.4.1; the topic/channels are unchanged, so
         * an existing relay topic keeps working with no re-setup.)
         */
        const val DEFAULT_BASE_URL = "https://ntfy.envs.net"
    }
    private val base: String = baseUrl.trimEnd('/')

    /** POST [text] to the up channel. True on any 2xx response. */
    fun sendToSpark(text: String): Boolean =
        sendToSpark(text, RelayCodec.newId())

    /**
     * POST [text] with a caller-chosen [id] (Command Center API reply
     * polling matches Spark's reply by this id). True on any 2xx.
     */
    fun sendToSpark(text: String, id: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val body = RelayCodec.encode(
                RelayMessage(
                    id = id,
                    text = text,
                    tsMs = System.currentTimeMillis(),
                )
            ).toByteArray(Charsets.UTF_8)
            conn = (URL("$base/${RelayTopic.upTopic(topic)}").openConnection()
                as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 10_000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            conn.responseCode in 200..299
        } catch (e: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Poll the down channel for replies at/after [sinceEpochSec].
     * Returns the parsed messages (possibly empty), or null on any network
     * or HTTP error so the caller can back off before retrying.
     */
    fun pollReplies(sinceEpochSec: Long): List<Pair<Long, RelayMessage>>? {
        var conn: HttpURLConnection? = null
        return try {
            val url = "$base/${RelayTopic.downTopic(topic)}" +
                "/json?poll=1&since=$sinceEpochSec"
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 15_000
                useCaches = false
            }
            if (conn.responseCode !in 200..299) {
                null
            } else {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                RelayCodec.parseNtfyPoll(body)
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
