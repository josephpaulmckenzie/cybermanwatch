package com.joseph.cybermanwatch

import com.joseph.cybermanwatch.MacCommandParser.MacAction as Action
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * MacControl tests: parser, pure MacHttp helpers, and MacClient against
 * a fake CybermanMac agent on a raw ServerSocket (loopback, ephemeral
 * port). Fake token only — never a real pairing token.
 */
class MacControlTest {

    companion object {
        private const val FAKE_TOKEN = "fake-test-token-123"

        @JvmStatic
        @BeforeClass
        fun noProxyForLoopback() {
            // A proxy configured in the test JVM must not swallow the
            // loopback fake-agent requests.
            System.setProperty("http.nonProxyHosts",
                "127.0.0.1|localhost|[::1]")
        }
    }

    // ------------------------------------------------------------- parser

    @Test fun parseStatusAndEmpty() {
        assertEquals(Action.Status, MacCommandParser.parse(""))
        assertEquals(Action.Status, MacCommandParser.parse("   "))
        assertEquals(Action.Status, MacCommandParser.parse("status"))
        assertEquals(Action.Status, MacCommandParser.parse("  STATUS "))
    }

    @Test fun parsePowerVerbsCaseInsensitive() {
        assertEquals(Action.Lock, MacCommandParser.parse("lock"))
        assertEquals(Action.Lock, MacCommandParser.parse("LOCK"))
        assertEquals(Action.Sleep, MacCommandParser.parse("Sleep"))
        assertEquals(Action.Wake, MacCommandParser.parse("wake"))
    }

    @Test fun parseScreenshotAliases() {
        assertEquals(Action.Screenshot, MacCommandParser.parse("screenshot"))
        assertEquals(Action.Screenshot, MacCommandParser.parse("screen"))
        assertEquals(Action.Screenshot, MacCommandParser.parse("SHOT"))
    }

    @Test fun parseSayPreservesCase() {
        assertEquals(Action.Say("Hello There, Joseph"),
            MacCommandParser.parse("say Hello There, Joseph"))
        assertEquals(Action.Say("LOUD and Clear"),
            MacCommandParser.parse("SAY  LOUD and Clear"))
    }

    @Test fun parseOpenPreservesTarget() {
        assertEquals(Action.Open("Safari"), MacCommandParser.parse("open Safari"))
        assertEquals(Action.Open("https://Example.com/Path"),
            MacCommandParser.parse("OPEN https://Example.com/Path"))
        assertEquals(Action.Open("Visual Studio Code"),
            MacCommandParser.parse("open Visual Studio Code"))
    }

    @Test fun parseHelp() {
        assertEquals(Action.Help, MacCommandParser.parse("help"))
        assertEquals(Action.Help, MacCommandParser.parse("HELP"))
    }

    @Test fun parseInvalidCarriesUsage() {
        for (bad in listOf("banana", "reboot", "lock now", "status please",
                           "say", "open", "help lock")) {
            val a = MacCommandParser.parse(bad)
            assertTrue("$bad -> $a", a is Action.Invalid)
            assertTrue((a as Action.Invalid).message.contains("mac status"))
            assertTrue(a.message.contains("mac lock"))
        }
        assertTrue(MacCommandParser.USAGE.contains("mac screenshot"))
        assertTrue(MacCommandParser.USAGE.contains("mac say"))
        assertTrue(MacCommandParser.USAGE.contains("mac open"))
    }

    // ------------------------------------------------------------ baseUrl

    @Test fun baseUrlPlainHosts() {
        assertEquals("http://192.168.1.20:8765",
            MacHttp.baseUrl("192.168.1.20", 8765))
        assertEquals("http://macbook.local:8765",
            MacHttp.baseUrl("macbook.local", 8765))
        assertEquals("http://joseph-mac.tail1234.ts.net:8765",
            MacHttp.baseUrl("joseph-mac.tail1234.ts.net", 8765))
        assertEquals("http://192.168.1.20:9000",
            MacHttp.baseUrl("  192.168.1.20  ", 9000))
    }

    @Test fun baseUrlStripsSchemeSlashAndPath() {
        assertEquals("http://192.168.1.20:8765",
            MacHttp.baseUrl("http://192.168.1.20", 8765))
        assertEquals("http://192.168.1.20:8765",
            MacHttp.baseUrl("http://192.168.1.20/", 8765))
        assertEquals("http://mac.local:8765",
            MacHttp.baseUrl("http://mac.local/api/status", 8765))
        assertEquals("http://mac.local:8765",
            MacHttp.baseUrl("https://mac.local/", 8765))
        assertEquals("http://mac.local:8765",
            MacHttp.baseUrl("HTTP://mac.local", 8765))
    }

    @Test fun baseUrlEmbeddedPortWins() {
        assertEquals("http://192.168.1.20:9999",
            MacHttp.baseUrl("192.168.1.20:9999", 8765))
        assertEquals("http://mac.local:9999",
            MacHttp.baseUrl("http://mac.local:9999/", 8765))
    }

