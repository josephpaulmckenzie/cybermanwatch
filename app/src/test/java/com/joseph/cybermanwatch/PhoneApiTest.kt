package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.9 Command Center phone API: auth, lockout, routing, validation. */
class PhoneApiTest {

    // ------------------------------------------------------------ auth

    @Test fun generatedTokenIs64HexAndUnique() {
        val a = ApiAuth.generateToken()
        val b = ApiAuth.generateToken()
        assertEquals(64, a.length)
        assertTrue(a.all { it in "0123456789abcdef" })
        assertNotEquals(a, b)
    }

    @Test fun tokenMatchesOnlyItsOwnHash() {
        val token = ApiAuth.generateToken()
        val hash = ApiAuth.hashToken(token)
        assertTrue(ApiAuth.matches(token, hash))
        assertFalse(ApiAuth.matches(ApiAuth.generateToken(), hash))
        // Flip the last hex digit to a definitely different one
        // (appending "0" flaked whenever the token already ended 0).
        val flipped = token.dropLast(1) +
            if (token.last() == '0') "1" else "0"
        assertFalse(ApiAuth.matches(flipped, hash))
        assertFalse(ApiAuth.matches(null, hash))
        assertFalse(ApiAuth.matches("", hash))
        assertFalse(ApiAuth.matches(token, ""))
        // Hash is not the token and doesn't contain it.
        assertNotEquals(token, hash)
        assertFalse(hash.contains(token))
    }

    @Test fun bearerParsing() {
        assertEquals("abc", ApiAuth.bearerToken("Bearer abc"))
        assertEquals("abc", ApiAuth.bearerToken("bearer  abc "))
        assertNull(ApiAuth.bearerToken("Basic abc"))
        assertNull(ApiAuth.bearerToken("Bearer "))
        assertNull(ApiAuth.bearerToken(null))
        assertNull(ApiAuth.bearerToken(""))
    }

    // --------------------------------------------------------- lockout

    @Test fun lockoutAfterTenFailures() {
        val limiter = AuthLimiter()
        val t0 = 1_000_000L
        repeat(9) { assertFalse(limiter.recordFailure(t0 + it)) }
        assertFalse(limiter.isLocked(t0 + 10))
        assertTrue(limiter.recordFailure(t0 + 10))
        assertTrue(limiter.isLocked(t0 + 11))
        assertTrue(limiter.lockoutRemainingMs(t0 + 11) > 0)
        // Still locked just before 5 minutes, free after.
        assertTrue(limiter.isLocked(t0 + 10 + 5 * 60_000 - 1))
        assertFalse(limiter.isLocked(t0 + 10 + 5 * 60_000 + 1))
    }

    @Test fun successClearsFailuresAndOldFailuresExpire() {
        val limiter = AuthLimiter()
        val t0 = 2_000_000L
        repeat(9) { limiter.recordFailure(t0 + it) }
        limiter.recordSuccess()
        assertEquals(0, limiter.recentFailures(t0 + 20))
        repeat(9) { limiter.recordFailure(t0 + 30 + it) }
        assertFalse(limiter.isLocked(t0 + 40))
        // Failures older than the 60s window no longer count.
        assertEquals(0, limiter.recentFailures(t0 + 30 + 61_000))
    }

    // --------------------------------------------------------- routing

