package com.joseph.cybermanwatch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiDotTest {

    @Test fun frameHeader() {
        val f = AiDotProtocol.frame(1, byteArrayOf(10, 20, 30))
        assertEquals(0x1E, f[0].toInt() and 0xFF)
        assertEquals(0xED, f[1].toInt() and 0xFF)
        assertEquals(0, f[2].toInt())
        assertEquals(1, f[3].toInt())
        assertEquals(3, f[7].toInt())
        assertEquals(1 to 3, AiDotProtocol.parseHeader(f.copyOf(8)))
        assertNull(AiDotProtocol.parseHeader(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 3)))
    }

    @Test fun aesKnownVectorAndRoundtrip() {
        // AES-128 ECB test vector: key 000102..0f, pt 00112233..ff
        // -> 69c4e0d86a7b0430d8cdb78070b4c55a (then a PKCS7 padding block)
        val key = ByteArray(16) { it.toByte() }
        val pt = byteArrayOf(
            0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
            0x88.toByte(), 0x99.toByte(), 0xAA.toByte(), 0xBB.toByte(),
            0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )
        val ct = AiDotProtocol.aesEncrypt(pt, key)
        val expectedFirst = byteArrayOf(
            0x69, 0xC4.toByte(), 0xE0.toByte(), 0xD8.toByte(), 0x6A, 0x7B, 0x04, 0x30,
            0xD8.toByte(), 0xCD.toByte(), 0xB7.toByte(), 0x80.toByte(), 0x70, 0xB4.toByte(),
            0xC5.toByte(), 0x5A
        )
        assertArrayEquals(expectedFirst, ct.copyOf(16))
        assertArrayEquals(pt, AiDotProtocol.aesDecrypt(ct, key))
    }

    @Test fun aesKeyPadding() {
        val k = AiDotProtocol.aesKeyOf("abc")!!
        assertEquals(16, k.size)
        assertEquals('a'.code.toByte(), k[0])
        assertEquals(0, k[3].toInt())
        assertNull(AiDotProtocol.aesKeyOf(""))
        assertNull(AiDotProtocol.aesKeyOf(null))
        assertNull(AiDotProtocol.aesKeyOf("x".repeat(20)))
        assertEquals(32, AiDotProtocol.discoveryKey().size)
    }

    @Test fun messageEncodeDecodeRoundtrip() {
        val key = AiDotProtocol.aesKeyOf("testkey123")!!
        val json = AiDotProtocol.loginJson("user1", "dev1", "pw", "123456789", 0L)
        val frame = AiDotProtocol.encodeMessage(json, key)
        val (type, size) = AiDotProtocol.parseHeader(frame.copyOf(8))!!
        assertEquals(1, type)
        val body = frame.copyOfRange(8, 8 + size)
        val decoded = MiniJson.parse(
            String(AiDotProtocol.aesDecrypt(body, key), Charsets.UTF_8)
        ).asMap()!!
        assertEquals("device", decoded["service"])
        assertEquals("loginReq", decoded["method"])
        assertEquals("user1", decoded["srcAddr"])
        assertEquals("dev1", decoded["deviceId"])
        val payload = decoded["payload"].asMap()!!
        assertEquals("user1", payload["userId"])
        assertEquals(1, payload["ascNumber"].asInt())
    }

    @Test fun actionJsonLongAndShortForms() {
        val attr = mapOf<String, Any?>("OnOff" to 1)
        val long = MiniJson.parse(AiDotProtocol.actionJson(
            "setDevAttrReq", "u1", "d1", "pw", 7, attr, "ha9300001", "1.0", 42L
        )).asMap()!!
        assertEquals("ha-u1", long["clientId"])
        assertEquals("0.u1", long["srcAddr"])
        val lp = long["payload"].asMap()!!
        assertEquals("d1", lp["devId"])
        assertEquals("u1", lp["userId"])
        assertEquals(7, lp["ascNumber"].asInt())
        assertEquals(1, lp["attr"].asMap()!!["OnOff"].asInt())

        val short = MiniJson.parse(AiDotProtocol.actionJson(
            "setDevAttrReq", "u1", "d1", "pw", 7, attr, "ha9300001", null, 42L
        )).asMap()!!
        assertEquals("", short["clientId"])
        val sp = short["payload"].asMap()!!
        assertEquals("", sp["devId"])
        assertEquals("", sp["password"])
        assertEquals("d1", short["deviceId"])
    }

    @Test fun discoveryRoundtrip() {
        val payload = AiDotProtocol.discoveryPayload("u1", 1_700_000_000_000L)
        val json = MiniJson.parse(
            String(AiDotProtocol.aesDecrypt(payload, AiDotProtocol.discoveryKey()),
                Charsets.UTF_8)
        ).asMap()!!
        assertEquals("devDiscoveryReq", json["method"])
        assertEquals("0.u1", json["srcAddr"])

        // Fake bulb reply
        val reply = AiDotProtocol.aesEncrypt(
            """{"payload":{"devId":"abc123","mac":"aa:bb"}}""".toByteArray(),
            AiDotProtocol.discoveryKey()
        )
        assertEquals("abc123", AiDotProtocol.parseDiscoveryReply(reply, reply.size))
        assertNull(AiDotProtocol.parseDiscoveryReply(byteArrayOf(1, 2, 3), 3))
    }

    @Test fun rgbwPacking() {
        assertEquals(0xFF000000.toInt(), AiDotProtocol.packRgbw(0xFF0000))
        assertEquals(0x0000FF00, AiDotProtocol.packRgbw(0x0000FF))
        assertEquals(0xFFFFFF00.toInt(), AiDotProtocol.packRgbw(0xFFFFFF))
    }

    @Test fun lightCommandParsing() {
        assertEquals(LightIntent.On, LightCommandParser.parse("on"))
        assertEquals(LightIntent.Off, LightCommandParser.parse(" OFF "))
        assertEquals(LightIntent.Status, LightCommandParser.parse(""))
        assertEquals(LightIntent.Brightness(50), LightCommandParser.parse("50"))
        assertEquals(LightIntent.Brightness(50), LightCommandParser.parse("50%"))
        assertEquals(LightIntent.Brightness(0), LightCommandParser.parse("0"))
        assertEquals(LightIntent.Temp(2700), LightCommandParser.parse("warm"))
        assertEquals(LightIntent.Temp(3000), LightCommandParser.parse("3000k"))
        assertTrue(LightCommandParser.parse("red") is LightIntent.Color)
        assertTrue(LightCommandParser.parse("#00ff00") is LightIntent.Color)
        assertTrue(LightCommandParser.parse("banana") is LightIntent.Invalid)
        assertTrue(LightCommandParser.parse("101") is LightIntent.Invalid)
        // CommandParser routing
        val p = CommandParser.parse("lights red")
        assertEquals(Command.LIGHTS, p.command)
        assertEquals("red", p.argument)
        assertEquals(Command.LIGHTS, CommandParser.parse("/lights@MyBot on").command)
    }

    @Test fun attrForIntents() {
        assertEquals(mapOf<String, Any?>("OnOff" to 0),
            LightCommandParser.attrFor(LightIntent.Off))
        assertEquals(mapOf<String, Any?>("OnOff" to 0),
            LightCommandParser.attrFor(LightIntent.Brightness(0)))
        val dim = LightCommandParser.attrFor(LightIntent.Brightness(40))!!
        assertEquals(40, dim["Dimming"])
        assertEquals(1, dim["OnOff"])
        val col = LightCommandParser.attrFor(LightIntent.Color(0xFF0000, "red"))!!
        assertEquals(0xFF000000.toInt(), col["RGBW"])
    }

    @Test fun miniJsonParsesCloudShapes() {
        val houses = MiniJson.parse(
            """[{"id":"h1","isOwner":true},{"id":"h2","isOwner":false}]"""
        ).asList()!!
        assertEquals(2, houses.size)
        assertEquals(true, houses[0].asMap()!!["isOwner"])

        val login = MiniJson.parse(
            """{"id":"u1","accessToken":"tok","refreshToken":"ref","code":0}"""
        ).asMap()!!
        assertEquals("u1", login["id"].asStr())
        assertEquals(0, login["code"].asInt())

        val esc = MiniJson.parse("""{"name":"a\"b\\c\nd"}""").asMap()!!
        assertEquals("a\"b\\c\nd", esc["name"])
        assertEquals("""{"a":1,"b":[true,null,"x"]}""",
            MiniJson.stringify(linkedMapOf("a" to 1, "b" to listOf(true, null, "x"))))
    }

    @Test fun bulbFromCloud() {
        val device = MiniJson.parse(
            """{"id":"d1","name":"Wi-Fi RGBW A19 (2nd Gen)_1","type":"light",
               "modelId":"lk.WIFI-RGBWLight-D0007","mac":"aa:bb",
               "aesKey":["secretkey"],"password":"devpw",
               "simpleVersion":"2.0",
               "properties":{"ipAddress":"192.168.1.50"}}"""
        ).asMap()!!
        val bulb = AiDotBulb.fromCloud(device)!!
        assertEquals("d1", bulb.id)
        assertEquals("secretkey", bulb.aesKeyText)
        assertEquals("192.168.1.50", bulb.ipAddress)
        assertEquals("2.0", bulb.simpleVersion)

        // Non-light and keyless devices are skipped, not crashed on.
        val camera = MiniJson.parse(
            """{"id":"c1","type":"camera","aesKey":["k"]}""").asMap()!!
        assertNull(AiDotBulb.fromCloud(camera))
        val keyless = MiniJson.parse(
            """{"id":"d2","type":"light"}""").asMap()!!
        assertNull(AiDotBulb.fromCloud(keyless))
        // Bad IP ignored (discovery can still find it).
        val badIp = MiniJson.parse(
            """{"id":"d3","type":"light","aesKey":"k",
               "properties":{"ipAddress":"not-an-ip"}}""").asMap()!!
        assertNull(AiDotBulb.fromCloud(badIp)!!.ipAddress)
    }

    @Test fun cacheRoundtripAndStaleness() {
        val bulb = AiDotBulb(
            id = "d1", name = "Wi-Fi RGBW A19 (2nd Gen)_1",
            modelId = "lk.WIFI-RGBWLight-D0007", aesKeyText = "secretkey",
            password = "devpw", ipAddress = "192.168.1.50",
            simpleVersion = "2.0", lastGoodIp = "192.168.1.51"
        )
        val cache = AiDotCache(
            email = "j@example.com", userId = "u1",
            accessToken = "tok", refreshToken = "ref",
            fetchedAtMs = 1_000_000L, bulbs = listOf(bulb)
        )
        val decoded = AiDotCacheCodec.decode(AiDotCacheCodec.encode(cache))!!
        assertEquals(cache, decoded)
        assertEquals("192.168.1.51", decoded.bulbs[0].knownIp)
        // Fresh within a day, stale after; background refresh only then.
        assertTrue(!AiDotCacheCodec.isStale(cache, 1_000_000L + 60_000))
        assertTrue(AiDotCacheCodec.isStale(
            cache, 1_000_000L + AiDotCacheCodec.STALE_AFTER_MS + 1))
        // Garbage / empty cache decodes to null, never crashes.
        assertNull(AiDotCacheCodec.decode(""))
        assertNull(AiDotCacheCodec.decode("not json"))
        assertNull(AiDotCacheCodec.decode("""{"userId":"u1","bulbs":[]}"""))
    }

    @Test fun cacheMergeKeepsLastGoodIp() {
        val old = AiDotBulb("d1", "Bulb", null, "k", "pw",
            "192.168.1.50", "2.0", lastGoodIp = "192.168.1.51")
        val fresh = AiDotBulb("d1", "Bulb", null, "k2", "pw2",
            "192.168.1.50", "2.0")
        val other = AiDotBulb("d2", "Other", null, "k", "pw", null, null)
        val merged = AiDotCacheCodec.mergeLastGoodIps(
            listOf(fresh, other), listOf(old))
        assertEquals("192.168.1.51", merged[0].lastGoodIp)
        assertEquals("k2", merged[0].aesKeyText)
        assertNull(merged[1].lastGoodIp)
    }

    @Test fun parallelRunnerPreservesOrderAndRunsConcurrently() {
        val start = System.currentTimeMillis()
        val results = ParallelRunner.runAll(listOf(300, 100, 200)) { ms ->
            Thread.sleep(ms.toLong())
            ms
        }
        val elapsed = System.currentTimeMillis() - start
        assertEquals(listOf(300, 100, 200), results)
        // Sequential would take 600ms+; parallel is bounded by the slowest.
        assertTrue("elapsed ${elapsed}ms", elapsed < 550)
        assertEquals(emptyList<Int?>(), ParallelRunner.runAll(emptyList<Int>()) { it })
        assertEquals(listOf(7), ParallelRunner.runAll(listOf(7)) { it })
    }

    @Test fun discoveryStopsWhenAllWantedFound() {
        assertTrue(DiscoveryPolicy.allFound(setOf("a", "b"), setOf("a")))
        assertTrue(DiscoveryPolicy.allFound(setOf("a", "b"), setOf("a", "b")))
        assertTrue(!DiscoveryPolicy.allFound(setOf("a"), setOf("a", "b")))
        assertTrue(!DiscoveryPolicy.allFound(setOf("a"), emptySet()))
    }
}