    @Test fun baseUrlIpv6AndBlank() {
        assertEquals("http://[::1]:8765", MacHttp.baseUrl("[::1]", 8765))
        assertEquals("http://[::1]:8765", MacHttp.baseUrl("::1", 8765))
        assertEquals("http://[fe80::1]:9999",
            MacHttp.baseUrl("[fe80::1]:9999", 8765))
        assertEquals("", MacHttp.baseUrl("", 8765))
        assertEquals("", MacHttp.baseUrl("   ", 8765))
        assertEquals("", MacHttp.baseUrl("http://", 8765))
    }

    // -------------------------------------------------------- errorMessage

    @Test fun errorMessage401() {
        val withJson = MacHttp.errorMessage(401,
            """{"ok":false,"error":"bad or missing pairing token"}""",
            "192.168.1.20", 8765)
        assertTrue(withJson, withJson.contains("401"))
        assertTrue(withJson, withJson.contains("pairing token"))
        assertTrue(withJson, withJson.contains("192.168.1.20:8765"))
        assertTrue(withJson, withJson.contains("bad or missing pairing token"))

        val bare = MacHttp.errorMessage(401, "", "mac.local", 8765)
        assertTrue(bare, bare.contains("auth failed"))
        assertTrue(bare, bare.contains("pairing token"))
        assertFalse(bare, bare.contains("Agent said"))
    }

    @Test fun errorMessage404() {
        val withJson = MacHttp.errorMessage(404,
            """{"error":"not found"}""", "mac.local", 8765)
        assertTrue(withJson, withJson.contains("404"))
        assertTrue(withJson, withJson.contains("too old"))
        assertTrue(withJson, withJson.contains("not found"))

        val bare = MacHttp.errorMessage(404, "<html>nope</html>",
            "mac.local", 8765)
        assertTrue(bare, bare.contains("404"))
        assertTrue(bare, bare.contains("too old"))
    }

    @Test fun errorMessage500And501SurfaceServerText() {
        val e500 = MacHttp.errorMessage(500,
            """{"ok":false,"error":"screencapture failed (grant Screen Recording permission)"}""",
            "mac.local", 8765)
        assertTrue(e500, e500.contains("500"))
        assertTrue(e500, e500.contains("Screen Recording"))

        val e500Bare = MacHttp.errorMessage(500, "boom", "mac.local", 8765)
        assertTrue(e500Bare, e500Bare.contains("500"))
        assertTrue(e500Bare, e500Bare.contains("boom"))

        val e500Empty = MacHttp.errorMessage(500, "", "mac.local", 8765)
        assertTrue(e500Empty, e500Empty.contains("500"))
        assertFalse(e500Empty, e500Empty.contains("Agent said"))

        val e501 = MacHttp.errorMessage(501,
            """{"error":"macOS only (agent is running on linux)"}""",
            "mac.local", 8765)
        assertTrue(e501, e501.contains("501"))
        assertTrue(e501, e501.contains("macOS only"))

        // Malformed JSON body must not crash error formatting.
        val malformed = MacHttp.errorMessage(500, "{not json",
            "mac.local", 8765)
        assertTrue(malformed, malformed.contains("500"))
    }

    // ------------------------------------------------------ summarizeStatus

    @Test fun summarizeFull() {
        val ping = mapOf<String, Any?>(
            "ok" to true, "name" to "CybermanMac", "version" to "2.3",
            "host" to "Josephs-MacBook-Pro.local", "os" to "darwin")
        val status = mapOf<String, Any?>(
            "ok" to true, "os" to "darwin",
            "time" to "2026-12-13T20:16:52-05:00",
            "host" to "Josephs-MacBook-Pro.local",
            "diskFreeGB" to 123.44, "diskTotalGB" to 500.0,
            "battery" to "-InternalBattery-0 (id=123) 85%; discharging; 4:12 remaining present: true",
            "uptime" to "20:16 up 3 days, 4:12, 2 users, load averages: 1.1 1.2 1.3",
            "volume" to 40L, "wifi" to "HomeNet")
        val s = MacHttp.summarizeStatus(ping, status)
        assertTrue(s, s.contains("Josephs-MacBook-Pro.local"))
        assertTrue(s, s.contains("online"))
        assertTrue(s, s.contains("CybermanMac"))
        assertTrue(s, s.contains("v2.3"))
        assertTrue(s, s.contains("macOS"))
        assertTrue(s, s.contains("85% (discharging)"))
        assertTrue(s, s.contains("HomeNet"))
        assertTrue(s, s.contains("123.4 GB free of 500 GB"))
        assertTrue(s, s.contains("40%"))
        assertTrue(s, s.contains("3 days, 4:12"))
        assertFalse(s, s.contains("load average"))
        assertTrue(s, s.contains("20:16"))
    }

