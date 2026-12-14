package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.6: clipboard / photo / battery parsing + pure logic. */
class PhoneExtrasTest {

    // --- CommandParser ---

    @Test fun clipPreservesFreeText() {
        val p = CommandParser.parse("clip Hello, World! https://example.com/a?b=1")
        assertEquals(Command.CLIP, p.command)
        assertEquals("Hello, World! https://example.com/a?b=1", p.argument)
    }

    @Test fun clipDictatedHead() {
        val p = CommandParser.parse("Clip, buy milk.")
        assertEquals(Command.CLIP, p.command)
        assertEquals("buy milk.", p.argument)
    }

    @Test fun clipEmptyIsUsagePath() {
        assertEquals("", CommandParser.parse("clip").argument)
        assertEquals(Command.CLIP, CommandParser.parse("clipboard").command)
    }

    @Test fun photoVariants() {
        assertEquals(Command.PHOTO, CommandParser.parse("photo").command)
        assertEquals("", CommandParser.parse("photo").argument)
        assertEquals("front", CommandParser.parse("Photo, front.").argument)
        assertEquals("front", CommandParser.parse("camera front").argument)
        assertEquals("back", CommandParser.parse("snap back").argument)
    }

    @Test fun batteryCommand() {
        assertEquals(Command.BATTERY, CommandParser.parse("Battery.").command)
    }

    // --- Mac clipboard parsing ---

    @Test fun macClipboardGet() {
        assertEquals(MacCommandParser.MacAction.ClipboardGet,
            MacCommandParser.parse("clipboard"))
        assertEquals(MacCommandParser.MacAction.ClipboardGet,
            MacCommandParser.parse("clip"))
        assertEquals(MacCommandParser.MacAction.ClipboardGet,
            MacCommandParser.parse("Clipboard."))
    }

    @Test fun macClipboardSetPreservesText() {
        val a = MacCommandParser.parse("clip Hello, Mac! 42")
        assertEquals(MacCommandParser.MacAction.ClipboardSet("Hello, Mac! 42"), a)
        val b = MacCommandParser.parse("clipboard some text here")
        assertEquals(MacCommandParser.MacAction.ClipboardSet("some text here"), b)
    }

    // --- ClipText ---

    @Test fun clipTextShortUnchanged() {
        assertEquals("hello", ClipText.truncate("hello"))
    }

    @Test fun clipTextTruncatesWithNote() {
        val long = "x".repeat(5000)
        val out = ClipText.truncate(long)
        assertTrue(out.length < 3600)
        assertTrue(out.contains("5000 chars total"))
    }

    @Test fun clipTextDoesNotSplitSurrogate() {
        val s = "a".repeat(3499) + "😀" + "b".repeat(100)
        val out = ClipText.truncate(s)
        // No dangling high surrogate before the truncation note.
        assertTrue(!Character.isHighSurrogate(out[3498]))
    }

    // --- BatteryLogic.decide ---

    @Test fun batteryAboveLowQuiet() {
        assertEquals(BatteryLogic.Decision.None,
            BatteryLogic.decide(85, false, false, false))
        assertEquals(BatteryLogic.Decision.None,
            BatteryLogic.decide(21, false, false, false))
    }

    @Test fun batteryAlertsAt20Once() {
        assertEquals(BatteryLogic.Decision.Alert(20),
            BatteryLogic.decide(20, false, false, false))
        assertEquals(BatteryLogic.Decision.None,
            BatteryLogic.decide(19, false, true, false))
        assertEquals(BatteryLogic.Decision.None,
            BatteryLogic.decide(15, false, true, false))
    }

    @Test fun batteryAlertsAt10Once() {
        assertEquals(BatteryLogic.Decision.Alert(10),
            BatteryLogic.decide(10, false, true, false))
        assertEquals(BatteryLogic.Decision.None,
            BatteryLogic.decide(5, false, true, true))
    }

    @Test fun batteryStraightToCriticalAlertsCriticalOnly() {
        assertEquals(BatteryLogic.Decision.Alert(10),
            BatteryLogic.decide(8, false, false, false))
    }

    @Test fun batteryChargingResets() {
        assertEquals(BatteryLogic.Decision.Reset,
            BatteryLogic.decide(15, true, true, false))
        assertEquals(BatteryLogic.Decision.None,
            BatteryLogic.decide(15, true, false, false))
        // Recovered above 20 without charging flag also resets.
        assertEquals(BatteryLogic.Decision.Reset,
            BatteryLogic.decide(50, false, true, true))
    }

    // --- BatteryLogic.format ---

    @Test fun batteryFormatPhoneOnly() {
        assertEquals("📱 Phone battery: 73%",
            BatteryLogic.format(73, false, null, false))
        assertEquals("📱 Phone battery: 73% (charging)",
            BatteryLogic.format(73, true, null, false))
    }

    @Test fun batteryFormatWithMac() {
        val out = BatteryLogic.format(73, false, "85% (discharging)", true)
        assertTrue(out.contains("Phone battery: 73%"))
        assertTrue(out.contains("Mac battery: 85% (discharging)"))
    }

    @Test fun batteryFormatMacUnreachableHonest() {
        val out = BatteryLogic.format(73, false, null, true)
        assertTrue(out.contains("couldn't reach the Mac agent"))
    }

    @Test fun batteryFormatUnknownPhone() {
        assertTrue(BatteryLogic.format(null, false, null, false)
            .contains("unknown"))
    }

    // --- Menu appends (existing numbering untouched) ---

    @Test fun menuAppendsPhotoBatteryClipboard() {
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "photo"),
            Menu.resolveNumber(MenuScreen.MAIN, 7))
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "battery"),
            Menu.resolveNumber(MenuScreen.MAIN, 8))
        assertEquals(MenuChoice.Action(MenuScreen.PHONE, "photo"),
            Menu.resolveNumber(MenuScreen.PHONE, 8))
        assertEquals(MenuChoice.Action(MenuScreen.PHONE, "battery"),
            Menu.resolveNumber(MenuScreen.PHONE, 9))
        assertEquals(MenuChoice.Action(MenuScreen.MAC, "mac clipboard"),
            Menu.resolveNumber(MenuScreen.MAC, 7))
        // Pre-1.6 numbering still intact.
        assertEquals(MenuChoice.Nav(MenuScreen.LIGHTS),
            Menu.resolveNumber(MenuScreen.MAIN, 1))
        assertEquals(MenuChoice.Action(MenuScreen.MAC, "mac screenshot"),
            Menu.resolveNumber(MenuScreen.MAC, 5))
    }

    // --- Camera error mapping (v1.6.1) ---

    @Test fun cameraError4ExplainsBackgroundBlock() {
        val m = CameraErrors.message(4)
        assertTrue(m.contains("error (4)"))
        assertTrue(m.contains("bridge"))
        assertTrue(m.contains("photo"))
    }

    @Test fun cameraErrorsHumanForKnownCodes() {
        assertTrue(CameraErrors.message(1).contains("in use"))
        assertTrue(CameraErrors.message(2).contains("too many"))
        assertTrue(CameraErrors.message(3).contains("disabled"))
        assertTrue(CameraErrors.message(5).contains("camera service"))
        assertEquals("camera error 99", CameraErrors.message(99))
    }
}
