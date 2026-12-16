package com.joseph.cybermanwatch

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/**
 * Light scenes and timers for CybermanWatch v1.4.0.
 *
 * A scene is just an ordered list of [SceneStep]s: wait [SceneStep.delayBeforeMs],
 * then send the AiDot attribute map [SceneStep.attr] to every bulb (the same attr
 * maps [LightCommandParser.attrFor] produces). Every step turns the bulbs on
 * ("OnOff" to 1), so a scene works from off.
 *
 * Scene definitions:
 * - movie:   single step, dim warm white (15% / 2700K).
 * - night:   single step, very dim warm white (5% / 2200K) for night-time.
 * - focus:   single step, full daylight white (100% / 5000K); "bright" is an alias.
 * - sunrise: stepped fade over 10 minutes, 11 steps one minute apart, rising
 *            5% / 2200K -> 100% / 4000K (brightness and colour temperature both
 *            increase monotonically).
 * - party:   cycles 8 saturated colours every 2 seconds for 2 minutes total
 *            (60 colour steps), then a final warm-white step (80% / 3000K) so
 *            the bulbs are never left strobing forever.
 */
data class SceneStep(val delayBeforeMs: Long, val attr: Map<String, Any?>, val label: String)

object LightScenes {
    /** Canonical scene names, in menu order. "bright" is an alias of "focus", not listed. */
    val NAMES: List<String> = listOf("movie", "sunrise", "party", "night", "focus")

    private fun canonical(name: String): String? =
        when (val n = DictationText.structuredArg(name)) {
        "bright" -> "focus"
        in NAMES -> n
        else -> null
    }

    /** True if [name] is a known scene (or the "bright" alias). Case-insensitive, trimmed. */
    fun isScene(name: String): Boolean = canonical(name) != null

    /** Steps for [name], or null if unknown. Case-insensitive, trimmed. */
    fun scene(name: String): List<SceneStep>? = when (canonical(name)) {
        "movie" -> listOf(whiteStep(0L, dimming = 15, kelvin = 2700, label = "Movie: 15% warm 2700K"))
        "night" -> listOf(whiteStep(0L, dimming = 5, kelvin = 2200, label = "Night: 5% warm 2200K"))
        "focus" -> listOf(whiteStep(0L, dimming = 100, kelvin = 5000, label = "Focus: 100% daylight 5000K"))
        "sunrise" -> sunriseSteps()
        "party" -> partySteps()
        else -> null
    }

    /** One-line human description including values/duration, or "" if unknown. */
    fun describe(name: String): String = when (canonical(name)) {
        "movie" -> "Movie: 15% brightness, warm 2700K white."
        "night" -> "Night: 5% brightness, very warm 2200K white."
        "focus" -> "Focus: 100% brightness, daylight 5000K white."
        "sunrise" -> "Sunrise: fades from 5% / 2200K to 100% / 4000K over 10 minutes."
        "party" -> "Party: cycles 8 saturated colours every 2 seconds for 2 minutes, " +
            "then settles at 80% / 3000K warm white."
        else -> ""
    }

    private fun whiteStep(delayBeforeMs: Long, dimming: Int, kelvin: Int, label: String): SceneStep =
        SceneStep(
            delayBeforeMs = delayBeforeMs,
            attr = mapOf("Dimming" to dimming, "CCT" to kelvin, "OnOff" to 1),
            label = label,
        )

    private fun sunriseSteps(): List<SceneStep> {
        // 11 steps, first immediately then one per minute: 10 minutes end to end.
        // Brightness 5 -> 100, colour temperature 2200K -> 4000K, both monotonic.
        val dimming = listOf(5, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100)
        return dimming.mapIndexed { i, pct ->
            val kelvin = 2200 + i * 180 // 2200, 2380, ..., 4000
            whiteStep(
                delayBeforeMs = if (i == 0) 0L else 60_000L,
                dimming = pct,
                kelvin = kelvin,
                label = "Sunrise step ${i + 1}/${dimming.size}: $pct% / ${kelvin}K",
            )
        }
    }

