package com.joseph.cybermanwatch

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