    @Test fun summarizePartialAndNull() {
        val pingOnly = MacHttp.summarizeStatus(
            mapOf("name" to "CybermanMac", "version" to "2.0",
                  "host" to "mac.local", "os" to "darwin"), null)
        assertTrue(pingOnly, pingOnly.contains("mac.local"))
        assertTrue(pingOnly, pingOnly.contains("v2.0"))
        assertFalse(pingOnly, pingOnly.contains("Battery"))
        assertFalse(pingOnly, pingOnly.contains("Disk"))

        val statusOnly = MacHttp.summarizeStatus(null,
            mapOf("host" to "mac.local", "wifi" to "HomeNet"))
        assertTrue(statusOnly, statusOnly.contains("mac.local"))
        assertTrue(statusOnly, statusOnly.contains("HomeNet"))
        assertFalse(statusOnly, statusOnly.contains("Agent:"))

        val neither = MacHttp.summarizeStatus(null, null)
        assertTrue(neither, neither.contains("no status info"))

        val empty = MacHttp.summarizeStatus(emptyMap(), emptyMap())
        assertTrue(empty, empty.contains("online"))
    }

    @Test fun summarizeToleratesAlternateTypes() {
        val s = MacHttp.summarizeStatus(null, mapOf<String, Any?>(
            "host" to "mac.local",
            "battery" to 72L,
            "diskFreeGB" to "50.5",
            "volume" to "30",
            "uptimeSeconds" to 90_061L,
            "wifi" to "You are not associated with an AirPort network."))
        assertTrue(s, s.contains("72%"))
        assertTrue(s, s.contains("50.5 GB free"))
        assertFalse(s, s.contains("of"))
        assertTrue(s, s.contains("30%"))
        assertTrue(s, s.contains("1d 1h"))
        assertTrue(s, s.contains("not connected"))
    }

    // ---------------------------------------------------- fake agent server

    private class RecordedRequest(
        val method: String, val path: String,
        val headers: Map<String, String>, val body: String)

    private class FakeReply(val code: Int, val contentType: String,
                            val bytes: ByteArray) {
        constructor(code: Int, json: String) :
            this(code, "application/json", json.toByteArray(Charsets.UTF_8))
    }

    /** Minimal one-request-per-connection HTTP server for the fake
     *  agent; with [tlsContext] it serves the same HTTP over TLS
     *  (pinned-agent tests, v2.4.2). */
    private class FakeAgent(
        private val tlsContext: javax.net.ssl.SSLContext? = null,
        private val handler: (RecordedRequest) -> FakeReply
    ) : AutoCloseable {
        private fun bind(addr: InetAddress): ServerSocket =
            tlsContext?.serverSocketFactory
                ?.createServerSocket(0, 16, addr)
                ?: ServerSocket(0, 16, addr)
        val requests: MutableList<RecordedRequest> =
            Collections.synchronizedList(ArrayList())
        // Prefer IPv6 loopback: some sandboxes intercept IPv4 loopback
        // connects, which would fake-fail every client test. Falls back
        // to 127.0.0.1 where IPv6 is unavailable.
        private val bound: Pair<ServerSocket, InetAddress> = try {
            val v6 = InetAddress.getByName("::1")
            bind(v6) to v6
        } catch (e: Exception) {
            val v4 = InetAddress.getByName("127.0.0.1")
            bind(v4) to v4
        }
        private val server: ServerSocket get() = bound.first
        private val bindAddress: InetAddress get() = bound.second
        val port: Int get() = server.localPort
        val hostForClient: String
            get() = if (bindAddress is java.net.Inet6Address) "[::1]"
                    else "127.0.0.1"
        @Volatile private var running = true
        private val worker = thread(isDaemon = true, name = "fake-mac-agent") {
            while (running) {
                val socket = try { server.accept() } catch (e: Exception) { break }
                try { handle(socket) } catch (e: Exception) { /* test asserts */ }
            }
        }

        private fun handle(socket: Socket) {
            socket.soTimeout = 5_000
            socket.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val head = StringBuilder()
                var matched = 0
                while (matched < 4) {
                    val b = input.read()
                    if (b < 0) return
                    head.append(b.toChar())
                    matched = when {
                        matched == 0 && b == '\r'.code -> 1
                        matched == 1 && b == '\n'.code -> 2
                        matched == 2 && b == '\r'.code -> 3
                        matched == 3 && b == '\n'.code -> 4
                        b == '\r'.code -> 1
                        else -> 0
                    }
                }
                val lines = head.toString().split("\r\n")
                val first = lines.first().split(" ")
                val headers = lines.drop(1).filter { it.contains(':') }
                    .associate {
                        it.substringBefore(':').trim().lowercase() to
                            it.substringAfter(':').trim()
                    }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyBytes = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(bodyBytes, read, len - read)
                    if (n < 0) break
                    read += n
                }
                val req = RecordedRequest(
                    first.getOrElse(0) { "" }, first.getOrElse(1) { "" },
                    headers, String(bodyBytes, Charsets.UTF_8))
                requests.add(req)
                val reply = handler(req)
                val reason = when (reply.code) {
                    200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"
                    404 -> "Not Found"; 500 -> "Internal Server Error"
                    501 -> "Not Implemented"; else -> "X"
                }
                val out = s.getOutputStream()
                out.write(("HTTP/1.1 ${reply.code} $reason\r\n" +
                    "Content-Type: ${reply.contentType}\r\n" +
                    "Content-Length: ${reply.bytes.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                out.write(reply.bytes)
                out.flush()
            }
        }

        override fun close() {
            running = false
            try { server.close() } catch (e: Exception) { }
            worker.join(2_000)
        }
    }

