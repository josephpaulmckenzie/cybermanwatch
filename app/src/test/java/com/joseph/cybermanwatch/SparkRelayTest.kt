package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

class SparkRelayTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun bypassProxyForLoopback() {
            // The fake server is on 127.0.0.1; never route it via a proxy
            // that the host JVM may have configured.
            System.setProperty("http.nonProxyHosts", "127.0.0.1|localhost|[::1]")
        }
    }

    // Fake topic only; never a real relay secret.
    private val topic = "cw-0123456789abcdef0123456789abcdef"

    @Test
    fun defaultRelayServerIsEnvsNet() {
        // Pinned: ntfy.sh is unreachable from Spark's side, so the app
        // must default to the public instance both sides can reach.
        assertEquals("https://ntfy.envs.net", RelayClient.DEFAULT_BASE_URL)
    }

    // ------------------------------------------------------------- topic

    @Test
    fun generatedTopicHasExpectedFormat() {
        val t = RelayTopic.generate()
        assertTrue(t, Regex("^cw-[0-9a-f]{32}$").matches(t))
        assertTrue(RelayTopic.isValid(t))
    }

    @Test
    fun generatedTopicsDiffer() {
        val topics = (1..20).map { RelayTopic.generate() }.toSet()
        assertEquals(20, topics.size)
        assertNotEquals(RelayTopic.generate(), RelayTopic.generate())
    }

    @Test
    fun topicValidity() {
        assertTrue(RelayTopic.isValid(topic))
        assertFalse(RelayTopic.isValid(""))
        assertFalse(RelayTopic.isValid("cw-"))
        assertFalse(RelayTopic.isValid("cw-0123456789abcdef")) // too short
        assertFalse(RelayTopic.isValid(topic + "0")) // too long
        assertFalse(RelayTopic.isValid("cw-0123456789ABCDEF0123456789abcdef")) // uppercase
        assertFalse(RelayTopic.isValid("cw-0123456789abcdef0123456789abcdeg")) // non-hex
        assertFalse(RelayTopic.isValid("0123456789abcdef0123456789abcdef")) // no prefix
        assertFalse(RelayTopic.isValid("$topic-up")) // channel name is not a topic
        assertFalse(RelayTopic.isValid(" $topic")) // surrounding space
    }

    @Test
    fun upAndDownTopicNaming() {
        assertEquals("$topic-up", RelayTopic.upTopic(topic))
        assertEquals("$topic-down", RelayTopic.downTopic(topic))
    }

    // ------------------------------------------------------------- codec

    @Test
    fun newIdFormat() {
        val id = RelayCodec.newId()
        assertTrue(id, Regex("^[0-9a-f]{16}$").matches(id))
        assertNotEquals(RelayCodec.newId(), RelayCodec.newId())
    }

    @Test
    fun codecRoundTrip() {
        val msg = RelayMessage("0123456789abcdef", "hello spark", 1_700_000_000_123L)
        assertEquals(msg, RelayCodec.decode(RelayCodec.encode(msg)))
    }

    @Test
    fun codecRoundTripUnicodeQuotesNewlines() {
        val text = "héllo \"Spark\" \\ path\nsecond line\ttabbed ⌚️✨\u0001end"
        val msg = RelayMessage("aaaaaaaaaaaaaaaa", text, 42L)
        val encoded = RelayCodec.encode(msg)
        assertFalse("encoded JSON must not contain a raw newline", encoded.contains('\n'))
        assertEquals(msg, RelayCodec.decode(encoded))
    }

    @Test
    fun decodeToleratesExtraFieldsAndWhitespace() {
        val json = """  {"id":"abc","text":"hi","ts":1700000000000,"extra":[1,2],"nested":{"x":true}}  """
        assertEquals(
            RelayMessage("abc", "hi", 1_700_000_000_000L),
            RelayCodec.decode(json),
        )
    }

    @Test
    fun decodeAcceptsTsAsFloatingNumber() {
        val msg = RelayCodec.decode("""{"id":"abc","text":"hi","ts":1700000000000.0}""")
        assertEquals(1_700_000_000_000L, msg?.tsMs)
    }

    @Test
    fun decodeMalformedReturnsNull() {
        val bad = listOf(
            "",
            "   ",
            "not json",
            "[]",
            "{}",
            """{"text":"hi","ts":1}""", // missing id
            """{"id":"abc","ts":1}""", // missing text
            """{"id":"abc","text":"hi"}""", // missing ts
            """{"id":"","text":"hi","ts":1}""", // blank id
            """{"id":"  ","text":"hi","ts":1}""", // whitespace id
            """{"id":"abc","text":"","ts":1}""", // blank text
            """{"id":"abc","text":"   ","ts":1}""", // whitespace text
            """{"id":123,"text":"hi","ts":1}""", // id not a string
            """{"id":"abc","text":123,"ts":1}""", // text not a string
            """{"id":"abc","text":"hi","ts":"1"}""", // ts not a number
            """{"id":null,"text":"hi","ts":1}""",
            """{"id":"abc","text":null,"ts":1}""",
            """{"id":"abc","text":"hi","ts":null}""",
            """{"id":"abc","text":"hi","ts":1""", // truncated
            """{"id":"abc","text":"hi","ts":1} garbage""", // trailing junk
        )
        for (json in bad) {
            assertNull("expected null for: $json", RelayCodec.decode(json))
        }
    }

    // -------------------------------------------------------- ntfy polling

    private fun ntfyLine(event: String, time: Long, message: String?): String {
        val fields = linkedMapOf<String, Any?>(
            "id" to "ntfy-$time-$event",
            "time" to time,
            "event" to event,
            "topic" to RelayTopic.downTopic(topic),
        )
        if (message != null) fields["message"] = message
        return MiniJson.stringify(fields)
    }

    @Test
    fun parseNtfyPollMixedLines() {
        val first = RelayMessage("1111111111111111", "first reply", 1_700_000_000_000L)
        val second = RelayMessage("2222222222222222", "second \"reply\"\nwith newline", 1_700_000_005_000L)
        val body = listOf(
            ntfyLine("open", 1_700_000_000L, null),
            ntfyLine("keepalive", 1_700_000_001L, null),
            "this is not json",
            "",
            """{"event":"message","time":1700000002}""", // no message payload
            ntfyLine("message", 1_700_000_003L, RelayCodec.encode(first)),
            ntfyLine("message", 1_700_000_004L, "plain text, not relay JSON"),
            ntfyLine("message", 1_700_000_005L, """{"id":"x","text":"  ","ts":1}"""),
            ntfyLine("message", 1_700_000_006L, RelayCodec.encode(second)),
            ntfyLine("keepalive", 1_700_000_007L, null),
        ).joinToString("\n")

        val parsed = RelayCodec.parseNtfyPoll(body)
        assertEquals(
            listOf(1_700_000_003L to first, 1_700_000_006L to second),
            parsed,
        )
    }

    @Test
    fun parseNtfyPollEmptyAndGarbage() {
        assertEquals(emptyList<Pair<Long, RelayMessage>>(), RelayCodec.parseNtfyPoll(""))
        assertEquals(emptyList<Pair<Long, RelayMessage>>(), RelayCodec.parseNtfyPoll("\n\n???\n{}"))
    }

    // ------------------------------------------------------------ deduper

    @Test
    fun deduperFirstAndRepeat() {
        val d = RelayDeduper()
        assertTrue(d.firstSeen("a"))
        assertTrue(d.firstSeen("b"))
        assertFalse(d.firstSeen("a"))
        assertFalse(d.firstSeen("b"))
        assertTrue(d.firstSeen("c"))
    }

    @Test
    fun deduperEvictsOldestBeyondBound() {
        val d = RelayDeduper(maxIds = 3)
        assertTrue(d.firstSeen("a"))
        assertTrue(d.firstSeen("b"))
        assertTrue(d.firstSeen("c"))
        assertFalse(d.firstSeen("a")) // still remembered, no eviction yet
        assertTrue(d.firstSeen("d")) // evicts "a" (oldest)
        assertFalse(d.firstSeen("b"))
        assertFalse(d.firstSeen("c"))
        assertFalse(d.firstSeen("d"))
        assertTrue(d.firstSeen("a")) // forgotten, so seen as new; evicts "b"
        assertTrue(d.firstSeen("b"))
    }

    @Test
    fun deduperDefaultBoundIs200() {
        val d = RelayDeduper()
        for (i in 0 until 200) assertTrue(d.firstSeen("id-$i"))
        assertFalse(d.firstSeen("id-0"))
        assertTrue(d.firstSeen("id-200")) // evicts id-0
        assertTrue(d.firstSeen("id-0"))
    }

    // -------------------------------------------------------------- client

    /** One-shot raw HTTP server capturing a single request. */
    private class FakeHttpServer(status: Int, responseBody: String) {
        data class Captured(
            val requestLine: String,
            val headers: Map<String, String>,
            val body: String,
        )

        // Prefer IPv6 loopback: some sandboxes intercept IPv4 loopback
        // connects, which would fake-fail the client tests.
        private val bound: Pair<ServerSocket, String> = try {
            val v6 = InetAddress.getByName("::1")
            ServerSocket(0, 1, v6) to "[::1]"
        } catch (e: Exception) {
            val v4 = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, v4) to "127.0.0.1"
        }
        private val server: ServerSocket get() = bound.first
        val baseUrl: String = "http://${bound.second}:${server.localPort}"
        private val captured = AtomicReference<Captured?>()
        private val failure = AtomicReference<Throwable?>()

        private val thread = Thread {
            try {
                server.soTimeout = 10_000
                server.accept().use { socket -> handle(socket, status, responseBody) }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                try { server.close() } catch (_: Exception) { }
            }
        }.apply { isDaemon = true; start() }

        private fun handle(socket: Socket, status: Int, responseBody: String) {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            // Read headers up to the blank line.
            val headerBytes = ArrayList<Byte>()
            var matched = 0
            val terminator = byteArrayOf(13, 10, 13, 10)
            while (matched < terminator.size) {
                val b = input.read()
                if (b == -1) break
                headerBytes.add(b.toByte())
                matched = if (b.toByte() == terminator[matched]) matched + 1 else 0
            }
            val headerText = String(headerBytes.toByteArray(), Charsets.UTF_8)
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            val headers = lines.drop(1).mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null
                else line.substring(0, idx).trim().lowercase() to
                    line.substring(idx + 1).trim()
            }.toMap()
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(bodyBytes, read, length - read)
                if (n == -1) break
                read += n
            }
            captured.set(
                Captured(
                    requestLine = lines.firstOrNull() ?: "",
                    headers = headers,
                    body = String(bodyBytes, 0, read, Charsets.UTF_8),
                )
            )
            val payload = responseBody.toByteArray(Charsets.UTF_8)
            val reason = if (status in 200..299) "OK" else "Error"
            val head = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${payload.size}\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                write(payload)
                flush()
            }
        }

        fun awaitCaptured(): Captured {
            thread.join(10_000)
            failure.get()?.let { throw AssertionError("fake server failed", it) }
            val c = captured.get()
            assertNotNull("fake server captured no request", c)
            return c!!
        }
    }

    @Test
    fun clientSendPostsDecodableBodyToUpTopic() {
        val server = FakeHttpServer(200, """{"id":"ntfy1","event":"message"}""")
        val client = RelayClient(topic, server.baseUrl)
        val before = System.currentTimeMillis()
        assertTrue(client.sendToSpark("hello from the watch ⌚"))
        val after = System.currentTimeMillis()

        val req = server.awaitCaptured()
        assertTrue(req.requestLine, req.requestLine.startsWith("POST /$topic-up "))
        assertTrue(
            req.headers["content-type"] ?: "",
            (req.headers["content-type"] ?: "").startsWith("text/plain"),
        )
        val msg = RelayCodec.decode(req.body)
        assertNotNull("posted body should decode: ${req.body}", msg)
        assertEquals("hello from the watch ⌚", msg!!.text)
        assertTrue(msg.id, Regex("^[0-9a-f]{16}$").matches(msg.id))
        assertTrue(msg.tsMs in before..after)
    }

    @Test
    fun clientPollParsesCannedNdjson() {
        val reply = RelayMessage("3333333333333333", "reply text", 1_700_000_010_000L)
        val ndjson = listOf(
            ntfyLine("open", 1_700_000_009L, null),
            ntfyLine("message", 1_700_000_010L, RelayCodec.encode(reply)),
        ).joinToString("\n") + "\n"
        val server = FakeHttpServer(200, ndjson)
        val client = RelayClient(topic, server.baseUrl)

        val replies = client.pollReplies(1_700_000_000L)
        assertEquals(listOf(1_700_000_010L to reply), replies)

        val req = server.awaitCaptured()
        assertTrue(
            req.requestLine,
            req.requestLine.startsWith(
                "GET /$topic-down/json?poll=1&since=1700000000 "
            ),
        )
    }

    @Test
    fun clientPollEmptyBodyIsEmptyList() {
        val server = FakeHttpServer(200, "")
        val client = RelayClient(topic, server.baseUrl)
        assertEquals(emptyList<Pair<Long, RelayMessage>>(), client.pollReplies(0L))
        server.awaitCaptured()
    }

    @Test
    fun clientHttp500SendFalsePollNull() {
        val sendServer = FakeHttpServer(500, "boom")
        assertFalse(RelayClient(topic, sendServer.baseUrl).sendToSpark("hi"))
        sendServer.awaitCaptured()

        val pollServer = FakeHttpServer(500, "boom")
        assertNull(RelayClient(topic, pollServer.baseUrl).pollReplies(0L))
        pollServer.awaitCaptured()
    }

    @Test
    fun clientNetworkErrorSendFalsePollNull() {
        // Reserve then release a port so nothing is listening on it.
        val v6 = InetAddress.getByName("::1")
        val port = ServerSocket(0, 1, v6).use { it.localPort }
        val client = RelayClient(topic, "http://[::1]:$port")
        assertFalse(client.sendToSpark("hi"))
        assertNull(client.pollReplies(0L))
    }
}
