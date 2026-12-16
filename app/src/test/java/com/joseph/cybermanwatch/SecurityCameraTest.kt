package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.0 security camera: motion diff on synthetic frames, alert gate
 * (consecutive samples + cooldown), wrist command parsing/routing,
 * menu append, API routing, notify validation/limiting, and the
 * CybermanServer upload-name parse.
 */
class SecurityCameraTest {

    private fun grid(fill: Int): IntArray =
        IntArray(MotionLogic.GRID_W * MotionLogic.GRID_H) { fill }

    // ------------------------------------------------ motion diff

    @Test fun identicalFramesAreNotMotion() {
        val a = grid(120)
        assertEquals(0.0, MotionLogic.changedFraction(a, a.copyOf(), 28), 0.0)
        assertFalse(MotionLogic.isMotion(a, a.copyOf(), Sensitivity.HIGH))
    }

    @Test fun globalBrightnessShiftIsNotMotion() {
        // Room lights switching: every cell shifts together; the
        // mean-normalized diff must not read it as motion.
        val a = grid(80)
        val b = grid(190)
        assertFalse(MotionLogic.isMotion(a, b, Sensitivity.HIGH))
        assertFalse(MotionLogic.isMotion(b, a, Sensitivity.HIGH))
    }

    @Test fun localizedChangeIsMotion() {
        val a = grid(120)
        val b = grid(120)
        // A person-sized blob: 6x10 cells go dark.
        for (y in 8 until 18) for (x in 10 until 16) {
            b[y * MotionLogic.GRID_W + x] = 30
        }
        assertTrue(MotionLogic.isMotion(a, b, Sensitivity.MEDIUM))
        assertTrue(MotionLogic.isMotion(a, b, Sensitivity.LOW))
    }

    @Test fun tinyChangeBelowFractionIsNotMotion() {
        val a = grid(120)
        val b = grid(120)
        b[0] = 0 // one cell of 768
        assertFalse(MotionLogic.isMotion(a, b, Sensitivity.HIGH))
    }

    @Test fun sensitivityOrdersThresholds() {
        assertTrue(Sensitivity.LOW.pixelDelta > Sensitivity.MEDIUM.pixelDelta)
        assertTrue(Sensitivity.MEDIUM.pixelDelta > Sensitivity.HIGH.pixelDelta)
        assertTrue(
            Sensitivity.LOW.changedFraction > Sensitivity.MEDIUM.changedFraction)
        assertEquals(Sensitivity.HIGH, Sensitivity.parse("high"))
        assertEquals(Sensitivity.LOW, Sensitivity.parse(" Low "))
        assertEquals(Sensitivity.MEDIUM, Sensitivity.parse("bogus"))
        assertEquals(Sensitivity.MEDIUM, Sensitivity.parse(null))
    }

    @Test fun sensitivityParseStrictRejectsBogus() {
        // v2.1.7 API validation: strict parse must NOT default.
        assertEquals(Sensitivity.LOW, Sensitivity.parseStrict("low"))
        assertEquals(Sensitivity.MEDIUM,
            Sensitivity.parseStrict(" Medium "))
        assertEquals(Sensitivity.HIGH, Sensitivity.parseStrict("HIGH"))
        assertEquals(null, Sensitivity.parseStrict("bogus"))
        assertEquals(null, Sensitivity.parseStrict(""))
        assertEquals(null, Sensitivity.parseStrict(null))
        // Exact thresholds (Mac camera mirrors these in CC v1.8.7).
        assertEquals(40, Sensitivity.LOW.pixelDelta)
        assertEquals(0.06, Sensitivity.LOW.changedFraction, 0.0)
        assertEquals(28, Sensitivity.MEDIUM.pixelDelta)
        assertEquals(0.025, Sensitivity.MEDIUM.changedFraction, 0.0)
        assertEquals(18, Sensitivity.HIGH.pixelDelta)
        assertEquals(0.01, Sensitivity.HIGH.changedFraction, 0.0)
    }