    private fun partySteps(): List<SceneStep> {
        val colors = listOf(
            "red" to 0xFF0000,
            "orange" to 0xFF8000,
            "yellow" to 0xFFFF00,
            "green" to 0x00FF00,
            "cyan" to 0x00FFFF,
            "blue" to 0x0000FF,
            "purple" to 0x8000FF,
            "magenta" to 0xFF00FF,
        )
        // 60 colour steps every 2s (first immediately) = 118s, plus the final
        // warm-white step after another 2s = 2 minutes total, then it stops.
        val colorSteps = (0 until 60).map { i ->
            val (colorName, rgb) = colors[i % colors.size]
            SceneStep(
                delayBeforeMs = if (i == 0) 0L else 2_000L,
                attr = mapOf("RGBW" to AiDotProtocol.packRgbw(rgb), "OnOff" to 1),
                label = "Party: $colorName",
            )
        }
        return colorSteps + whiteStep(
            delayBeforeMs = 2_000L,
            dimming = 80,
            kelvin = 3000,
            label = "Party over: 80% warm 3000K",
        )
    }
}

/** A parsed light timer: turn lights [action] ("on" or "off") after [delayMs]. */
data class LightTimerRequest(val action: String, val delayMs: Long)

object LightTimerParser {
    private const val MIN_DELAY_MS = 60_000L // 1 minute
    private const val MAX_DELAY_MS = 12L * 60L * 60_000L // 12 hours

    // "off in 30", "on in 15m", "off in 1h", "off in 1h30m", "off in 1h 30m",
    // also "30 min" / "2 hours" style units. Bare number means minutes.
    private val TIMER_REGEX = Regex(
        """^(on|off)\s+in\s+(?:(\d+)\s*(?:h|hr|hrs|hour|hours)(?:\s*(\d+)\s*(?:m|min|mins|minute|minutes)?)?|(\d+)(?:\s*(?:m|min|mins|minute|minutes))?)$"""
    )

    /**
     * Parses e.g. "off in 30", "on in 15", "off in 30m", "on in 1h", "off in 1h30m".
     * Bare number = minutes. Valid range 1 minute..12 hours inclusive.
     * Returns null for anything else ("off", "status", "off in 0", huge values, garbage).
     * Case-insensitive, trimmed.
     */
    fun parse(arg: String): LightTimerRequest? {
        val match = TIMER_REGEX.matchEntire(DictationText.structuredArg(arg)) ?: return null
        val action = match.groupValues[1]
        val hoursPart = match.groupValues[2]
        val minutesAfterHours = match.groupValues[3]
        val bareMinutes = match.groupValues[4]
        // Nothing legitimate needs more than 3 digits (720 minutes max); this
        // also keeps the multiplication below far from Long overflow.
        if (listOf(hoursPart, minutesAfterHours, bareMinutes).any { it.length > 6 }) return null
        val totalMinutes: Long = try {
            when {
                bareMinutes.isNotEmpty() -> bareMinutes.toLong()
                minutesAfterHours.isNotEmpty() -> hoursPart.toLong() * 60L + minutesAfterHours.toLong()
                else -> hoursPart.toLong() * 60L
            }
        } catch (e: NumberFormatException) {
            return null // absurdly long digit string
        }
        if (totalMinutes < 1L || totalMinutes > MAX_DELAY_MS / 60_000L) return null
        val delayMs = totalMinutes * 60_000L
        if (delayMs < MIN_DELAY_MS || delayMs > MAX_DELAY_MS) return null
        return LightTimerRequest(action = action, delayMs = delayMs)
    }

    /** True for "timer cancel", "timer off", "cancel timer". Case-insensitive, trimmed. */
    fun isCancel(arg: String): Boolean =
        DictationText.structuredArg(arg) in
            setOf("timer cancel", "timer off", "cancel timer")

    /** "30 min", "1 h", "1 h 30 min". Sub-minute delays are shown in seconds. */
    fun formatDelay(delayMs: Long): String {
        if (delayMs < MIN_DELAY_MS) {
            val seconds = (maxOf(delayMs, 0L) + 500L) / 1_000L
            return "$seconds sec"
        }
        val totalMinutes = (delayMs + 30_000L) / 60_000L // nearest minute
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours == 0L -> "$minutes min"
            minutes == 0L -> "$hours h"
            else -> "$hours h $minutes min"
        }
    }
}


/** A parsed absolute-time timer: lights [action] at [deadlineMs]. */
data class AbsoluteLightTimer(
    val action: String,
    val deadlineMs: Long,
    val tomorrow: Boolean
) {
    fun toRequest(nowMs: Long): LightTimerRequest =
        LightTimerRequest(action, deadlineMs - nowMs)
}

