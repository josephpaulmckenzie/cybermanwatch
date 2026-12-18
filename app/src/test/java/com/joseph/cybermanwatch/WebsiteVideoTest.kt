package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.1.9 website video: watch parsing, browser-session choice,
 *  menu append, phone-API validation, Mac LAN client shape. */
class WebsiteVideoTest {

    private fun actionOf(arg: String): VideoAction? =
        (VideoCommandParse.parse(arg)
            as? VideoCommandParse.Parsed.Action)?.action

    // ---------------------------------------------- watch parsing

    @Test fun videoDictationFormsParse() {
        // Head + structured arg through the real command parser.
        assertEquals(ParsedCommand(Command.VIDEO, "pause"),
            CommandParser.parse("Video, pause."))
        assertEquals(ParsedCommand(Command.VIDEO, "volume up"),
            CommandParser.parse("video volume up!"))
        assertEquals(ParsedCommand(Command.VIDEO, "vol+"),
            CommandParser.parse("/video vol+"))
        assertEquals(ParsedCommand(Command.VIDEO, ""),
            CommandParser.parse("video"))
        // Bare video = status/help.
        assertEquals(VideoAction.STATUS, actionOf(""))
        assertEquals(VideoAction.STATUS, actionOf("status."))
        assertEquals(VideoAction.PLAY, actionOf("play"))
        assertEquals(VideoAction.PAUSE, actionOf("Pause!"))
        assertEquals(VideoAction.TOGGLE, actionOf("toggle"))
        assertEquals(VideoAction.TOGGLE, actionOf("play pause"))
        assertEquals(VideoAction.VOLUME_UP, actionOf("volume up"))
        assertEquals(VideoAction.VOLUME_DOWN, actionOf("volume down"))
        assertEquals(VideoAction.VOLUME_UP, actionOf("vol+"))
        assertEquals(VideoAction.VOLUME_DOWN, actionOf("vol-"))
        assertEquals(VideoAction.VOLUME_UP, actionOf("vol +"))
        assertEquals(VideoAction.VOLUME_DOWN, actionOf("quieter"))
    }

    @Test fun videoSetVolumeAndInvalid() {
        val set = VideoCommandParse.parse("volume 50")
            as VideoCommandParse.Parsed.Action
        assertEquals(VideoAction.SET_VOLUME, set.action)
        assertEquals(50, set.level)
        assertTrue(VideoCommandParse.parse("volume 101")
            is VideoCommandParse.Parsed.Invalid)
        assertTrue(VideoCommandParse.parse("volume loud")
            is VideoCommandParse.Parsed.Invalid)
        assertTrue(VideoCommandParse.parse("rewind")
            is VideoCommandParse.Parsed.Invalid)
        assertTrue(VideoCommandParse.parse("next episode")
            is VideoCommandParse.Parsed.Invalid)
    }

    @Test fun macVideoParsingValidated() {
        assertEquals(
            MacCommandParser.MacAction.Video(VideoAction.PAUSE),
            MacCommandParser.parse("video pause"))
        assertEquals(
            MacCommandParser.MacAction.Video(VideoAction.PLAY),
            MacCommandParser.parse("Video, play."))
        assertEquals(
            MacCommandParser.MacAction.Video(VideoAction.VOLUME_UP),
            MacCommandParser.parse("video volume up"))
        assertEquals(
            MacCommandParser.MacAction.Video(VideoAction.VOLUME_DOWN),
            MacCommandParser.parse("video vol-"))
        assertEquals(
            MacCommandParser.MacAction.Video(VideoAction.STATUS),
            MacCommandParser.parse("video"))
        assertEquals(
            MacCommandParser.MacAction.Video(
                VideoAction.SET_VOLUME, 40),
            MacCommandParser.parse("video volume 40"))
        assertTrue(MacCommandParser.parse("video rewind")
            is MacCommandParser.MacAction.Invalid)
        assertTrue(MacCommandParser.USAGE.contains("mac video play"))
    }

    // ------------------------------------------- browser sessions