    @Test fun gridFromLumaDownsamplesAndHandlesStride() {
        // 64x48 luma, rowStride padded to 80; left half dark, right bright.
        val w = 64; val h = 48; val stride = 80
        val luma = ByteArray(stride * h) { 0x55 }
        for (y in 0 until h) for (x in 0 until w) {
            luma[y * stride + x] = if (x < w / 2) 20 else 220.toByte()
        }
        val g = MotionLogic.gridFromLuma(luma, w, h, stride)
        assertEquals(MotionLogic.GRID_W * MotionLogic.GRID_H, g.size)
        assertTrue(g[0] < 60)
        assertTrue(g[MotionLogic.GRID_W - 1] > 180)
        // Uniform frame -> uniform grid.
        val flat = MotionLogic.gridFromLuma(
            ByteArray(640 * 480) { 100 }, 640, 480, 640)
        assertTrue(flat.all { it == 100 })
    }

    // ------------------------------------------------ alert gate

    @Test fun gateNeedsConsecutiveMotion() {
        val gate = MotionGate(cooldownMs = 60_000, consecutiveNeeded = 2)
        assertFalse(gate.feed(true, 0))       // first hit: not yet
        assertFalse(gate.feed(false, 400))    // flicker resets
        assertFalse(gate.feed(true, 800))
        assertTrue(gate.feed(true, 1_200))    // two in a row: alert
    }

    @Test fun gateCooldownCapsAlerts() {
        val gate = MotionGate(cooldownMs = 60_000, consecutiveNeeded = 2)
        assertFalse(gate.feed(true, 0))
        assertTrue(gate.feed(true, 400))
        // Person still in frame: no re-alert inside the cooldown.
        assertFalse(gate.feed(true, 10_000))
        assertFalse(gate.feed(true, 10_400))
        assertFalse(gate.feed(true, 59_000))
        assertFalse(gate.feed(true, 59_400))
        // After cooldown, a fresh consecutive pair alerts again.
        assertFalse(gate.feed(true, 60_400))
        assertTrue(gate.feed(true, 60_800))
    }

    // ------------------------------------------------ commands

    @Test fun cameraCommandParse() {
        assertEquals(
            CameraCommandParse.Parsed.Arm(false),
            CameraCommandParse.parse("arm"))
        assertEquals(
            CameraCommandParse.Parsed.Arm(true),
            CameraCommandParse.parse("arm front"))
        assertEquals(
            CameraCommandParse.Parsed.Arm(true),
            CameraCommandParse.parse("Arm, front."))
        assertEquals(
            CameraCommandParse.Parsed.Arm(false),
            CameraCommandParse.parse("on"))
        assertEquals(
            CameraCommandParse.Parsed.Disarm,
            CameraCommandParse.parse("off"))
        assertEquals(
            CameraCommandParse.Parsed.Disarm,
            CameraCommandParse.parse("disarm"))
        assertEquals(
            CameraCommandParse.Parsed.Status,
            CameraCommandParse.parse("status"))
        assertEquals(
            CameraCommandParse.Parsed.Status,
            CameraCommandParse.parse(""))
        assertTrue(
            CameraCommandParse.parse("banana")
                is CameraCommandParse.Parsed.Invalid)
    }

    @Test fun parserRoutesCameraSecurityVsPhoto() {
        // Security verbs -> SECURITY.
        assertEquals(Command.SECURITY, CommandParser.parse("camera arm").command)
        assertEquals(
            "arm front", CommandParser.parse("camera arm front").argument)
        assertEquals(Command.SECURITY, CommandParser.parse("Camera, off.").command)
        assertEquals(Command.SECURITY, CommandParser.parse("camera status").command)
        assertEquals(Command.SECURITY, CommandParser.parse("security arm").command)
        assertEquals(Command.SECURITY, CommandParser.parse("arm").command)
        assertEquals(
            "arm front", CommandParser.parse("arm front").argument)
        assertEquals(Command.SECURITY, CommandParser.parse("disarm").command)
        // One-shot photo unchanged.
        assertEquals(Command.PHOTO, CommandParser.parse("camera").command)
        assertEquals(Command.PHOTO, CommandParser.parse("camera front").command)
        assertEquals(Command.PHOTO, CommandParser.parse("photo").command)
        assertEquals(Command.PHOTO, CommandParser.parse("photo front").command)
    }