    @Test fun routesMatchCommandCenterClient() {
        // Command Center GETs status + lights status for polling...
        assertEquals(ApiRoute.STATUS, ApiRoutes.resolve("GET", "/api/status"))
        assertEquals(ApiRoute.LIGHTS_STATUS,
            ApiRoutes.resolve("GET", "/api/lights/status"))
        // ...and POSTs every action, including reads.
        assertEquals(ApiRoute.BATTERY, ApiRoutes.resolve("POST", "/api/battery"))
        assertEquals(ApiRoute.TEXTS, ApiRoutes.resolve("POST", "/api/texts"))
        assertEquals(ApiRoute.RING, ApiRoutes.resolve("POST", "/api/ring"))
        assertEquals(ApiRoute.PHOTO, ApiRoutes.resolve("POST", "/api/photo"))
        assertEquals(ApiRoute.LIGHTS, ApiRoutes.resolve("POST", "/api/lights"))
        assertEquals(ApiRoute.MUSIC, ApiRoutes.resolve("POST", "/api/music"))
        assertEquals(ApiRoute.TEXTS_SEND,
            ApiRoutes.resolve("POST", "/api/texts/send"))
        assertEquals(ApiRoute.TEXTS_THREAD,
            ApiRoutes.resolve("GET", "/api/texts/thread"))
        assertEquals(ApiRoute.CLIPBOARD,
            ApiRoutes.resolve("POST", "/api/clipboard"))
        assertEquals(ApiRoute.CLIPS, ApiRoutes.resolve("GET", "/api/clips"))
        assertEquals(ApiRoute.SPARK, ApiRoutes.resolve("POST", "/api/spark"))
        assertEquals(ApiRoute.SPARK_REPLY,
            ApiRoutes.resolve("GET", "/api/spark/reply"))
        assertEquals(ApiRoute.SPARK_REPLY,
            ApiRoutes.resolve("POST", "/api/spark/reply"))
    }

    @Test fun noShellOrUnknownEndpoints() {
        assertNull(ApiRoutes.resolve("POST", "/api/shell"))
        assertNull(ApiRoutes.resolve("GET", "/api/shell"))
        assertNull(ApiRoutes.resolve("POST", "/api/terminal"))
        assertNull(ApiRoutes.resolve("GET", "/etc/passwd"))
        assertNull(ApiRoutes.resolve("POST", "/api/lightsX"))
        assertNull(ApiRoutes.resolve("DELETE", "/api/status"))
        // State-changing endpoints are POST-only.
        assertNull(ApiRoutes.resolve("GET", "/api/ring"))
        assertNull(ApiRoutes.resolve("GET", "/api/texts/send"))
        assertNull(ApiRoutes.resolve("GET", "/api/clipboard"))
    }

    @Test fun cameraSensitivityRoutePostOnly() {
        // v2.1.7 standalone sensitivity endpoint.
        assertEquals(ApiRoute.CAMERA_SENSITIVITY,
            ApiRoutes.resolve("POST", "/api/camera/sensitivity"))
        assertNull(ApiRoutes.resolve("GET", "/api/camera/sensitivity"))
        assertNull(ApiRoutes.resolve("DELETE",
            "/api/camera/sensitivity"))
        assertNull(ApiRoutes.resolve("POST",
            "/api/camera/sensitivityX"))
    }

