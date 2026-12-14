package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.4.1: watch dictation inserts punctuation/capitalization; parsing must tolerate it. */
class DictationTest {

    @Test fun dictatedLightsSceneParses() {
        // The real-device bug: dictated "lights movie" got Unknown command.
        for (raw in listOf("Lights, movie.", "Lights movie.", "LIGHTS MOVIE!", "light's movie")) {
            val p = CommandParser.parse(raw)
            assertEquals(raw, Command.LIGHTS, p.command)
            assertEquals(raw, "movie", p.argument)
            assertTrue(raw, LightScenes.isScene(p.argument))
        }
    }

    @Test fun dictatedSingleWordCommandsParse() {
        assertEquals(Command.MENU, CommandParser.parse("Menu.").command)
        assertEquals(Command.PAUSE, CommandParser.parse("Pause!").command)
        assertEquals(Command.STATUS, CommandParser.parse("Status?").command)
        assertEquals(Command.NEXT, CommandParser.parse("Skip.").command)
        assertEquals(Command.FLASHLIGHT_OFF, CommandParser.parse("Flashlight off.").command)
        assertEquals(Command.DND_ON, CommandParser.parse("DND on!").command)
    }

    @Test fun dictatedLightsArgsParse() {
        assertEquals("off", CommandParser.parse("Lights off.").argument)
        assertEquals(LightIntent.Off, LightCommandParser.parse("off."))
        assertEquals(LightIntent.On, LightCommandParser.parse("on!"))
        val red = LightCommandParser.parse("red.")
        assertTrue(red is LightIntent.Color)
        assertEquals("red", (red as LightIntent.Color).name)
        assertEquals(LightIntent.Brightness(50), LightCommandParser.parse("50%."))
        assertEquals(LightIntent.Temp(3000), LightCommandParser.parse("3000k."))
        assertTrue(LightScenes.isScene("movie."))
        assertNotNull(LightScenes.scene("Sunrise!"))
        assertTrue(LightScenes.isScene("bright."))
    }

    @Test fun dictatedTimersParse() {
        assertEquals(
            LightTimerRequest("off", 30 * 60_000L),
            LightTimerParser.parse("off in 30.")
        )
        assertEquals(
            LightTimerRequest("off", 30 * 60_000L),
            LightTimerParser.parse("off, in 30 minutes.")
        )
        assertEquals(
            LightTimerRequest("on", 90 * 60_000L),
            LightTimerParser.parse("on in 1h30m.")
        )
        assertTrue(LightTimerParser.isCancel("timer cancel."))
        assertTrue(LightTimerParser.isCancel("Cancel timer!"))
        assertNull(LightTimerParser.parse("off in 0."))
    }

    @Test fun dictatedMacSubcommandsParse() {
        assertEquals(
            MacCommandParser.MacAction.Status,
            MacCommandParser.parse(CommandParser.parse("Mac status.").argument)
        )
        assertEquals(
            MacCommandParser.MacAction.Lock,
            MacCommandParser.parse(CommandParser.parse("Mac, lock!").argument)
        )
        assertEquals(MacCommandParser.MacAction.Screenshot, MacCommandParser.parse("screenshot."))
        assertTrue(MacCommandParser.parse("status please.") is MacCommandParser.MacAction.Invalid)
    }

    @Test fun freeTextPreservedVerbatim() {
        val spark = CommandParser.parse("Spark, what's the weather like tomorrow?")
        assertEquals(Command.SPARK, spark.command)
        assertEquals("what's the weather like tomorrow?", spark.argument)

        val ask = CommandParser.parse("Ask Spark, is it going to rain, yes or no?")
        assertEquals(Command.SPARK, ask.command)
        assertEquals("is it going to rain, yes or no?", ask.argument)

        val reply = CommandParser.parse("Reply, I'm on my way, see you at 5!")
        assertEquals(Command.REPLY, reply.command)
        assertEquals("I'm on my way, see you at 5!", reply.argument)

        val say = MacCommandParser.parse(
            CommandParser.parse("Mac say, Hello, world! Dinner's ready.").argument
        )
        assertEquals(MacCommandParser.MacAction.Say("Hello, world! Dinner's ready."), say)

        val open = MacCommandParser.parse("open, Safari")
        assertEquals(MacCommandParser.MacAction.Open("Safari"), open)
    }

    @Test fun structuredNormalizationKeepsHexAndPercent() {
        assertEquals("#00ff00", DictationText.structuredArg("#00FF00."))
        assertEquals("50%", DictationText.structuredArg("50%."))
        assertFalse(LightScenes.isScene("movie night."))
    }
}