/**
 * Absolute-time scheduling (v1.7): "on at 1:00 pm", "off at 10:30pm",
 * dictated "on at 1 pm" / "on at one" / "off at half past ten".
 * A time already passed today rolls to tomorrow (flagged so the
 * reply can say so). No am/pm with hour 1-12 means the next
 * occurrence of that clock time (the reply confirms the exact
 * date/time, and 'lights timer cancel' undoes it). Hour 0 or 13-23
 * is read as 24-hour. Pure: now + time zone are parameters.
 */
object LightClockParser {
    private val HEAD = Regex("""^(on|off)\s+at\s+(.+)$""")
    private val DIGITS = Regex(
        """^(\d{1,2})(?::(\d{2}))?\s*(am|pm|a m|p m)?$""")
    private val WORD_HOURS = mapOf(
        "twelve" to 12, "one" to 1, "two" to 2, "three" to 3, "four" to 4,
        "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
        "ten" to 10, "eleven" to 11
    )
    private val WORD_MINUTES = mapOf(
        "o'clock" to 0, "oclock" to 0, "fifteen" to 15, "thirty" to 30,
        "forty five" to 45, "forty-five" to 45
    )

    /** True if arg looks like an absolute timer attempt ("on at ..."). */
    fun looksLike(arg: String): Boolean =
        HEAD.matches(DictationText.structuredArg(arg))

    fun parse(
        arg: String,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): AbsoluteLightTimer? {
        val a = DictationText.structuredArg(arg)
        val match = HEAD.matchEntire(a) ?: return null
        val action = match.groupValues[1]
        var rest = match.groupValues[2].trim()

        // "half past ten" / "quarter past one" / "quarter to eleven"
        var forcedMinute: Int? = null
        var hourAdjust = 0
        when {
            rest.startsWith("half past ") -> {
                forcedMinute = 30; rest = rest.removePrefix("half past ").trim()
            }
            rest.startsWith("quarter past ") -> {
                forcedMinute = 15; rest = rest.removePrefix("quarter past ").trim()
            }
            rest.startsWith("quarter to ") -> {
                forcedMinute = 45; hourAdjust = -1
                rest = rest.removePrefix("quarter to ").trim()
            }
        }

        val hour12: Int
        val minute: Int
        val meridiem: String?
        when {
            rest == "noon" -> { hour12 = 12; minute = 0; meridiem = "pm" }
            rest == "midnight" -> { hour12 = 12; minute = 0; meridiem = "am" }
            DIGITS.matches(rest) -> {
                val m = DIGITS.matchEntire(rest)!!
                hour12 = m.groupValues[1].toInt()
                minute = forcedMinute ?: m.groupValues[2].ifEmpty { "0" }.toInt()
                meridiem = m.groupValues[3].replace(" ", "").ifEmpty { null }
            }
            else -> {
                // Word hour, optional word minutes / meridiem:
                // "one", "one thirty", "ten pm", "one o'clock"
                var r = rest
                var mer: String? = null
                for (suffix in listOf(" pm", " am", " p m", " a m")) {
                    if (r.endsWith(suffix)) {
                        mer = suffix.trim().replace(" ", "")
                        r = r.removeSuffix(suffix).trim()
                        break
                    }
                }
                val hourWord = WORD_HOURS.keys.firstOrNull {
                    r == it || r.startsWith("$it ")
                } ?: return null
                hour12 = WORD_HOURS.getValue(hourWord)
                val tail = r.removePrefix(hourWord).trim()
                minute = forcedMinute ?: when {
                    tail.isEmpty() -> 0
                    WORD_MINUTES.containsKey(tail) -> WORD_MINUTES.getValue(tail)
                    tail.toIntOrNull() != null -> tail.toInt()
                    else -> return null
                }
                meridiem = mer
            }
        }
        if (minute !in 0..59) return null

        // Candidate 24h hours for this clock time.
        val candidateHours: List<Int> = when {
            meridiem == "am" -> {
                if (hour12 !in 1..12) return null
                listOf(hour12 % 12)
            }
            meridiem == "pm" -> {
                if (hour12 !in 1..12) return null
                listOf(hour12 % 12 + 12)
            }
            hour12 in 1..12 -> listOf(hour12 % 12, hour12 % 12 + 12)
            hour12 in 0..23 -> listOf(hour12)
            else -> return null
        }

        // Earliest candidate strictly in the future; passed times
        // roll to tomorrow.
        var best: Long? = null
        var bestTomorrow = false
        for (hour24raw in candidateHours) {
            val hour24 = ((hour24raw + hourAdjust) % 24 + 24) % 24
            for (dayOffset in 0..1) {
                val cal = Calendar.getInstance(timeZone)
                cal.timeInMillis = nowMs
                cal.add(Calendar.DAY_OF_YEAR, dayOffset)
                cal.set(Calendar.HOUR_OF_DAY, hour24)
                cal.set(Calendar.MINUTE, minute)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                val t = cal.timeInMillis
                if (t > nowMs && (best == null || t < best)) {
                    best = t
                    bestTomorrow = dayOffset == 1
                }
            }
        }
        val deadline = best ?: return null
        return AbsoluteLightTimer(action, deadline, bestTomorrow)
    }