    @Test fun browserPackageLabels() {
        assertEquals("Chrome",
            BrowserVideoApps.labelFor("com.android.chrome"))
        assertEquals("Firefox",
            BrowserVideoApps.labelFor("org.mozilla.firefox"))
        assertEquals("Brave",
            BrowserVideoApps.labelFor("com.brave.browser"))
        assertEquals("Edge",
            BrowserVideoApps.labelFor("com.microsoft.emmx"))
        assertEquals("Opera",
            BrowserVideoApps.labelFor("com.opera.browser"))
        assertEquals("Samsung Internet",
            BrowserVideoApps.labelFor("com.sec.android.app.sbrowser"))
        assertEquals("YouTube",
            BrowserVideoApps.labelFor("com.google.android.youtube"))
        assertNull(BrowserVideoApps.labelFor("com.pandora.android"))
        assertNull(BrowserVideoApps.labelFor(null))
        assertFalse(BrowserVideoApps
            .isBrowserVideoPackage("com.pandora.android"))
    }

    @Test fun sessionPreferencePrefersBrowserPlayingFirst() {
        val pandora = "com.pandora.android"
        val chrome = "com.android.chrome"
        val firefox = "org.mozilla.firefox"
        // Playing browser beats playing music app.
        assertEquals(1, VideoSessionPick.pickIndex(
            listOf(pandora, chrome), listOf(true, true)))
        // Paused browser still beats playing music for video.
        assertEquals(1, VideoSessionPick.pickIndex(
            listOf(pandora, chrome), listOf(true, false)))
        // Among browsers, the playing one wins.
        assertEquals(1, VideoSessionPick.pickIndex(
            listOf(chrome, firefox), listOf(false, true)))
        // No browser: playing session, else first.
        assertEquals(1, VideoSessionPick.pickIndex(
            listOf(pandora, "com.spotify.music"),
            listOf(false, true)))
        assertEquals(0, VideoSessionPick.pickIndex(
            listOf(pandora), listOf(false)))
        assertNull(VideoSessionPick.pickIndex(
            emptyList(), emptyList()))
        // Browser-only pick: none when only music apps exist.
        assertNull(VideoSessionPick.browserIndex(
            listOf(pandora), listOf(true)))
        assertEquals(1, VideoSessionPick.browserIndex(
            listOf(chrome, firefox), listOf(false, true)))
    }

    @Test fun phoneStatusLineHonest() {
        assertEquals("No browser video on phone",
            VideoText.phoneStatusLine(false, null, null, false))
        assertEquals("Chrome · Some Video · playing",
            VideoText.phoneStatusLine(
                true, "Chrome", "Some Video", true))
        assertEquals("YouTube · paused",
            VideoText.phoneStatusLine(true, "YouTube", null, false))
        assertEquals("Chrome · Some Video · paused",
            DashboardLogic.videoStatusLine(mapOf(
                "hasVideoSession" to true,
                "videoApp" to "Chrome",
                "videoTitle" to "Some Video",
                "videoPlaying" to false)))
        assertEquals("No browser video on phone",
            DashboardLogic.videoStatusLine(emptyMap()))
    }

    // ------------------------------------------------------ menu