    private fun clientFor(agent: FakeAgent, token: String = FAKE_TOKEN) =
        MacClient(agent.hostForClient, agent.port, token)

    private fun textOf(result: MacResult): String {
        assertTrue("expected Text, got $result", result is MacResult.Text)
        return (result as MacResult.Text).message
    }

    // --------------------------------------------------------- client tests

    @Test fun clientLockSendsAuthAndBody() {
        FakeAgent { req ->
            assertEquals("POST", req.method)
            assertEquals("/api/power", req.path)
            FakeReply(200, """{"ok":true,"action":"lock","note":"display slept (keystroke lock failed)"}""")
        }.use { agent ->
            val msg = textOf(clientFor(agent).execute(Action.Lock))
            assertTrue(msg, msg.contains("locked"))
            assertTrue(msg, msg.contains("display slept"))
            assertEquals(1, agent.requests.size)
            val req = agent.requests[0]
            assertEquals("Bearer $FAKE_TOKEN", req.headers["authorization"])
            val body = MiniJson.parse(req.body).asMap()!!
            assertEquals("lock", body["action"])
            assertFalse(msg.contains(FAKE_TOKEN))
        }
    }

    @Test fun clientSleepWakeSayOpen() {
        FakeAgent { req ->
            when (req.path) {
                "/api/power" -> FakeReply(200, """{"ok":true}""")
                "/api/say" -> FakeReply(200, """{"ok":true}""")
                "/api/open" -> FakeReply(200, """{"ok":true}""")
                else -> FakeReply(404, """{"error":"nope"}""")
            }
        }.use { agent ->
            val client = clientFor(agent)
            assertTrue(textOf(client.execute(Action.Sleep)).contains("sleep"))
            assertTrue(textOf(client.execute(Action.Wake)).contains("Wake"))
            assertTrue(textOf(client.execute(Action.Say("Hello Joseph")))
                .contains("Hello Joseph"))
            assertTrue(textOf(client.execute(Action.Open("Safari")))
                .contains("Safari"))
            assertTrue(textOf(client.execute(
                Action.Open("https://example.com/x")))
                .contains("https://example.com/x"))
            assertTrue(textOf(client.execute(Action.Open("example.com")))
                .contains("https://example.com"))

            val bodies = agent.requests.map { MiniJson.parse(it.body).asMap()!! }
            assertEquals("sleep", bodies[0]["action"])
            assertEquals("wake", bodies[1]["action"])
            assertEquals("Hello Joseph", bodies[2]["text"])
            assertEquals("Safari", bodies[3]["app"])
            assertEquals("https://example.com/x", bodies[4]["url"])
            assertEquals("https://example.com", bodies[5]["url"])
            assertTrue(agent.requests.all {
                it.headers["authorization"] == "Bearer $FAKE_TOKEN" })
            // The shell endpoint must never be touched.
            assertTrue(agent.requests.none { it.path.contains("shell") })
        }
    }

    @Test fun clientStatusCombinesPingAndStatus() {
        FakeAgent { req ->
            when (req.path) {
                "/api/ping" -> FakeReply(200,
                    """{"ok":true,"name":"CybermanMac","version":"2.3","host":"mac.local","os":"darwin"}""")
                "/api/status" -> FakeReply(200,
                    """{"ok":true,"os":"darwin","host":"mac.local","battery":"85%; charging; 1:00 remaining","wifi":"HomeNet","diskFreeGB":100.0,"diskTotalGB":500.0}""")
                else -> FakeReply(404, """{"error":"nope"}""")
            }
        }.use { agent ->
            val msg = textOf(clientFor(agent).execute(Action.Status))
            assertTrue(msg, msg.contains("mac.local"))
            assertTrue(msg, msg.contains("v2.3"))
            assertTrue(msg, msg.contains("85% (charging)"))
            assertTrue(msg, msg.contains("HomeNet"))
            assertTrue(msg, msg.contains("100 GB free of 500 GB"))
            assertEquals(listOf("/api/ping", "/api/status"),
                agent.requests.map { it.path })
        }
    }

    @Test fun client401MapsToAuthError() {
        FakeAgent {
            FakeReply(401, """{"ok":false,"error":"bad or missing pairing token"}""")
        }.use { agent ->
            val msg = textOf(clientFor(agent, token = "wrong-fake-token")
                .execute(Action.Lock))
            assertTrue(msg, msg.contains("401"))
            assertTrue(msg, msg.contains("pairing token"))
            assertFalse(msg, msg.contains("wrong-fake-token"))
        }
    }

    @Test fun client404And500MapToHonestErrors() {
        FakeAgent { req ->
            if (req.path == "/api/power")
                FakeReply(404, """{"error":"not found"}""")
            else FakeReply(500, """{"error":"pmset exploded"}""")
        }.use { agent ->
            val client = clientFor(agent)
            val m404 = textOf(client.execute(Action.Lock))
            assertTrue(m404, m404.contains("404"))
            assertTrue(m404, m404.contains("too old"))
            val m500 = textOf(client.execute(Action.Say("hi")))
            assertTrue(m500, m500.contains("500"))
            assertTrue(m500, m500.contains("pmset exploded"))
        }
    }