    @Test fun cameraSensitivityArgStrict() {
        assertEquals(Sensitivity.LOW, ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to "low")))
        assertEquals(Sensitivity.MEDIUM, ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to "Medium")))
        assertEquals(Sensitivity.HIGH, ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to " HIGH ")))
        // Bogus/missing/wrong-type -> null (handler 400s), never
        // a silent medium via Sensitivity.parse.
        assertNull(ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to "bogus")))
        assertNull(ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to "")))
        assertNull(ApiRoutes.sensitivityArg(emptyMap()))
        assertNull(ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to 2)))
        assertNull(ApiRoutes.sensitivityArg(
            mapOf("sensitivity" to true)))
    }

    // ---------------------------------------------------- texts/send gate

    @Test fun textsSendRefusesWithoutConfirmedTrue() {
        val base = mapOf<String, Any?>("to" to "Mom", "message" to "hi")
        assertTrue(ApiRoutes.textsSendError(base)!!.contains("confirmed"))
        assertTrue(ApiRoutes.textsSendError(
            base + ("confirmed" to false))!!.contains("confirmed"))
        assertTrue(ApiRoutes.textsSendError(
            base + ("confirmed" to "true"))!!.contains("confirmed"))
        assertNull(ApiRoutes.textsSendError(base + ("confirmed" to true)))
    }

    @Test fun textsSendRequiresToAndMessage() {
        assertTrue(ApiRoutes.textsSendError(mapOf(
            "confirmed" to true, "message" to "hi"))!!.contains("to"))
        assertTrue(ApiRoutes.textsSendError(mapOf(
            "confirmed" to true, "to" to "Mom"))!!.contains("message"))
        assertTrue(ApiRoutes.textsSendError(mapOf(
            "confirmed" to true, "to" to "  ",
            "message" to "hi"))!!.contains("to"))
    }

    // ---------------------------------------------------- lights / music

    @Test fun lightsArgMapping() {
        assertEquals("on", ApiRoutes.lightsArg(mapOf("action" to "on")))
        assertEquals("movie", ApiRoutes.lightsArg(mapOf("action" to "Movie")))
        assertEquals("50", ApiRoutes.lightsArg(mapOf("percent" to 50L)))
        assertEquals("3000k", ApiRoutes.lightsArg(mapOf("kelvin" to 3000L)))
        assertEquals("red", ApiRoutes.lightsArg(mapOf("color" to "red")))
        assertEquals("warm", ApiRoutes.lightsArg(mapOf("action" to "warm")))
        assertNull(ApiRoutes.lightsArg(mapOf("action" to "explode")))
        assertNull(ApiRoutes.lightsArg(mapOf("percent" to 0L)))
        assertNull(ApiRoutes.lightsArg(mapOf("percent" to 101L)))
        assertNull(ApiRoutes.lightsArg(emptyMap()))
    }

    @Test fun musicCommandMapping() {
        assertEquals(Command.TOGGLE,
            ApiRoutes.musicCommand(mapOf("action" to "playpause"))?.command)
        assertEquals(Command.NEXT,
            ApiRoutes.musicCommand(mapOf("action" to "next"))?.command)
        assertEquals(Command.VOL_UP,
            ApiRoutes.musicCommand(mapOf("action" to "volumeUp"))?.command)
        assertEquals(Command.VOL_DOWN,
            ApiRoutes.musicCommand(mapOf("action" to "volumeDown"))?.command)
        val search = ApiRoutes.musicCommand(
            mapOf("action" to "playSearch", "query" to "Bob Dylan"))
        assertEquals(Command.PLAY_SEARCH, search?.command)
        assertEquals("Bob Dylan", search?.argument)
        assertNull(ApiRoutes.musicCommand(mapOf("action" to "playSearch")))
        assertNull(ApiRoutes.musicCommand(mapOf("action" to "shuffle")))
        assertNull(ApiRoutes.musicCommand(emptyMap()))
    }

    @Test fun bulbStatusParsing() {
        val parsed = ApiRoutes.parseBulbStatus(
            "💡 Lights:\n• Living room: on, 100%, 3000K")
        assertEquals(true, parsed["on"])
        assertEquals(100, parsed["percent"])
        assertEquals(3000, parsed["kelvin"])
        val off = ApiRoutes.parseBulbStatus("💡 Lights:\n• Bulb: off, 50%, 2700K")
        assertEquals(false, off["on"])
        assertTrue(ApiRoutes.parseBulbStatus("💡 AiDot isn't set up yet.")
            .isEmpty())
    }

    // ---------------------------------------------------- spark replies

    @Test fun sparkReplyStoreRoundTripAndExpiry() {
        SparkReplyStore.put("id1", "hello", nowMs = 1_000)
        assertEquals("hello", SparkReplyStore.get("id1", nowMs = 2_000))
        assertNull(SparkReplyStore.get("nope", nowMs = 2_000))
        assertNull(SparkReplyStore.get("id1", nowMs = 1_000 + 31 * 60_000))
    }

    @Test fun menuAppendsServerWithoutRenumbering() {
        val main = Menu.numberedEntries(MenuScreen.MAIN)
        // v2.0 appends 11 Security, v2.1.9 appends 12 Web Video;
        // 1-10 keep their numbers.
        assertEquals(12, main.size)
        // First nine keep their v1.8 numbers; Server is appended as 10.
        assertTrue(main[0].label.contains("Lights"))
        assertTrue(main[8].label.contains("Texts"))
        assertTrue(main[9].label.contains("Server"))
        assertTrue(main[10].label.contains("Security"))
        assertTrue(main[11].label.contains("Web Video"))
        val choice = Menu.resolveNumber(MenuScreen.MAIN, 10)
        assertTrue(choice is MenuChoice.Action)
        assertEquals("server status",
            (choice as MenuChoice.Action).commandText)
        assertTrue(BotCommands.list.any { it.first == "server" })
    }

    @Test fun cameraCaptureModeRoutePostOnlyAndArgStrict() {
        assertEquals(ApiRoute.CAMERA_CAPTURE_MODE,
            ApiRoutes.resolve("POST", "/api/camera/capture-mode"))
        assertNull(ApiRoutes.resolve("GET",
            "/api/camera/capture-mode"))
        assertNull(ApiRoutes.resolve("POST",
            "/api/camera/capture-modeX"))
        assertEquals(CaptureMode.PHOTO, ApiRoutes.captureModeArg(
            mapOf("captureMode" to "photo")))
        assertEquals(CaptureMode.PHOTO_VIDEO,
            ApiRoutes.captureModeArg(
                mapOf("captureMode" to "photo_video")))
        assertEquals(CaptureMode.VIDEO, ApiRoutes.captureModeArg(
            mapOf("captureMode" to " Video ")))
        // Bogus/missing -> null so the handler 400s, never a
        // silent default.
        assertNull(ApiRoutes.captureModeArg(
            mapOf("captureMode" to "bogus")))
        assertNull(ApiRoutes.captureModeArg(emptyMap()))
        assertNull(ApiRoutes.captureModeArg(
            mapOf("captureMode" to 42)))
    }

    @Test fun cameraAlertsRoutes() {
        assertEquals(ApiRoute.CAMERA_ALERTS,
            ApiRoutes.resolve("GET", "/api/camera/alerts"))
        assertEquals(ApiRoute.CAMERA_ALERTS,
            ApiRoutes.resolve("POST", "/api/camera/alerts"))
        assertEquals(ApiRoute.CAMERA_ALERT,
            ApiRoutes.resolve("GET", "/api/camera/alert"))
        assertNull(ApiRoutes.resolve("DELETE", "/api/camera/alert"))
        assertNull(ApiRoutes.resolve("GET", "/api/camera/alertsX"))
    }

    @Test fun cameraAlertDeleteRoute() {
        // v2.3.1: DELETE /api/camera/alerts/<name> only.
        assertEquals(ApiRoute.CAMERA_ALERT_DELETE,
            ApiRoutes.resolve("DELETE",
                "/api/camera/alerts/cyberman-motion-a.jpg"))
        assertEquals(ApiRoute.CAMERA_ALERT_DELETE,
            ApiRoutes.resolve("delete",
                "/api/camera/alerts/cyberman-motion-a.mp4"))
        assertNull(ApiRoutes.resolve("GET",
            "/api/camera/alerts/cyberman-motion-a.jpg"))
        assertNull(ApiRoutes.resolve("POST",
            "/api/camera/alerts/cyberman-motion-a.jpg"))
        assertNull(ApiRoutes.resolve("DELETE", "/api/camera/alerts"))
        assertNull(ApiRoutes.resolve("DELETE", "/api/camera/alerts/"))
        // Name extraction: percent-decoded, "+" stays literal, and
        // encoded traversal decodes so validation can refuse it.
        assertEquals("cyberman-motion-a.jpg",
            ApiRoutes.alertDeleteName(
                "/api/camera/alerts/cyberman-motion-a.jpg"))
        assertEquals("../cyberman-motion-a.jpg",
            ApiRoutes.alertDeleteName(
                "/api/camera/alerts/%2e%2e%2fcyberman-motion-a.jpg"))
        assertEquals("cyberman-motion-a+b.jpg",
            ApiRoutes.alertDeleteName(
                "/api/camera/alerts/cyberman-motion-a+b.jpg"))
        assertNull(ApiRoutes.alertDeleteName("/api/camera/alerts"))
        assertNull(ApiRoutes.alertDeleteName("/api/camera/alerts/"))
        assertNull(ApiRoutes.alertDeleteName("/api/status"))
    }
}
