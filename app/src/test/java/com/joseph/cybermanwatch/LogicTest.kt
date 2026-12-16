package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun parsesMenuAliases() {
        assertEquals(Command.MENU, CommandParser.parse("menu").command)
        assertEquals(Command.MENU, CommandParser.parse("/gui").command)
        assertEquals(Command.MENU, CommandParser.parse("buttons").command)
        assertEquals(Command.MENU, CommandParser.parse("panel").command)
        assertEquals(Command.CONTROLS, CommandParser.parse("controls").command)
    }

    @Test fun menuNavigationCallbacks() {
        assertEquals(MenuCallback.Nav(MenuScreen.MAIN), Menu.parseCallback("menu:main"))
        assertEquals(MenuCallback.Nav(MenuScreen.LIGHTS), Menu.parseCallback("menu:lights"))
        assertEquals(MenuCallback.Nav(MenuScreen.MUSIC), Menu.parseCallback("menu:music"))
        assertEquals(MenuCallback.Nav(MenuScreen.PHONE), Menu.parseCallback("menu:phone"))
        assertNull(Menu.parseCallback("menu:nope"))
        assertNull(Menu.parseCallback("garbage"))
        assertNull(Menu.parseCallback("do:lights:"))
        assertNull(Menu.parseCallback("do:nope:lights on"))
    }

    @Test fun menuActionCallbacksMapToTypedCommands() {
        assertEquals(
            MenuCallback.Action(MenuScreen.LIGHTS, "lights off"),
            Menu.parseCallback("do:lights:lights off")
        )
        // Every action button must map to a real, known typed command.
        for (screen in MenuScreen.values()) {
            for (row in Menu.buttons(screen)) {
                for (btn in row) {
                    val cb = Menu.parseCallback(btn.callbackData)
                    assertTrue("unparseable callback ${btn.callbackData}", cb != null)
                    if (cb is MenuCallback.Action) {
                        assertFalse(
                            "unknown command ${cb.commandText}",
                            CommandParser.parse(cb.commandText).command == Command.UNKNOWN
                        )
                    }
                }
            }
        }
    }

    @Test fun menuLayoutFitsWatch() {
        for (screen in MenuScreen.values()) {
            for (row in Menu.buttons(screen)) {
                assertTrue("row too wide on $screen", row.size <= 2)
                for (btn in row) {
                    // Telegram callback_data limit is 64 bytes.
                    assertTrue(btn.callbackData.toByteArray().size <= 64)
                    assertTrue("label too long: ${btn.label}", btn.label.length <= 14)
                }
            }
        }
        // Submenus can always get back to main; main reaches every section.
        for (screen in listOf(MenuScreen.LIGHTS, MenuScreen.MUSIC, MenuScreen.PHONE)) {
            val callbacks = Menu.buttons(screen).flatten().map { it.callbackData }
            assertTrue("$screen has no way back", "menu:main" in callbacks)
        }
        val mainCallbacks = Menu.buttons(MenuScreen.MAIN).flatten().map { it.callbackData }
        assertTrue("menu:lights" in mainCallbacks)
        assertTrue("menu:music" in mainCallbacks)
        assertTrue("menu:phone" in mainCallbacks)
        assertTrue("do:main:status" in mainCallbacks)
    }

    @Test fun legacyControlCallbacksStillWork() {
        assertEquals(MenuCallback.Action(MenuScreen.MUSIC, "prev"), Menu.parseCallback("prev"))
        assertEquals(MenuCallback.Action(MenuScreen.MUSIC, "toggle"), Menu.parseCallback("toggle"))
        assertEquals(MenuCallback.Action(MenuScreen.MUSIC, "skip"), Menu.parseCallback("next"))
        assertEquals(MenuCallback.Action(MenuScreen.PHONE, "ring"), Menu.parseCallback("ring"))
        assertEquals(
            MenuCallback.Action(MenuScreen.PHONE, "flashlight on"),
            Menu.parseCallback("flashlight")
        )
        // Prev-track and menu-back are distinct callbacks.
        val musicCallbacks = Menu.buttons(MenuScreen.MUSIC).flatten().map { it.callbackData }
        assertTrue("do:music:prev" in musicCallbacks)
        assertTrue("menu:main" in musicCallbacks)
    }

    @Test fun textMenuNumbersMatchActions() {
        // Main menu numbering.
        assertEquals(MenuChoice.Nav(MenuScreen.LIGHTS), Menu.resolveNumber(MenuScreen.MAIN, 1))
        assertEquals(MenuChoice.Nav(MenuScreen.MUSIC), Menu.resolveNumber(MenuScreen.MAIN, 2))
        assertEquals(MenuChoice.Nav(MenuScreen.PHONE), Menu.resolveNumber(MenuScreen.MAIN, 3))
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "status"), Menu.resolveNumber(MenuScreen.MAIN, 4))
        assertEquals(MenuChoice.Close, Menu.resolveNumber(MenuScreen.MAIN, 0))
        // Lights: 1 on, 2 off, 11 status, 0 back.
        assertEquals(MenuChoice.Action(MenuScreen.LIGHTS, "lights on"), Menu.resolveNumber(MenuScreen.LIGHTS, 1))
        assertEquals(MenuChoice.Action(MenuScreen.LIGHTS, "lights off"), Menu.resolveNumber(MenuScreen.LIGHTS, 2))
        assertEquals(MenuChoice.Action(MenuScreen.LIGHTS, "lights status"), Menu.resolveNumber(MenuScreen.LIGHTS, 11))
        assertEquals(MenuChoice.Nav(MenuScreen.MAIN), Menu.resolveNumber(MenuScreen.LIGHTS, 0))
        // Music: 1 toggle, 3 prev. Phone: 1 ring, 7 dismiss.
        assertEquals(MenuChoice.Action(MenuScreen.MUSIC, "toggle"), Menu.resolveNumber(MenuScreen.MUSIC, 1))
        assertEquals(MenuChoice.Action(MenuScreen.MUSIC, "prev"), Menu.resolveNumber(MenuScreen.MUSIC, 3))
        assertEquals(MenuChoice.Action(MenuScreen.PHONE, "ring"), Menu.resolveNumber(MenuScreen.PHONE, 1))
        assertEquals(MenuChoice.Action(MenuScreen.PHONE, "dismiss"), Menu.resolveNumber(MenuScreen.PHONE, 7))
        // v1.4: main 5 Mac, 6 Spark; lights scenes appended after 11.
        assertEquals(MenuChoice.Nav(MenuScreen.MAC), Menu.resolveNumber(MenuScreen.MAIN, 5))
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "spark"), Menu.resolveNumber(MenuScreen.MAIN, 6))
        assertEquals(MenuChoice.Action(MenuScreen.LIGHTS, "lights movie"), Menu.resolveNumber(MenuScreen.LIGHTS, 12))
        assertEquals(MenuChoice.Action(MenuScreen.MAC, "mac screenshot"), Menu.resolveNumber(MenuScreen.MAC, 5))
        // v1.9: main 10 Server (appended, nothing renumbered).
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "server status"), Menu.resolveNumber(MenuScreen.MAIN, 10))
        // v2.0: main 11 Security (appended, nothing renumbered).
        assertEquals(MenuChoice.Nav(MenuScreen.CAMERA), Menu.resolveNumber(MenuScreen.MAIN, 11))
        // v2.1.9: main 12 Website Video (appended).
        assertEquals(MenuChoice.Nav(MenuScreen.VIDEO), Menu.resolveNumber(MenuScreen.MAIN, 12))
        // Out of range.
        assertEquals(MenuChoice.Invalid, Menu.resolveNumber(MenuScreen.MAIN, 13))
        assertEquals(MenuChoice.Invalid, Menu.resolveNumber(MenuScreen.LIGHTS, 18))
        assertEquals(MenuChoice.Invalid, Menu.resolveNumber(MenuScreen.MUSIC, 99))
        assertEquals(MenuChoice.Invalid, Menu.resolveNumber(MenuScreen.PHONE, -1))
    }

    @Test fun textMenuRendering() {
        val main = Menu.text(MenuScreen.MAIN)
        assertTrue(main.contains("1 💡 Lights"))
        assertTrue(main.contains("4 📊 Status"))
        assertTrue(main.contains("0 ✖ Close"))
        assertTrue(main.endsWith("Reply with a number"))
        val lights = Menu.text(MenuScreen.LIGHTS)
        assertTrue(lights.contains("1 💡 On"))
        assertTrue(lights.contains("2 🌑 Off"))
        assertTrue(lights.contains("11 📊 Status"))
        assertTrue(lights.contains("0 ⬅ Back"))
        // Every numbered line's label matches its entry, in order.
        for (screen in MenuScreen.values()) {
            val lines = Menu.text(screen).lines()
            Menu.numberedEntries(screen).forEachIndexed { i, entry ->
                assertTrue(lines.contains("${i + 1} ${entry.label}"))
                // Every action reachable by number is a known command.
                val choice = Menu.resolveNumber(screen, i + 1)
                assertFalse(choice == MenuChoice.Invalid)
                if (choice is MenuChoice.Action) {
                    assertFalse(
                        CommandParser.parse(choice.commandText).command == Command.UNKNOWN
                    )
                }
            }
        }
    }

    @Test fun botCommandsJson() {
        val json = BotCommands.json()
        for (name in listOf("menu", "lights", "music", "phone", "status", "help")) {
            assertTrue(json.contains("\"command\":\"$name\""))
        }
        assertTrue(json.startsWith("{\"commands\":["))
        assertTrue(json.endsWith("]}"))
    }
}