    @Test fun clientMalformedJsonIsReported() {
        FakeAgent { FakeReply(200, "this is not json{{{") }.use { agent ->
            val msg = textOf(clientFor(agent).execute(Action.Lock))
            assertTrue(msg, msg.contains("malformed JSON"))
        }
    }

    @Test fun clientScreenshotReturnsPhoto() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(),
            0xE0.toByte()) + ByteArray(4096) { (it % 251).toByte() } +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        FakeAgent { req ->
            assertEquals("/api/screenshot?w=1280", req.path)
            FakeReply(200, "image/jpeg", jpeg)
        }.use { agent ->
            val result = clientFor(agent).execute(Action.Screenshot)
            assertTrue("expected Photo, got $result", result is MacResult.Photo)
            result as MacResult.Photo
            assertArrayEquals(jpeg, result.jpeg)
            assertTrue(result.caption, result.caption.contains("screenshot"))
            assertTrue(result.caption,
                result.caption.contains("${agent.hostForClient}:${agent.port}"))
            assertEquals("Bearer $FAKE_TOKEN",
                agent.requests[0].headers["authorization"])
        }
    }

    @Test fun clientScreenshotNonJpegIsTextError() {
        var call = 0
        FakeAgent {
            call++
            if (call == 1) FakeReply(200, "image/jpeg",
                "definitely not a jpeg, just text padding......"
                    .toByteArray(Charsets.UTF_8))
            else FakeReply(200, "image/jpeg",
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2))
        }.use { agent ->
            val client = clientFor(agent)
            val m1 = textOf(client.execute(Action.Screenshot))
            assertTrue(m1, m1.contains("aren't a JPEG"))
            // JPEG magic but implausibly tiny is also rejected.
            val m2 = textOf(client.execute(Action.Screenshot))
            assertTrue(m2, m2.contains("aren't a JPEG"))
        }
    }

    @Test fun clientScreenshotServerErrorSurfaces() {
        FakeAgent {
            FakeReply(500,
                """{"ok":false,"error":"screencapture failed (grant Screen Recording permission to the agent/Terminal)"}""")
        }.use { agent ->
            val msg = textOf(clientFor(agent).execute(Action.Screenshot))
            assertTrue(msg, msg.contains("500"))
            assertTrue(msg, msg.contains("Screen Recording"))
        }
    }

    @Test fun clientConnectionRefusedIsUnreachable() {
        // Bind then release a loopback port so nothing listens there.
        // Same IPv6-first choice as FakeAgent (sandbox IPv4 intercept).
        val (probe, deadHost) = try {
            ServerSocket(0, 1, InetAddress.getByName("::1")) to "[::1]"
        } catch (e: Exception) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) to "127.0.0.1"
        }
        val deadPort = probe.localPort
        probe.close()
        val msg = textOf(MacClient(deadHost, deadPort, FAKE_TOKEN)
            .execute(Action.Status))
        assertTrue(msg, msg.contains("unreachable"))
        assertTrue(msg, msg.contains("$deadHost:$deadPort"))
        assertTrue(msg, msg.contains("same Wi-Fi"))
        assertFalse(msg, msg.contains(FAKE_TOKEN))
    }

    @Test fun clientHelpInvalidAndSetupNeedNoNetwork() {
        // Port 1 on loopback would refuse instantly if it were contacted;
        // help/invalid/setup replies must not depend on the network.
        val client = MacClient("127.0.0.1", 1, FAKE_TOKEN)
        assertEquals(MacCommandParser.USAGE, textOf(client.execute(Action.Help)))
        assertEquals("custom usage",
            textOf(client.execute(Action.Invalid("custom usage"))))

        val noHost = textOf(MacClient("", 8765, FAKE_TOKEN)
            .execute(Action.Status))
        assertTrue(noHost, noHost.contains("isn't set up"))
        val noToken = textOf(MacClient("127.0.0.1", 8765, " ")
            .execute(Action.Lock))
        assertTrue(noToken, noToken.contains("pairing token"))
    }

    // ------------------------------------------- cleartext regression
    // 1.4.0-1.5.0 shipped Mac control that could never connect: the
    // agent is plain HTTP on the LAN, targetSdk is 34, and the
    // manifest had no usesCleartextTraffic, so Android blocked every
    // request before it left the phone. These tests pin the fix and
    // the invariant that makes the global flag safe: the only http://
    // URLs the app constructs are home-LAN ones (MacControl's agent,
    // CybermanServer status/files, PhoneApi status text); everything
    // off-LAN is hardcoded https://.

    /** Locate a project file from wherever the test JVM was launched. */
    private fun projectFile(vararg relPaths: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
            .absoluteFile
        repeat(5) {
            for (rel in relPaths) {
                val f = File(dir, rel)
                if (f.isFile) return f
            }
            dir = dir?.parentFile
        }
        throw AssertionError(
            "could not locate ${relPaths.joinToString()} from " +
                System.getProperty("user.dir"))
    }

    @Test fun manifestPermitsCleartextForLanMacAgent() {
        val manifest = projectFile(
            "app/src/main/AndroidManifest.xml",
            "src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest must set usesCleartextTraffic=\"true\" " +
                "or Mac control cannot reach the plain-HTTP LAN agent",
            manifest.contains("android:usesCleartextTraffic=\"true\""))
    }

    @Test fun onlyLanCodeConstructsHttpUrls() {
        val manifest = projectFile(
            "app/src/main/AndroidManifest.xml",
            "src/main/AndroidManifest.xml")
        val javaRoot = File(manifest.parentFile,
            "java/com/joseph/cybermanwatch")
        val sources = javaRoot.listFiles { f -> f.extension == "kt" }
            ?.toList().orEmpty()
        assertTrue("expected Kotlin sources in $javaRoot",
            sources.size >= 10)
        for (src in sources) {
            if (src.name in setOf(
                    "MacControl.kt", "CybermanServer.kt", "PhoneApi.kt")
            ) continue
            // Strip comments so doc mentions of http:// don't count;
            // only string literals that build a URL matter. The
            // "mac open" http:// check lives in MacControl itself.
            // Block comments and whole-line // comments only: a
            // blanket // strip would also eat the // inside a real
            // "http://..." literal and hide exactly what we check for.
            val code = src.readText()
                .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
                .lines()
                .filterNot { it.trimStart().startsWith("//") }
                .joinToString("\n")
            assertFalse(
                "${src.name} constructs an http:// URL; cleartext " +
                    "must stay confined to home-LAN code",
                code.contains("\"http://"))
        }
    }

    @Test fun requestFailureMessageHints() {
        val cleartext = MacHttp.requestFailureMessage(
            "192.168.1.5:8765",
            IOException("Cleartext HTTP traffic to 192.168.1.5 not permitted"))
        assertTrue(cleartext, cleartext.contains("cleartext"))
        assertTrue(cleartext, cleartext.contains("Update CybermanWatch"))

        val generic = MacHttp.requestFailureMessage(
            "192.168.1.5:8765", IOException("Connection reset"))
        assertTrue(generic, generic.contains("failed"))
        assertTrue(generic, generic.contains("firewall"))
        assertTrue(generic, generic.contains("192.168.1.5:8765"))
    }

    // ------------------------------------------ Mac camera LAN client

    @Test fun macCameraUrlNormalizesHostForms() {
        val path = "/api/lan/maccamera/status"
        for (host in listOf(
            "192.168.254.79", " 192.168.254.79 ",
            "http://192.168.254.79", "http://192.168.254.79/",
            "https://192.168.254.79/", "192.168.254.79.",
            "user@192.168.254.79", "192.168.254.79/api/status")) {
            assertEquals(host,
                "https://192.168.254.79:8772$path",
                MacCameraLanClient.requestUrl(host, path))
        }
        assertEquals("", MacCameraLanClient.requestUrl("", path))
        assertEquals("", MacCameraLanClient.requestUrl("http://", path))
    }

    @Test fun macCameraUrlEmbeddedAgentPortNeverOverrides8772() {
        val path = "/api/lan/maccamera/status"
        for (host in listOf(
            "192.168.254.79:8765", "http://192.168.254.79:8765/",
            "mac.local:8765", "[::1]:8765")) {
            val url = MacCameraLanClient.requestUrl(host, path)
            assertTrue(host, url.contains(":8772$path"))
            assertFalse(host, url.contains(":8765"))
        }
        assertEquals("https://[::1]:8772$path",
            MacCameraLanClient.requestUrl("::1", path))
        // The agent client keeps its embedded-port-wins behavior.
        assertEquals("http://192.168.254.79:8765",
            MacHttp.baseUrl("192.168.254.79:8765", 9999))
    }

    @Test fun macCameraTokenTrimmed() {
        assertEquals("Bearer abc123",
            MacCameraLanClient.authHeader("  abc123\n"))
        assertEquals("Bearer abc123",
            MacCameraLanClient.authHeader("abc123"))
    }

    @Test fun macCameraHttpErrorsDistinguished() {
        val auth = MacCameraLanClient.httpError(
            401, "{\"error\":\"unauthorized\",\"ok\":false}",
            "192.168.254.79:8765", FAKE_TOKEN)
        assertTrue(auth, auth.contains("HTTP 401"))
        assertTrue(auth, auth.contains("auth"))
        assertTrue(auth, auth.contains("192.168.254.79:8772"))
        assertTrue(auth, auth.contains("unauthorized"))
        assertFalse(auth, auth.contains(FAKE_TOKEN))

        val lockout = MacCameraLanClient.httpError(
            429, "{\"error\":\"locked out\"}", "mac.local", FAKE_TOKEN)
        assertTrue(lockout, lockout.contains("HTTP 429"))
        assertTrue(lockout, lockout.contains("locked out"))
        assertFalse(lockout, lockout.contains(FAKE_TOKEN))

        val missing = MacCameraLanClient.httpError(
            404, "not found", "mac.local", FAKE_TOKEN)
        assertTrue(missing, missing.contains("HTTP 404"))
        assertTrue(missing, missing.contains("v1.8.2"))
    }

    @Test fun macCameraTransportErrorNamesException() {
        val msg = MacCameraLanClient.transportError(
            "http://192.168.254.79:8765/",
            java.net.ConnectException("Connection refused"), FAKE_TOKEN)
        assertTrue(msg, msg.contains("ConnectException"))
        assertTrue(msg, msg.contains("Connection refused"))
        assertTrue(msg, msg.contains("192.168.254.79:8772"))
        assertFalse(msg, msg.contains(FAKE_TOKEN))
    }

    @Test fun macCameraSensitivityPathAndBlankSetup() {
        // v2.1.7: POST /api/lan/maccamera/sensitivity on :8772.
        assertEquals(
            "https://192.168.254.79:8772" +
                "/api/lan/maccamera/sensitivity",
            MacCameraLanClient.requestUrl("192.168.254.79:8765",
                "/api/lan/maccamera/sensitivity"))
        val noHost = MacCameraLanClient.setSensitivity(
            "", FAKE_TOKEN, "a".repeat(64), "high")
        assertEquals(false, noHost["ok"])
        assertTrue(noHost["error"].toString()
            .contains("No Mac address"))
        val noToken = MacCameraLanClient.setSensitivity(
            "192.168.254.79", "  ", "a".repeat(64), "high")
        assertEquals(false, noToken["ok"])
        assertTrue(noToken["error"].toString()
            .contains("No Mac token"))
    }

    @Test fun macCameraBlankSetupIsDiagnosticNotNull() {
        val noHost = MacCameraLanClient.status("", FAKE_TOKEN, "a".repeat(64))
        assertEquals(false, noHost["ok"])
        assertTrue(noHost["error"].toString().contains("No Mac address"))
        val noToken = MacCameraLanClient.status("192.168.254.79", "  ", "a".repeat(64))
        assertEquals(false, noToken["ok"])
        assertTrue(noToken["error"].toString().contains("No Mac token"))
    }

    // ------------------------------------- Mac-agent TLS pinning (v2.4.2)

    private val fakePin = "0123456789abcdef".repeat(4)

    @Test fun baseUrlSchemeDecidedByFingerprintOnly() {
        assertEquals("http://192.168.1.20:8765",
            MacHttp.baseUrl("192.168.1.20", 8765, ""))
        assertEquals("http://192.168.1.20:8765",
            MacHttp.baseUrl("https://192.168.1.20", 8765, "  "))
        assertEquals("https://192.168.1.20:8765",
            MacHttp.baseUrl("192.168.1.20", 8765, fakePin))
        // A typed http:// host can never downgrade a pinned client.
        assertEquals("https://192.168.1.20:8765",
            MacHttp.baseUrl("http://192.168.1.20", 8765, fakePin))
        // Malformed-but-set still means https (client rejects it
        // before sending; it must never become plain HTTP).
        assertEquals("https://192.168.1.20:8765",
            MacHttp.baseUrl("192.168.1.20", 8765, "not-hex"))
        assertTrue(MacHttp.agentTlsPinned(fakePin))
        assertFalse(MacHttp.agentTlsPinned(""))
        assertFalse(MacHttp.agentTlsPinned("  "))
    }

    @Test fun agentTransportTextWarnsOnLegacyHttp() {
        val legacy = MacHttp.agentTransportText("")
        assertTrue(legacy, legacy.contains("legacy plain HTTP"))
        assertTrue(legacy, legacy.contains("not encrypted"))
        val pinned = MacHttp.agentTransportText(fakePin)
        assertTrue(pinned, pinned.contains("pinned HTTPS"))
        assertTrue(pinned, pinned.contains("never fall back"))
    }

    @Test fun clientMalformedFingerprintSendsNothing() {
        FakeAgent { FakeReply(200, "{\"ok\":true}") }.use { agent ->
            val msg = textOf(MacClient(
                agent.hostForClient, agent.port, FAKE_TOKEN, "not-hex")
                .execute(Action.Lock))
            assertTrue(msg, msg.contains("not 64 hex"))
            assertTrue(msg, msg.contains("will not fall back"))
            assertEquals(0, agent.requests.size)
            assertFalse(msg.contains(FAKE_TOKEN))
        }
    }

    /** Self-signed TLS context + its SHA-256 fingerprint, like the
     *  agent would present. Fake identity, generated per test. */
    private fun fakeAgentTls(): Pair<javax.net.ssl.SSLContext, String> {
        val keyPair = SelfSignedCert.generateKeyPair()
        val der = SelfSignedCert.generate(
            keyPair, "CybermanMac Agent",
            java.math.BigInteger.valueOf(11),
            java.util.Calendar.getInstance().apply {
                add(java.util.Calendar.DAY_OF_YEAR, -1) }.time,
            java.util.Calendar.getInstance().apply {
                add(java.util.Calendar.YEAR, 10) }.time)
        val cert = SelfSignedCert.parse(der)
        val password = CharArray(0)
        val ks = java.security.KeyStore.getInstance("PKCS12")
            .apply { load(null, password) }
        ks.setKeyEntry("mac-agent", keyPair.private, password,
            arrayOf(cert))
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(
            javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, null)
        return ctx to TlsPin.fingerprintOf(cert)
    }

    @Test fun clientPinnedTlsStatusLockSayOpenScreenshot() {
        val (ctx, pin) = fakeAgentTls()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(4096) { (it % 251).toByte() }
        FakeAgent(ctx) { req ->
            when (req.path) {
                "/api/ping" -> FakeReply(200,
                    "{\"ok\":true,\"name\":\"CybermanMac\"," +
                        "\"version\":\"2.4\",\"host\":\"mac.local\"," +
                        "\"os\":\"darwin\"}")
                "/api/status" -> FakeReply(200,
                    "{\"ok\":true,\"host\":\"mac.local\"}")
                "/api/screenshot?w=1280" ->
                    FakeReply(200, "image/jpeg", jpeg)
                else -> FakeReply(200, "{\"ok\":true}")
            }
        }.use { agent ->
            // Colon/uppercase form, as an agent might print it.
            val printed = pin.uppercase().chunked(2).joinToString(":")
            val client = MacClient(agent.hostForClient, agent.port,
                FAKE_TOKEN, printed)
            assertTrue(textOf(client.execute(Action.Status))
                .contains("mac.local"))
            assertTrue(textOf(client.execute(Action.Lock))
                .contains("locked"))
            assertTrue(textOf(client.execute(Action.Say("hi")))
                .contains("hi"))
            assertTrue(textOf(client.execute(Action.Open("Safari")))
                .contains("Safari"))
            val shot = client.execute(Action.Screenshot)
            assertTrue("expected Photo, got $shot",
                shot is MacResult.Photo)
            assertArrayEquals(jpeg, (shot as MacResult.Photo).jpeg)
            assertTrue(agent.requests.all {
                it.headers["authorization"] == "Bearer $FAKE_TOKEN" })
            assertEquals(
                listOf("/api/ping", "/api/status", "/api/power",
                    "/api/say", "/api/open", "/api/screenshot?w=1280"),
                agent.requests.map { it.path })
        }
    }

    @Test fun clientWrongPinFailsClosedNoTokenSent() {
        val (ctx, pin) = fakeAgentTls()
        val wrongPin = (if (pin.startsWith("00")) "11" else "00") +
            pin.drop(2)
        FakeAgent(ctx) { FakeReply(200, "{\"ok\":true}") }.use { agent ->
            val msg = textOf(MacClient(agent.hostForClient, agent.port,
                FAKE_TOKEN, wrongPin).execute(Action.Lock))
            assertTrue(msg, msg.contains("doesn't match the pinned"))
            assertTrue(msg, msg.contains("no plain-HTTP fallback"))
            assertFalse(msg.contains(FAKE_TOKEN))
            // Handshake aborted before any HTTP request/token.
            assertEquals(0, agent.requests.size)
        }
    }

    @Test fun clientPinnedAgainstPlainHttpNeverDowngrades() {
        // Raw plain-TCP server: whatever the pinned client sends
        // must be a TLS ClientHello, never an HTTP request carrying
        // the token, and the command must fail (no HTTP retry).
        val bound = try {
            val v6 = InetAddress.getByName("::1")
            ServerSocket(0, 1, v6) to "[::1]"
        } catch (e: Exception) {
            val v4 = InetAddress.getByName("127.0.0.1")
            ServerSocket(0, 1, v4) to "127.0.0.1"
        }
        val received = java.io.ByteArrayOutputStream()
        val worker = thread(isDaemon = true) {
            try {
                bound.first.accept().use { s ->
                    s.soTimeout = 3_000
                    val buf = ByteArray(4096)
                    try {
                        while (true) {
                            val n = s.getInputStream().read(buf)
                            if (n < 0) break
                            synchronized(received) {
                                received.write(buf, 0, n) }
                            // Answer like a plain-HTTP agent would
                            // not understand TLS: just close.
                            break
                        }
                    } catch (e: Exception) { /* timeout/close */ }
                }
            } catch (e: Exception) { /* closed */ }
        }
        try {
            val msg = textOf(MacClient(bound.second,
                bound.first.localPort, FAKE_TOKEN, fakePin)
                .execute(Action.Lock))
            assertFalse(msg, msg.contains("locked"))
            assertFalse(msg.contains(FAKE_TOKEN))
            worker.join(4_000)
            val wire = synchronized(received) {
                String(received.toByteArray(), Charsets.ISO_8859_1) }
            assertFalse("token leaked in plaintext",
                wire.contains(FAKE_TOKEN))
            assertFalse("HTTP request sent to plain server",
                wire.contains("/api/power"))
            assertFalse(wire.contains("Authorization"))
        } finally {
            try { bound.first.close() } catch (e: Exception) { }
        }
    }
}
