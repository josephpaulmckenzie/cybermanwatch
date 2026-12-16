package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardTest {

    @Test fun systemLabelAllOnline() {
        assertEquals("● SYSTEM ONLINE",
            DashboardLogic.systemLabel(true, true, true, true))
    }

    @Test fun systemLabelPartialAndChecking() {
        assertEquals("● PARTIALLY ONLINE",
            DashboardLogic.systemLabel(true, false, true, true))
        assertEquals("● PARTIALLY ONLINE",
            DashboardLogic.systemLabel(true, null, null, null))
        assertEquals("● CHECKING…",
            DashboardLogic.systemLabel(null, null, null, null))
    }

    @Test fun lightsSummaryFromStatusText() {
        val text = "💡 Lights:\n• Wi-Fi RGBW A19 (2nd Gen)_1: on · 100% · 3000K"
        assertEquals("On · 100% · 3000K",
            DashboardLogic.lightsSummary(text))
        assertEquals("Wi-Fi RGBW A19 (2nd Gen)_1",
            DashboardLogic.bulbName(text))
    }

    @Test fun lightsSummaryOfflineIsHonest() {
        val text = "💡 Couldn't reach any bulb. Phone and bulb must " +
            "be on the same Wi-Fi"
        assertEquals("Couldn't reach any bulb. Phone and bulb must " +
            "be on the same Wi-Fi", DashboardLogic.lightsSummary(text))
        assertNull(DashboardLogic.bulbName(text))
    }

    @Test fun macCameraLabelStates() {
        assertEquals("Mac camera: Command Center unreachable",
            DashboardLogic.macCameraLabel(null))
        assertEquals("Mac camera: ARMED · alerts 2 · Mac kept awake",
            DashboardLogic.macCameraLabel(linkedMapOf(
                "armed" to true, "alertCount" to 2,
                "awakeHeld" to true)))
        assertEquals("Mac camera: Off · alerts 0\n⚠ ffmpeg missing",
            DashboardLogic.macCameraLabel(linkedMapOf(
                "armed" to false, "alertCount" to 0,
                "lastError" to "ffmpeg missing")))
    }

    @Test fun macCameraShortLabelOneLine() {
        assertEquals("Mac: unreachable",
            DashboardLogic.macCameraShortLabel(null))
        assertEquals("Mac: ARMED",
            DashboardLogic.macCameraShortLabel(
                linkedMapOf("armed" to true, "alertCount" to 9,
                    "awakeHeld" to true, "lastError" to "boom")))
        assertEquals("Mac: off",
            DashboardLogic.macCameraShortLabel(
                linkedMapOf("armed" to false)))
        // Detail label keeps what the one-liner leaves out.
        assertTrue(DashboardLogic.macCameraLabel(
            linkedMapOf("armed" to true, "alertCount" to 9))
            .contains("alerts 9"))
    }

    @Test fun macCamButtonsAlwaysVisibleHonestStates() {
        // Unreachable: all disabled.
        assertEquals(Triple(false, false, false),
            DashboardLogic.macCamButtons(false, null))
        assertEquals(Triple(false, false, false),
            DashboardLogic.macCamButtons(false, true))
        // Reachable + off: Arm + Live, no Disarm.
        assertEquals(Triple(true, false, true),
            DashboardLogic.macCamButtons(true, false))
        // Reachable + armed: Disarm + Live, no Arm.
        assertEquals(Triple(false, true, true),
            DashboardLogic.macCamButtons(true, true))
    }
    @Test fun sensitivitySegmentedOptionsAndHighlight() {
        // v2.1.7 visible Low/Medium/High in both camera sections.
        assertEquals(listOf("low", "medium", "high"),
            DashboardLogic.SENSITIVITY_OPTIONS)
        assertEquals(listOf("Low", "Medium", "High"),
            DashboardLogic.SENSITIVITY_OPTIONS.map {
                DashboardLogic.sensitivityLabel(it) })
        // Exactly the current value is highlighted.
        for (opt in DashboardLogic.SENSITIVITY_OPTIONS) {
            assertTrue(DashboardLogic.sensitivitySelected(opt, opt))
            assertFalse(DashboardLogic.sensitivitySelected(
                opt, if (opt == "low") "high" else "low"))
        }
        assertTrue(DashboardLogic.sensitivitySelected(
            "MEDIUM", "medium"))
        // Unknown/missing (old CC, unreachable): nothing highlighted.
        assertFalse(DashboardLogic.sensitivitySelected(null, "medium"))
        assertFalse(DashboardLogic.sensitivitySelected("bogus", "medium"))
        assertEquals("high",
            DashboardLogic.normalizeSensitivity(" High "))
        assertNull(DashboardLogic.normalizeSensitivity("bogus"))
        assertNull(DashboardLogic.normalizeSensitivity(null))
    }

    @Test fun macCameraLabelIncludesSensitivityDetail() {
        assertTrue(DashboardLogic.macCameraLabel(linkedMapOf(
            "armed" to true, "alertCount" to 1,
            "sensitivity" to "high"))
            .contains("sensitivity high"))
        // One-liner stays one line, no sensitivity clutter.
        assertEquals("Mac: ARMED",
            DashboardLogic.macCameraShortLabel(linkedMapOf(
                "armed" to true, "sensitivity" to "high")))
    }

    @Test fun appVersionFormatShowsNameAndCode() {
        assertEquals("v2.1.5 (30)", AppVersion.format("2.1.5", 30))
        assertEquals("v2.1.5", AppVersion.format(" 2.1.5 ", 0))
        assertEquals("vunknown", AppVersion.format(null, 0))
        assertEquals("vunknown (27)", AppVersion.format("", 27))
    }

    @Test fun captureSegmentedOptionsAndHighlight() {
        assertEquals(listOf("photo", "photo_video", "video"),
            DashboardLogic.CAPTURE_OPTIONS)
        assertEquals(listOf("Photo", "Photo+Video", "Video"),
            DashboardLogic.CAPTURE_OPTIONS.map {
                DashboardLogic.captureLabel(it) })
        for (opt in DashboardLogic.CAPTURE_OPTIONS) {
            assertTrue(DashboardLogic.captureSelected(opt, opt))
        }
        assertFalse(DashboardLogic.captureSelected(
            "photo", "video"))
        assertFalse(DashboardLogic.captureSelected(null, "video"))
        assertFalse(DashboardLogic.captureSelected("bogus", "video"))
        assertEquals("photo_video",
            DashboardLogic.normalizeCaptureMode(" Photo_Video "))
        assertNull(DashboardLogic.normalizeCaptureMode("bogus"))
        // Video-only honesty in the description.
        assertTrue(DashboardLogic.captureDescription(
            "Phone camera", "video").contains("no photo is saved"))
        assertTrue(DashboardLogic.captureDescription(
            "Mac camera", "video").contains("thumbnail buzz"))
    }

    @Test fun macCameraLabelCaptureAndRecording() {
        val label = DashboardLogic.macCameraLabel(linkedMapOf(
            "armed" to true, "alertCount" to 2,
            "captureMode" to "photo_video", "recording" to true))
        assertTrue(label, label.contains("Capture: Photo+Video"))
        assertTrue(label, label.contains("Recording"))
        assertEquals("Mac: ARMED · ● recording",
            DashboardLogic.macCameraShortLabel(linkedMapOf(
                "armed" to true, "recording" to true)))
        val videoOnly = DashboardLogic.macCameraLabel(linkedMapOf(
            "armed" to true, "captureMode" to "video"))
        assertTrue(videoOnly,
            videoOnly.contains("no photo is saved"))
    }
}
