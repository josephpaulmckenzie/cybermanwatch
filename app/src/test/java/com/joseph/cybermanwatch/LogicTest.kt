package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {

    @Test fun parsesBasicCommands() {
        assertEquals(Command.PAUSE, CommandParser.parse("pause").command)
        assertEquals(Command.PLAY, CommandParser.parse("/play").command)
        assertEquals(Command.NEXT, CommandParser.parse("skip").command)
        assertEquals(Command.PREV, CommandParser.parse("back").command)
        assertEquals(Command.VOL_UP, CommandParser.parse("vol+").command)
        assertEquals(Command.VOL_DOWN, CommandParser.parse("vol-").command)
        assertEquals(Command.RING, CommandParser.parse("ring").command)
        assertEquals(Command.HELP, CommandParser.parse("/start").command)
    }

    @Test fun parsesBotSuffixAndCase() {
        assertEquals(Command.PAUSE, CommandParser.parse("/Pause@MyBot").command)
        assertEquals(Command.STATUS, CommandParser.parse("  STATUS ").command)
    }

    @Test fun parsesReplyWithArgument() {
        val p = CommandParser.parse("reply on my way home")
        assertEquals(Command.REPLY, p.command)
        assertEquals("on my way home", p.argument)
    }

    @Test fun parsesFlashlightAndDnd() {
        assertEquals(Command.FLASHLIGHT_ON, CommandParser.parse("flashlight").command)
        assertEquals(Command.FLASHLIGHT_OFF, CommandParser.parse("flashlight off").command)
        assertEquals(Command.DND_ON, CommandParser.parse("dnd on").command)
        assertEquals(Command.DND_OFF, CommandParser.parse("dnd off").command)
    }

    @Test fun unknownCommand() {
        assertEquals(Command.UNKNOWN, CommandParser.parse("launch missiles").command)
        assertEquals(Command.UNKNOWN, CommandParser.parse("").command)
    }

    @Test fun deduperCollapsesWithinWindow() {
        val d = Deduper(windowMs = 60_000)
        assertTrue(d.shouldSend("k", 0))
        assertFalse(d.shouldSend("k", 30_000))
        assertTrue(d.shouldSend("other", 30_000))
        assertTrue(d.shouldSend("k", 61_000))
    }

    @Test fun formatterBasic() {
        val out = NotificationFormatter.format("Messages", "Mom", "Dinner at 6?")
        assertEquals("📱 Messages\nMom\nDinner at 6?", out)
    }

    @Test fun formatterSkipsDuplicateTitleText() {
        val out = NotificationFormatter.format("App", "Same", "Same")
        assertEquals("📱 App\nSame", out)
    }

    @Test fun formatterTruncatesLong() {
        val out = NotificationFormatter.format("App", "T", "x".repeat(5000))
        assertTrue(out.length <= 3901)
    }

    @Test fun noiseFilter() {
        assertTrue(NoiseFilter.isTelegram("org.telegram.messenger"))
        assertFalse(NoiseFilter.isTelegram("com.whatsapp"))
        assertTrue(NoiseFilter.isDefaultDenied("com.android.systemui"))
        assertFalse(NoiseFilter.isDefaultDenied("com.whatsapp"))
    }
}