    @Test fun menuAppendWebsiteVideo12() {
        // 1-11 unchanged, 12 is the new submenu (append-only).
        assertEquals(MenuChoice.Nav(MenuScreen.LIGHTS),
            Menu.resolveNumber(MenuScreen.MAIN, 1))
        assertEquals(MenuChoice.Nav(MenuScreen.CAMERA),
            Menu.resolveNumber(MenuScreen.MAIN, 11))
        assertEquals(MenuChoice.Nav(MenuScreen.VIDEO),
            Menu.resolveNumber(MenuScreen.MAIN, 12))
        assertEquals(MenuChoice.Invalid,
            Menu.resolveNumber(MenuScreen.MAIN, 13))
        assertTrue(Menu.text(MenuScreen.MAIN)
            .contains("12 📺 Web Video"))
        // Submenu actions + back 0.
        assertEquals(
            MenuChoice.Action(MenuScreen.VIDEO, "video toggle"),
            Menu.resolveNumber(MenuScreen.VIDEO, 1))
        assertEquals(
            MenuChoice.Action(MenuScreen.VIDEO, "video vol+"),
            Menu.resolveNumber(MenuScreen.VIDEO, 2))
        assertEquals(
            MenuChoice.Action(MenuScreen.VIDEO, "video vol-"),
            Menu.resolveNumber(MenuScreen.VIDEO, 3))
        assertEquals(
            MenuChoice.Action(MenuScreen.VIDEO, "mac video toggle"),
            Menu.resolveNumber(MenuScreen.VIDEO, 4))
        assertEquals(
            MenuChoice.Action(
                MenuScreen.VIDEO, "mac video volume up"),
            Menu.resolveNumber(MenuScreen.VIDEO, 5))
        assertEquals(
            MenuChoice.Action(
                MenuScreen.VIDEO, "mac video volume down"),
            Menu.resolveNumber(MenuScreen.VIDEO, 6))
        assertEquals(MenuChoice.Nav(MenuScreen.MAIN),
            Menu.resolveNumber(MenuScreen.VIDEO, 0))
        assertEquals(MenuCallback.Nav(MenuScreen.VIDEO),
            Menu.parseCallback("menu:video"))
        assertTrue(BotCommands.list.any { it.first == "video" })
        assertTrue(CommandHandler.HELP_TEXT.contains("video pause"))
        assertTrue(CommandHandler.HELP_TEXT
            .contains("mac video play/pause/toggle"))
    }

    // ------------------------------------------------- phone API

    @Test fun phoneApiVideoRoutesAllowlist() {
        assertEquals(ApiRoute.VIDEO,
            ApiRoutes.resolve("POST", "/api/video"))
        assertNull(ApiRoutes.resolve("GET", "/api/video"))
        assertEquals(ApiRoute.VIDEO_NOWPLAYING,
            ApiRoutes.resolve("GET", "/api/video/nowplaying"))
        assertEquals(ApiRoute.VIDEO_NOWPLAYING,
            ApiRoutes.resolve("POST", "/api/video/nowplaying"))
        assertEquals(ApiRoute.VIDEO_NOWPLAYING,
            ApiRoutes.resolve("GET", "/api/video/status"))
        assertNull(ApiRoutes.resolve("DELETE", "/api/video"))
        assertNull(ApiRoutes.resolve("POST", "/api/videoX"))
        assertNull(ApiRoutes.resolve("POST", "/api/video/shell"))
    }

    @Test fun phoneApiVideoValidationStrict() {
        assertEquals(ParsedCommand(Command.VIDEO, "pause"),
            ApiRoutes.videoCommand(mapOf("action" to "pause")))
        assertEquals(ParsedCommand(Command.VIDEO, "volume up"),
            ApiRoutes.videoCommand(mapOf("action" to "volumeUp")))
        assertEquals(ParsedCommand(Command.VIDEO, "volume down"),
            ApiRoutes.videoCommand(mapOf("action" to "volumeDown")))
        assertEquals(ParsedCommand(Command.VIDEO, "setvolume 25"),
            ApiRoutes.videoCommand(
                mapOf("action" to "setVolume", "level" to 25)))
        assertNull(ApiRoutes.videoCommand(
            mapOf("action" to "setVolume")))
        assertNull(ApiRoutes.videoCommand(
            mapOf("action" to "setVolume", "level" to 101)))
        assertNull(ApiRoutes.videoCommand(
            mapOf("action" to "setVolume", "level" to -1)))
        assertNull(ApiRoutes.videoCommand(
            mapOf("action" to "rewind")))
        assertNull(ApiRoutes.videoCommand(
            mapOf("action" to "status")))
        assertNull(ApiRoutes.videoCommand(emptyMap()))
    }

    // ------------------------------------------- Mac LAN client