    @Test fun menuAppendsSecurityWithoutRenumbering() {
        val main = Menu.numberedEntries(MenuScreen.MAIN)
        // 12 since v2.1.9 appended Website Video; 1-11 unchanged.
        assertEquals(12, main.size)
        // 1-10 exactly as v1.9.
        assertEquals(MenuChoice.Nav(MenuScreen.LIGHTS), Menu.resolveNumber(MenuScreen.MAIN, 1))
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "texts"), Menu.resolveNumber(MenuScreen.MAIN, 9))
        assertEquals(
            MenuChoice.Action(MenuScreen.MAIN, "server status"),
            Menu.resolveNumber(MenuScreen.MAIN, 10))
        assertEquals(
            MenuChoice.Nav(MenuScreen.CAMERA),
            Menu.resolveNumber(MenuScreen.MAIN, 11))
        // Camera submenu actions map to typed commands.
        assertEquals(
            MenuChoice.Action(MenuScreen.CAMERA, "camera arm"),
            Menu.resolveNumber(MenuScreen.CAMERA, 1))
        assertEquals(
            MenuChoice.Action(MenuScreen.CAMERA, "camera arm front"),
            Menu.resolveNumber(MenuScreen.CAMERA, 2))
        assertEquals(
            MenuChoice.Action(MenuScreen.CAMERA, "camera off"),
            Menu.resolveNumber(MenuScreen.CAMERA, 3))
        assertEquals(
            MenuChoice.Nav(MenuScreen.MAIN),
            Menu.resolveNumber(MenuScreen.CAMERA, 0))
        assertEquals(
            MenuCallback.Nav(MenuScreen.CAMERA),
            Menu.parseCallback("menu:camera"))
    }

    // ------------------------------------------------ API routing

    @Test fun cameraAndNotifyRoutes() {
        assertEquals(ApiRoute.CAMERA_ARM, ApiRoutes.resolve("POST", "/api/camera/arm"))
        assertEquals(ApiRoute.CAMERA_DISARM, ApiRoutes.resolve("POST", "/api/camera/disarm"))
        assertEquals(ApiRoute.CAMERA_START, ApiRoutes.resolve("POST", "/api/camera/start"))
        assertEquals(ApiRoute.CAMERA_STOP, ApiRoutes.resolve("POST", "/api/camera/stop"))
        assertEquals(ApiRoute.CAMERA_FRAME, ApiRoutes.resolve("POST", "/api/camera/frame"))
        assertEquals(ApiRoute.CAMERA_FRAME, ApiRoutes.resolve("GET", "/api/camera/frame"))
        assertEquals(ApiRoute.CAMERA_STATUS, ApiRoutes.resolve("GET", "/api/camera/status"))
        assertEquals(ApiRoute.NOTIFY, ApiRoutes.resolve("POST", "/api/notify"))
        // Writes are POST-only; unknown camera paths don't exist.
        assertNull(ApiRoutes.resolve("GET", "/api/camera/arm"))
        assertNull(ApiRoutes.resolve("GET", "/api/notify"))
        assertNull(ApiRoutes.resolve("POST", "/api/camera/shell"))
        assertNull(ApiRoutes.resolve("POST", "/api/camera"))
    }

    @Test fun notifyValidation() {
        assertNotNull(NotifyValidation.error(emptyMap()))
        assertNotNull(NotifyValidation.error(mapOf("text" to "  ")))
        assertNull(NotifyValidation.error(mapOf("text" to "Motion on Mac")))
        assertNull(NotifyValidation.error(mapOf("photoBase64" to "aGVsbG8=")))
        assertNull(NotifyValidation.error(
            mapOf("text" to "hi", "photoBase64" to "aGVsbG8=")))
        assertNotNull(NotifyValidation.error(
            mapOf("text" to "x".repeat(NotifyValidation.MAX_TEXT_CHARS + 1))))
        assertNotNull(NotifyValidation.error(mapOf(
            "photoBase64" to "A".repeat(
                NotifyValidation.MAX_PHOTO_BASE64_CHARS + 1))))
    }

    @Test fun notifyLimiterCapsSpam() {
        val limiter = NotifyLimiter(maxPerWindow = 6, windowMs = 60_000)
        repeat(6) { assertTrue(limiter.allow(it * 1_000L)) }
        assertFalse(limiter.allow(6_000))
        // Window slides: after 60s from the first, allowed again.
        assertTrue(limiter.allow(60_001))
    }

    // ------------------------------------------------ status format

    @Test fun statusFormatShowsArmedState() {
        val off = SecurityCameraStatus(
            armed = false, live = false, front = false,
            sensitivity = Sensitivity.MEDIUM, sessionRunning = false,
            lastMotionAtMs = 0, alertCount = 0,
            lastError = null, lastAlertNote = null)
        assertTrue(off.format().contains("off"))
        val armed = off.copy(
            armed = true, front = true, armedFront = true, liveFront = true, sessionRunning = true,
            alertCount = 3, lastMotionAtMs = 1_700_000_000_000)
        val text = armed.format(nowMs = 1_700_000_000_000 + 5 * 60_000)
        assertTrue(text, text.contains("ARMED"))
        assertTrue(text, text.contains("front"))
        assertTrue(text, text.contains("3"))
        assertTrue(text, text.contains("5m ago"))
    }

    @Test fun statusShortLabelOneLine() {
        val off = SecurityCameraStatus(
            armed = false, live = false, front = false,
            sensitivity = Sensitivity.MEDIUM, sessionRunning = false,
            lastMotionAtMs = 0, alertCount = 0,
            lastError = null, lastAlertNote = null)
        assertEquals("Phone: off", off.shortLabel())
        assertEquals("Phone: ARMED rear", off.copy(
            armed = true, sessionRunning = true).shortLabel())
        assertEquals("Phone: arming…", off.copy(
            armed = true).shortLabel())
        assertEquals("Phone: live front", off.copy(
            live = true, front = true, liveFront = true,
            sessionRunning = true).shortLabel())
        assertEquals("Phone: ARMED rear + live rear", off.copy(
            armed = true, live = true,
            sessionRunning = true).shortLabel())
        // One line, always; detail stays in format().
        assertFalse(off.copy(armed = true, sessionRunning = true,
            alertCount = 5).shortLabel().contains("\n"))
        assertTrue(off.copy(armed = true, sessionRunning = true,
            alertCount = 5).format().contains("5"))
    }

    // ------------------------------------------------ server upload

    // ------------------------------------------------ now playing / replay

    @Test fun nowPlayingLogic() {
        // Playing: position advances with elapsed time, clamped.
        assertEquals(65_000L, NowPlayingLogic.estimatePositionMs(
            60_000, 1_000, 6_000, 1f, playing = true, durationMs = 180_000))
        assertEquals(180_000L, NowPlayingLogic.estimatePositionMs(
            179_000, 1_000, 9_000, 1f, playing = true, durationMs = 180_000))
        // Paused: frozen. Unknown stays unknown.
        assertEquals(60_000L, NowPlayingLogic.estimatePositionMs(
            60_000, 1_000, 9_000, 1f, playing = false, durationMs = 180_000))
        assertEquals(-1L, NowPlayingLogic.estimatePositionMs(
            -1, 1_000, 9_000, 1f, playing = true, durationMs = 180_000))
        assertEquals("3:07", NowPlayingLogic.formatTime(187_000))
        assertEquals("1:02:33", NowPlayingLogic.formatTime(3_753_000))
        assertEquals("", NowPlayingLogic.formatTime(-1))
        assertEquals(0.5, NowPlayingLogic.progressFraction(90_000, 180_000)!!, 0.0)
        assertNull(NowPlayingLogic.progressFraction(90_000, 0))
        assertTrue(NowPlayingLogic.includeArt(50_000))
        assertFalse(NowPlayingLogic.includeArt(0))
        assertFalse(NowPlayingLogic.includeArt(
            NowPlayingLogic.MAX_ART_BASE64_CHARS + 1))
    }

    @Test fun replayAndVolumeParsing() {
        assertEquals(Command.REPLAY, CommandParser.parse("replay").command)
        assertEquals(Command.REPLAY, CommandParser.parse("Replay.").command)
        assertEquals(Command.VOL_SET, CommandParser.parse("volume 50").command)
        assertEquals("50", CommandParser.parse("volume 50").argument)
        assertEquals(
            Command.REPLAY,
            ApiRoutes.musicCommand(mapOf("action" to "replay"))?.command)
        val setVol = ApiRoutes.musicCommand(
            mapOf("action" to "setVolume", "level" to 40.0))
        assertEquals(Command.VOL_SET, setVol?.command)
        assertEquals("40", setVol?.argument)
        assertNull(ApiRoutes.musicCommand(
            mapOf("action" to "setVolume", "level" to 140.0)))
        assertNull(ApiRoutes.musicCommand(mapOf("action" to "setVolume")))
        assertEquals(
            ApiRoute.MUSIC_NOWPLAYING,
            ApiRoutes.resolve("POST", "/api/music/nowplaying"))
        assertEquals(
            ApiRoute.MUSIC_NOWPLAYING,
            ApiRoutes.resolve("GET", "/api/music/nowplaying"))
        // Music menu appends Replay without renumbering.
        assertEquals(
            MenuChoice.Action(MenuScreen.MUSIC, "replay"),
            Menu.resolveNumber(MenuScreen.MUSIC, 6))
        assertEquals(
            MenuChoice.Action(MenuScreen.MUSIC, "toggle"),
            Menu.resolveNumber(MenuScreen.MUSIC, 1))
    }

    @Test fun uploadedNameParsesFinalName() {
        val html = """<div><a href="/files/cyberman-motion-20261214-175530.jpg">x</a></div>"""
        assertEquals(
            "cyberman-motion-20261214-175530.jpg",
            ServerFormat.uploadedName(html))
        // Collision rename + URL encoding.
        val renamed = """<a href="/files/cyberman-motion-1%20copy.jpg">y</a>"""
        assertEquals("cyberman-motion-1 copy.jpg", ServerFormat.uploadedName(renamed))
        assertNull(ServerFormat.uploadedName("<html>no links</html>"))
    }

    // ------------------------------------------------ v2.0.2 recovery

    @Test fun retryBackoffCapsAt15s() {
        assertEquals(2_000L, CameraRecovery.delayForAttempt(0))
        assertEquals(5_000L, CameraRecovery.delayForAttempt(1))
        assertEquals(15_000L, CameraRecovery.delayForAttempt(2))
        assertEquals(15_000L, CameraRecovery.delayForAttempt(9))
        assertEquals(2_000L, CameraRecovery.delayForAttempt(-1))
    }

    @Test fun frameStaleness() {
        // Just started, no frame yet: grace period.
        assertFalse(CameraRecovery.frameStale(10_000, 0, 14_000))
        // Started long ago, still no frame: stale.
        assertTrue(CameraRecovery.frameStale(10_000, 0, 16_000))
        // Frames flowing recently: fresh even if session is old.
        assertFalse(CameraRecovery.frameStale(10_000, 100_000, 104_000))
        assertTrue(CameraRecovery.frameStale(10_000, 100_000, 106_000))
        assertFalse(CameraRecovery.frameStale(0, 0, 999_999))
    }

    @Test fun armingStatusIsHonest() {
        val arming = SecurityCameraStatus(
            armed = true, live = false, front = false,
            sensitivity = Sensitivity.MEDIUM, sessionRunning = false,
            lastMotionAtMs = 0, alertCount = 0,
            lastError = "camera error 4", lastAlertNote = null,
            arming = true)
        val text = arming.format()
        assertTrue(text, text.contains("ARMING"))
        assertFalse(text, text.contains("ARMED ("))
        assertTrue(text, text.contains("camera error 4"))
    }

    @Test fun cameraErrorCodesSurfaced() {
        for (code in 1..5) {
            assertTrue(CameraErrors.message(code),
                CameraErrors.message(code).contains(code.toString()))
        }
        assertTrue(CameraErrors.message(99).contains("99"))
    }

    @Test fun liveFacingSeparateFromArmed() {
        // Armed rear + live front: session front, motion paused.
        assertTrue(LiveFacingPolicy.sessionFront(true,false,true,true))
        assertTrue(LiveFacingPolicy.motionPaused(true,false,true,true))
        // Same facing: motion keeps running during live view.
        assertFalse(LiveFacingPolicy.motionPaused(true,true,true,true))
        assertFalse(LiveFacingPolicy.sessionFront(true,false,false,true))
        assertEquals(true, LiveFacingPolicy.parseFacing("front"))
        assertEquals(false, LiveFacingPolicy.parseFacing(" Rear "))
        assertEquals(false, LiveFacingPolicy.parseFacing("back"))
        assertNull(LiveFacingPolicy.parseFacing("sideways"))
        val st = SecurityCameraStatus(
            armed=true, live=true, front=true,
            sensitivity=Sensitivity.MEDIUM, sessionRunning=true,
            lastMotionAtMs=0, alertCount=0, lastError=null,
            lastAlertNote=null, armedFront=false, liveFront=true)
        assertTrue(st.motionPaused)
        val text = st.format()
        assertTrue(text, text.contains("motion paused"))
        assertTrue(text, text.contains("live view (front)"))
    }

    // ------------------------------------------------ v2.1.8 capture

    @Test fun captureModeParseLabelsStrict() {
        assertEquals(CaptureMode.PHOTO,
            CaptureMode.parseStrict("photo"))
        assertEquals(CaptureMode.PHOTO_VIDEO,
            CaptureMode.parseStrict("photo_video"))
        assertEquals(CaptureMode.VIDEO,
            CaptureMode.parseStrict(" Video "))
        assertNull(CaptureMode.parseStrict("bogus"))
        assertNull(CaptureMode.parseStrict(""))
        assertNull(CaptureMode.parseStrict(null))
        // Lenient prefs parse defaults to photo_video.
        assertEquals(CaptureMode.PHOTO_VIDEO, CaptureMode.parse(null))
        assertEquals(CaptureMode.PHOTO_VIDEO,
            CaptureMode.parse("bogus"))
        assertEquals(listOf("Photo", "Photo+Video", "Video"),
            CaptureMode.OPTIONS.map { it.label })
        assertEquals(listOf("photo", "photo_video", "video"),
            CaptureMode.OPTIONS.map { it.wire })
        assertTrue(CaptureMode.PHOTO_VIDEO.includesVideo)
        assertTrue(CaptureMode.PHOTO_VIDEO.includesPhoto)
        assertFalse(CaptureMode.PHOTO.includesVideo)
        assertFalse(CaptureMode.VIDEO.includesPhoto)
    }

    @Test fun videoSizeChoiceCapsAndAspect() {
        val sizes = listOf(
            1920 to 1080, 1280 to 720, 640 to 480, 640 to 360,
            320 to 240, 176 to 144)
        // 4:3 motion frame -> 640x480, never above the cap.
        assertEquals(640 to 480,
            VideoSizeChoice.choose(sizes, 640, 480))
        // 16:9 frame -> 640x360.
        assertEquals(640 to 360,
            VideoSizeChoice.choose(sizes, 640, 360))
        assertNull(VideoSizeChoice.choose(
            listOf(1920 to 1080), 640, 480))
        assertNull(VideoSizeChoice.choose(emptyList(), 640, 480))
        assertEquals(30, VideoSizeChoice.chooseFps(
            listOf(15 to 30, 24 to 24)))
        assertEquals(24, VideoSizeChoice.chooseFps(
            listOf(15 to 24)))
        assertEquals(20, VideoSizeChoice.chooseFps(
            listOf(10 to 20)))
        assertEquals(30, VideoSizeChoice.chooseFps(emptyList()))
        assertEquals(90, VideoSizeChoice.orientationHint(90, false))
        assertEquals(270, VideoSizeChoice.orientationHint(90, true))
        assertEquals(0, VideoSizeChoice.orientationHint(360, false))
    }

    @Test fun statusFormatCaptureAndRecording() {
        val base = SecurityCameraStatus(
            armed = true, live = false, front = false,
            sensitivity = Sensitivity.MEDIUM, sessionRunning = true,
            lastMotionAtMs = 0, alertCount = 0,
            lastError = null, lastAlertNote = null,
            captureMode = CaptureMode.VIDEO)
        val text = base.format()
        assertTrue(text, text.contains("Capture: Video"))
        assertTrue(text, text.contains("no photo is saved"))
        val recording = base.copy(recording = true,
            lastVideoNote = "Last clip: x.mp4 saved on phone")
        assertTrue(recording.format().contains("Recording"))
        assertTrue(recording.format().contains("Last clip"))
        assertTrue(recording.shortLabel().contains("● recording"))
        assertFalse(base.shortLabel().contains("recording"))
    }
}
