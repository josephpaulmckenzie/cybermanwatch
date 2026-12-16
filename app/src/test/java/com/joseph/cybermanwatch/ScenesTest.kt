package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ScenesTest {

    // ---- Scene names / alias / unknown ----

    @Test
    fun namesAreTheFiveScenes() {
        assertEquals(listOf("movie", "sunrise", "party", "night", "focus"), LightScenes.NAMES)
    }

    @Test
    fun isSceneAcceptsNamesAliasCaseAndWhitespace() {
        for (name in LightScenes.NAMES) assertTrue(name, LightScenes.isScene(name))
        assertTrue(LightScenes.isScene("bright")) // alias of focus
        assertTrue(LightScenes.isScene("  Movie "))
        assertTrue(LightScenes.isScene("BRIGHT"))
        assertTrue(LightScenes.isScene("Sunrise"))
    }

    @Test
    fun unknownSceneIsRejected() {
        assertFalse(LightScenes.isScene("disco"))
        assertFalse(LightScenes.isScene(""))
        assertFalse(LightScenes.isScene("movie night"))
        assertNull(LightScenes.scene("disco"))
        assertNull(LightScenes.scene(""))
        assertEquals("", LightScenes.describe("disco"))
        assertEquals("", LightScenes.describe(""))
    }

    @Test
    fun brightAliasMatchesFocus() {
        assertEquals(LightScenes.scene("focus"), LightScenes.scene("bright"))
        assertEquals(LightScenes.describe("focus"), LightScenes.describe(" BRIGHT "))
    }

    @Test
    fun describeIsOneLineForEveryScene() {
        for (name in LightScenes.NAMES + "bright") {
            val text = LightScenes.describe(name)
            assertTrue("$name: '$text'", text.isNotBlank())
            assertFalse("$name description must be one line", text.contains('\n'))
        }
        assertTrue(LightScenes.describe("movie").contains("15%"))
        assertTrue(LightScenes.describe("sunrise").contains("10 minutes"))
        assertTrue(LightScenes.describe("party").contains("2 minutes"))
    }

    // ---- Scene step invariants ----

    @Test
    fun everySceneIsNonEmptyTurnsOnAndHasNonNegativeDelays() {
        for (name in LightScenes.NAMES + "bright") {
            val steps = LightScenes.scene(name)
            assertNotNull(name, steps)
            assertTrue("$name must have steps", steps!!.isNotEmpty())
            for (step in steps) {
                assertEquals("$name step '${step.label}' must turn bulbs on", 1, step.attr["OnOff"])
                assertTrue("$name step '${step.label}' delay", step.delayBeforeMs >= 0L)
                assertTrue("$name step label", step.label.isNotBlank())
            }
        }
    }

    @Test
    fun singleStepScenesHaveExpectedValues() {
        fun onlyStep(name: String): SceneStep {
            val steps = LightScenes.scene(name)!!
            assertEquals("$name should be a single step", 1, steps.size)
            assertEquals(0L, steps[0].delayBeforeMs)
            return steps[0]
        }
        assertEquals(15, onlyStep("movie").attr["Dimming"])
        assertEquals(2700, onlyStep("movie").attr["CCT"])
        assertEquals(5, onlyStep("night").attr["Dimming"])
        assertEquals(2200, onlyStep("night").attr["CCT"])
        assertEquals(100, onlyStep("focus").attr["Dimming"])
        assertEquals(5000, onlyStep("focus").attr["CCT"])
    }

    @Test
    fun sunriseFadesUpMonotonicallyOverFiveToFifteenMinutes() {
        val steps = LightScenes.scene("sunrise")!!
        assertTrue("sunrise should be stepped, was ${steps.size}", steps.size in 5..20)
        assertEquals("first sunrise step is immediate", 0L, steps.first().delayBeforeMs)

        val brightness = steps.map { it.attr["Dimming"] as Int }
        assertEquals(5, brightness.first())
        assertEquals(100, brightness.last())
        for (i in 1 until brightness.size) {
            assertTrue("brightness must rise: $brightness", brightness[i] > brightness[i - 1])
        }
        val kelvin = steps.map { it.attr["CCT"] as Int }
        assertEquals(2200, kelvin.first())
        assertEquals(4000, kelvin.last())
        for (i in 1 until kelvin.size) {
            assertTrue("colour temperature must rise: $kelvin", kelvin[i] > kelvin[i - 1])
        }

        val totalMs = steps.sumOf { it.delayBeforeMs }
        assertTrue("sunrise total ${totalMs}ms", totalMs in 5 * 60_000L..15 * 60_000L)
    }

    @Test
    fun partyCyclesColoursIsBoundedAndEndsWarmWhite() {
        val steps = LightScenes.scene("party")!!
        val totalMs = steps.sumOf { it.delayBeforeMs }
        assertTrue("party total ${totalMs}ms must be <= 3 minutes", totalMs <= 3 * 60_000L)
        assertTrue("party should run about 2 minutes, was ${totalMs}ms", totalMs >= 60_000L)

        val colourSteps = steps.dropLast(1)
        assertTrue(colourSteps.isNotEmpty())
        for (step in colourSteps) {
            assertTrue("party step '${step.label}' must be a colour", step.attr.containsKey("RGBW"))
        }
        assertEquals(
            "party should cycle 8 distinct colours",
            8,
            colourSteps.map { it.attr["RGBW"] }.toSet().size,
        )
        assertEquals(
            "red is packed via AiDotProtocol.packRgbw",
            AiDotProtocol.packRgbw(0xFF0000),
            colourSteps.first().attr["RGBW"],
        )

        val last = steps.last()
        assertFalse("party must not end on a colour", last.attr.containsKey("RGBW"))
        assertEquals(80, last.attr["Dimming"])
        assertEquals(3000, last.attr["CCT"])
    }

    // ---- Timer parsing ----

    @Test
    fun timerParsesValidForms() {
        fun check(arg: String, action: String, minutes: Long) {
            val parsed = LightTimerParser.parse(arg)
            assertNotNull(arg, parsed)
            assertEquals(arg, action, parsed!!.action)
            assertEquals(arg, minutes * 60_000L, parsed.delayMs)
        }
        check("off in 30", "off", 30)
        check("on in 15", "on", 15)
        check("off in 30m", "off", 30)
        check("on in 1h", "on", 60)
        check("off in 1h30m", "off", 90)
        check("off in 1h 30m", "off", 90)
        check("off in 2h", "off", 120)
        check("off in 90m", "off", 90)
        check("  OFF IN 30M ", "off", 30)
        check("off in 1", "off", 1) // lower bound: 1 minute
        check("off in 12h", "off", 720) // upper bound: 12 hours
        check("off in 720", "off", 720)
    }

    @Test
    fun timerRejectsInvalidForms() {
        for (arg in listOf(
            "off", "on", "status", "", "garbage",
            "off in 0", "off in 0m", "off in 0h", "off in -5",
            "off in 99999", "off in 13h", "off in 721", "off in 12h1m",
            "off in", "off in abc", "off 30", "in 30", "off in 1.5h",
            "timer off", "off in 999999999999999999999",
        )) {
            assertNull("'$arg' must not parse", LightTimerParser.parse(arg))
        }
    }

    @Test
    fun timerCancelDetection() {
        assertTrue(LightTimerParser.isCancel("timer cancel"))
        assertTrue(LightTimerParser.isCancel("timer off"))
        assertTrue(LightTimerParser.isCancel("cancel timer"))
        assertTrue(LightTimerParser.isCancel("  Timer Cancel "))
        assertFalse(LightTimerParser.isCancel("off"))
        assertFalse(LightTimerParser.isCancel("timer"))
        assertFalse(LightTimerParser.isCancel("cancel"))
        assertFalse(LightTimerParser.isCancel("off in 30"))
        assertFalse(LightTimerParser.isCancel(""))
    }

    @Test
    fun formatDelayFormatsMinutesAndHours() {
        assertEquals("1 min", LightTimerParser.formatDelay(60_000L))
        assertEquals("30 min", LightTimerParser.formatDelay(30 * 60_000L))
        assertEquals("59 min", LightTimerParser.formatDelay(59 * 60_000L))
        assertEquals("1 h", LightTimerParser.formatDelay(60 * 60_000L))
        assertEquals("1 h 30 min", LightTimerParser.formatDelay(90 * 60_000L))
        assertEquals("2 h", LightTimerParser.formatDelay(120 * 60_000L))
        assertEquals("12 h", LightTimerParser.formatDelay(720 * 60_000L))
    }

    // ---- SceneRunner ----

    private fun tinyStep(delayMs: Long, label: String) =
        SceneStep(delayMs, mapOf("OnOff" to 1, "label" to label), label)

    private fun awaitTrue(description: String, timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(5L)
        }
        fail("timed out waiting for: $description")
    }

    @Test
    fun runnerAppliesStepsInOrderAndCallsOnDone() {
        val runner = SceneRunner()
        val applied = CopyOnWriteArrayList<String>()
        val done = CountDownLatch(1)
        runner.start(
            listOf(tinyStep(0L, "a"), tinyStep(20L, "b"), tinyStep(20L, "c")),
            apply = { attr -> applied.add(attr["label"] as String) },
            onDone = { done.countDown() },
        )
        assertTrue("onDone must fire", done.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("a", "b", "c"), applied.toList())
        awaitTrue("runner stops after completion") { !runner.isRunning() }
    }

    @Test
    fun runnerCancelStopsFurtherStepsAndSkipsOnDone() {
        val runner = SceneRunner()
        val applied = CopyOnWriteArrayList<String>()
        val firstApplied = CountDownLatch(1)
        val doneCalled = AtomicBoolean(false)
        runner.start(
            listOf(tinyStep(0L, "a"), tinyStep(5_000L, "b"), tinyStep(0L, "c")),
            apply = { attr ->
                applied.add(attr["label"] as String)
                firstApplied.countDown()
            },
            onDone = { doneCalled.set(true) },
        )
        assertTrue(firstApplied.await(3, TimeUnit.SECONDS))
        assertTrue("runner is running during the long delay", runner.isRunning())
        runner.cancel()
        assertFalse("cancel stops the run immediately", runner.isRunning())
        Thread.sleep(200L)
        assertEquals(listOf("a"), applied.toList())
        assertFalse("onDone must not fire for a cancelled run", doneCalled.get())
    }

    @Test
    fun runnerStartReplacesPreviousRun() {
        val runner = SceneRunner()
        val applied = CopyOnWriteArrayList<String>()
        val firstApplied = CountDownLatch(1)
        val firstDone = AtomicBoolean(false)
        val secondDone = CountDownLatch(1)
        runner.start(
            listOf(tinyStep(0L, "old-1"), tinyStep(5_000L, "old-2")),
            apply = { attr ->
                applied.add(attr["label"] as String)
                firstApplied.countDown()
            },
            onDone = { firstDone.set(true) },
        )
        assertTrue(firstApplied.await(3, TimeUnit.SECONDS))

        runner.start(
            listOf(tinyStep(0L, "new-1"), tinyStep(20L, "new-2")),
            apply = { attr -> applied.add(attr["label"] as String) },
            onDone = { secondDone.countDown() },
        )
        assertTrue("second run completes", secondDone.await(3, TimeUnit.SECONDS))
        Thread.sleep(200L)
        assertEquals(listOf("old-1", "new-1", "new-2"), applied.toList())
        assertFalse("superseded run must not call onDone", firstDone.get())
        awaitTrue("runner idle after second run") { !runner.isRunning() }
    }

    // ---- Absolute clock timers (v1.7) ----

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun at(day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(utc)
        cal.set(2026, Calendar.DECEMBER, day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    @Test
    fun clockParsesMeridiemForms() {
        val now = at(14, 12, 8) // Mon Dec 14 2026, 12:08 UTC
        val a = LightClockParser.parse("on at 1:00 pm", now, utc)!!
        assertEquals("on", a.action)
        assertEquals(at(14, 13, 0), a.deadlineMs)
        assertFalse(a.tomorrow)
        val b = LightClockParser.parse("off at 10:30pm", now, utc)!!
        assertEquals(at(14, 22, 30), b.deadlineMs)
        val c = LightClockParser.parse("on at 1 pm", now, utc)!!
        assertEquals(at(14, 13, 0), c.deadlineMs)
        // Dictation punctuation/case tolerated.
        val d = LightClockParser.parse("On, at 1:00 PM.", now, utc)!!
        assertEquals(at(14, 13, 0), d.deadlineMs)
    }

    @Test
    fun clockPassedTimeRollsToTomorrow() {
        val now = at(14, 12, 8)
        val a = LightClockParser.parse("on at 11:00 am", now, utc)!!
        assertEquals(at(15, 11, 0), a.deadlineMs)
        assertTrue(a.tomorrow)
        // Exactly now counts as passed.
        val b = LightClockParser.parse("off at 12:08 pm", now, utc)!!
        assertEquals(at(15, 12, 8), b.deadlineMs)
        assertTrue(b.tomorrow)
        assertTrue(LightClockParser.formatDeadline(a.deadlineMs, now, utc)
            .startsWith("tomorrow (Tue Dec 15) at 11:00 AM"))
        assertEquals("today at 1:00 PM",
            LightClockParser.formatDeadline(at(14, 13, 0), now, utc))
    }

    @Test
    fun clockWordForms() {
        val now = at(14, 12, 8)
        // "on at one": next occurrence is 1 PM today.
        assertEquals(at(14, 13, 0),
            LightClockParser.parse("on at one", now, utc)!!.deadlineMs)
        assertEquals(at(14, 22, 30),
            LightClockParser.parse("off at ten thirty pm", now, utc)!!.deadlineMs)
        assertEquals(at(14, 22, 30),
            LightClockParser.parse("off at half past ten", now, utc)!!.deadlineMs)
        assertEquals(at(15, 0, 0),
            LightClockParser.parse("off at midnight", now, utc)!!.deadlineMs)
        // Noon already passed at 12:08 -> tomorrow.
        val noon = LightClockParser.parse("on at noon", now, utc)!!
        assertEquals(at(15, 12, 0), noon.deadlineMs)
        assertTrue(noon.tomorrow)
    }

    @Test
    fun clockNoMeridiemNextOccurrenceAnd24h() {
        val now = at(14, 12, 8)
        // "at 11" -> 11 PM today (next occurrence), not tomorrow 11 AM.
        assertEquals(at(14, 23, 0),
            LightClockParser.parse("off at 11", now, utc)!!.deadlineMs)
        assertEquals(at(14, 13, 0),
            LightClockParser.parse("on at 13:00", now, utc)!!.deadlineMs)
        assertEquals(at(15, 9, 15),
            LightClockParser.parse("on at 9:15 am", now, utc)!!.deadlineMs)
    }

    @Test
    fun clockRejectsInvalid() {
        val now = at(14, 12, 8)
        for (arg in listOf(
            "on at 25:00", "on at 1:99 pm", "on at 13 pm", "on at banana",
            "on at", "at 1 pm", "on 1 pm", "off in 30", "on at 0 pm"
        )) {
            assertNull(arg, LightClockParser.parse(arg, now, utc))
        }
        assertTrue(LightClockParser.looksLike("on at banana"))
        assertFalse(LightClockParser.looksLike("off in 30"))
        // Relative timers unchanged.
        assertEquals(30 * 60_000L, LightTimerParser.parse("off in 30")!!.delayMs)
    }
}