    @Test fun macVideoLanPathAndBody() {
        assertEquals(
            "https://192.168.254.79:8772/api/lan/video/mac",
            MacCameraLanClient.requestUrl("192.168.254.79:8765",
                "/api/lan/video/mac"))
        assertEquals(
            "https://192.168.254.79:8772/api/lan/video/mac/status",
            MacCameraLanClient.requestUrl("192.168.254.79",
                "/api/lan/video/mac/status"))
        assertEquals("{\"action\":\"pause\"}",
            MacCameraLanClient.videoBody("pause", null))
        assertEquals("{\"action\":\"volumeUp\"}",
            MacCameraLanClient.videoBody("volumeUp", null))
        assertEquals("{\"action\":\"setVolume\",\"level\":30}",
            MacCameraLanClient.videoBody("setVolume", 30))
        // Level is not sent for non-setVolume actions.
        assertEquals("{\"action\":\"play\"}",
            MacCameraLanClient.videoBody("play", 30))
        assertNull(MacCameraLanClient.videoBody("rewind", null))
        assertNull(MacCameraLanClient.videoBody("status", null))
        assertNull(MacCameraLanClient.videoBody("setVolume", null))
        assertNull(MacCameraLanClient.videoBody("setVolume", 101))
    }

    @Test fun macVideoLanBlankSetupAndBadAction() {
        val noHost = MacCameraLanClient.videoMac("", "tok", "a".repeat(64), "pause")
        assertEquals(false, noHost["ok"])
        assertTrue(noHost["error"].toString()
            .contains("No Mac address"))
        val noToken = MacCameraLanClient.videoMac(
            "192.168.254.79", "  ", "a".repeat(64), "pause")
        assertEquals(false, noToken["ok"])
        assertTrue(noToken["error"].toString()
            .contains("No Mac token"))
        val bad = MacCameraLanClient.videoMac(
            "192.168.254.79", "tok", "a".repeat(64), "rewind")
        assertEquals(false, bad["ok"])
        assertTrue(bad["error"].toString()
            .contains("Unknown Mac video action"))
        val noHostStatus =
            MacCameraLanClient.videoMacStatus("", "tok", "a".repeat(64))
        assertEquals(false, noHostStatus["ok"])
    }

    @Test fun macVideoErrorWordingKeepsCameraWording() {
        val video404 = MacCameraLanClient.httpError(
            404, "not found", "mac.local", "tok", "Mac-video")
        assertTrue(video404, video404.contains("Mac-video"))
        assertTrue(video404, video404.contains("website-video"))
        val camera404 = MacCameraLanClient.httpError(
            404, "not found", "mac.local", "tok")
        assertTrue(camera404, camera404.contains("Mac-camera"))
        assertTrue(camera404, camera404.contains("v1.8.2"))
        val unreachable = MacCameraLanClient.transportError(
            "mac.local", java.net.ConnectException("refused"),
            "tok", "Mac-video")
        assertTrue(unreachable,
            unreachable.contains("Command Center running"))
        assertTrue(unreachable, unreachable.contains("must be"))
    }

    @Test fun macVideoReplyFormatting() {
        assertEquals("📺 Paused Safari.",
            VideoText.macReply(mapOf(
                "ok" to true, "message" to "Paused Safari.")))
        val composed = VideoText.macReply(mapOf(
            "ok" to true, "action" to "pause",
            "frontmostApp" to "Google Chrome",
            "isBrowser" to true, "volume" to 40))
        assertTrue(composed, composed.contains("Google Chrome"))
        assertTrue(composed, composed.contains("volume 40"))
        val notBrowser = VideoText.macReply(mapOf(
            "ok" to true, "action" to "pause",
            "frontmostApp" to "Finder", "isBrowser" to false))
        assertTrue(notBrowser, notBrowser.contains("not a browser"))
        assertEquals("📺 Mac video: no browser window",
            VideoText.macReply(mapOf(
                "ok" to false, "error" to "no browser window")))
        val status = VideoText.macStatusReply(mapOf(
            "ok" to true, "frontmostApp" to "Safari",
            "isBrowser" to true, "volume" to 55))
        assertTrue(status, status.contains("Safari (browser)"))
        assertTrue(status, status.contains("volume 55"))
        assertTrue(VideoText.macStatusReply(mapOf(
            "ok" to false, "error" to "down"))
            .contains("down"))
    }
}