    /** "today at 1:00 PM" / "tomorrow (Tue Dec 15) at 1:00 PM". */
    fun formatDeadline(
        deadlineMs: Long,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val time = SimpleDateFormat("h:mm a", Locale.US)
            .apply { this.timeZone = timeZone }
            .format(Date(deadlineMs))
        val today = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val target = Calendar.getInstance(timeZone).apply { timeInMillis = deadlineMs }
        val sameDay = today.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
            today.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) "today at $time"
        else {
            val day = SimpleDateFormat("EEE MMM d", Locale.US)
                .apply { this.timeZone = timeZone }
                .format(Date(deadlineMs))
            "tomorrow ($day) at $time"
        }
    }

    const val USAGE = "⏰ Say it like: lights on at 1:00 pm, " +
        "lights off at 10:30pm, or lights on at one. " +
        "(Relative timers still work: lights off in 30.)"
}

/**
 * Runs [SceneStep]s on a daemon thread: sleep each step's delay (interruptibly, in
 * slices of at most 250ms while checking the run generation), then apply its attr map.
 *
 * [start] cancels any previous run; a superseded or cancelled run never applies
 * further steps and never invokes its onDone callback. [onDone] is invoked only if
 * a run completes uncancelled. If [apply] throws, the run aborts without onDone.
 */
class SceneRunner {
    private val generation = AtomicLong(0L)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var runningGeneration: Long = -1L

    @Synchronized
    fun start(steps: List<SceneStep>, apply: (Map<String, Any?>) -> Unit, onDone: (() -> Unit)? = null) {
        val gen = generation.incrementAndGet()
        worker?.interrupt()
        runningGeneration = gen
        val thread = Thread({ runSteps(gen, steps, apply, onDone) }, "cybermanwatch-scene")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    @Synchronized
    fun cancel() {
        generation.incrementAndGet()
        runningGeneration = -1L
        worker?.interrupt()
        worker = null
    }

    @Synchronized
    fun isRunning(): Boolean = runningGeneration == generation.get() && worker?.isAlive == true

    private fun runSteps(
        gen: Long,
        steps: List<SceneStep>,
        apply: (Map<String, Any?>) -> Unit,
        onDone: (() -> Unit)?,
    ) {
        var completed = true
        try {
            for (step in steps) {
                if (!sleepInterruptibly(gen, step.delayBeforeMs)) {
                    completed = false
                    break
                }
                if (gen != generation.get()) {
                    completed = false
                    break
                }
                apply(step.attr)
            }
        } catch (e: InterruptedException) {
            completed = false
        } catch (e: Exception) {
            // Applying a step failed (e.g. bulbs unreachable): abort the run
            // rather than marching on or claiming completion.
            completed = false
        } finally {
            synchronized(this) {
                if (runningGeneration == gen) runningGeneration = -1L
                if (worker === Thread.currentThread()) worker = null
            }
        }
        if (completed && gen == generation.get()) {
            try {
                onDone?.invoke()
            } catch (e: Exception) {
                // A failing completion callback must not kill anything else.
            }
        }
    }

    /** Sleeps [delayMs] in <=250ms slices; returns false if cancelled/superseded/interrupted. */
    private fun sleepInterruptibly(gen: Long, delayMs: Long): Boolean {
        if (delayMs <= 0L) return gen == generation.get() && !Thread.currentThread().isInterrupted
        val deadlineMs = System.currentTimeMillis() + delayMs
        while (true) {
            if (gen != generation.get() || Thread.currentThread().isInterrupted) return false
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) return true
            try {
                Thread.sleep(minOf(250L, remainingMs))
            } catch (e: InterruptedException) {
                return false
            }
        }
    }
}
