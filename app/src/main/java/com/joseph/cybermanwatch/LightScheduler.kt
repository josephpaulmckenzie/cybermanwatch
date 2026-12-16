package com.joseph.cybermanwatch

import android.content.Context
import kotlin.concurrent.thread

/**
 * Scenes (sunrise fade / party cycle) and the one pending lights timer.
 *
 * Scene runs are in-memory only: any other lights command cancels the
 * running scene, and a bridge restart stops it (documented behavior).
 * The timer deadline is persisted in Prefs, so it survives a bridge
 * restart: on start it is re-armed, or fired immediately if the
 * deadline passed while the bridge was off.
 */
object LightScheduler {

    private val runner = SceneRunner()
    @Volatile private var sceneName: String? = null
    @Volatile private var timerThread: Thread? = null
    @Volatile private var timerGeneration = 0

    fun sceneRunning(): String? = if (runner.isRunning()) sceneName else null

    /** Starts a scene; each step applies its attr map to the bulbs. */
    fun startScene(context: Context, name: String, steps: List<SceneStep>) {
        val appContext = context.applicationContext
        sceneName = name
        runner.start(
            steps,
            apply = { attr -> AiDotController(appContext).executeAttr(attr) },
            onDone = {
                sceneName = null
                notify(appContext, "💡 Scene '$name' finished.")
            }
        )
    }

    /** Any manual lights command cancels a running scene. */
    fun cancelScene() {
        runner.cancel()
        sceneName = null
    }

    /**
     * Schedules the single pending timer, replacing any existing one.
     * Returns true if an earlier timer was replaced.
     */
    @Synchronized
    fun scheduleTimer(context: Context, request: LightTimerRequest): Boolean {
        val prefs = Prefs(context)
        val replaced = prefs.lightsTimerDeadlineMs > System.currentTimeMillis()
        val deadline = System.currentTimeMillis() + request.delayMs
        prefs.lightsTimerAction = request.action
        prefs.lightsTimerDeadlineMs = deadline
        armTimer(context.applicationContext, request.action, deadline)
        return replaced
    }

    /** Cancels the pending timer. Returns true if one was pending. */
    @Synchronized
    fun cancelTimer(context: Context): Boolean {
        val prefs = Prefs(context)
        val wasPending = prefs.lightsTimerDeadlineMs > System.currentTimeMillis()
        prefs.lightsTimerDeadlineMs = 0L
        prefs.lightsTimerAction = ""
        timerGeneration++
        timerThread?.interrupt()
        timerThread = null
        return wasPending
    }

    /** Human line for `lights status`, or null if no timer pending. */
    fun timerStatus(context: Context): String? {
        val prefs = Prefs(context)
        val deadline = prefs.lightsTimerDeadlineMs
        val remaining = deadline - System.currentTimeMillis()
        if (deadline <= 0L || remaining <= 0L || prefs.lightsTimerAction.isBlank())
            return null
        return "⏰ Timer: lights ${prefs.lightsTimerAction} " +
            LightClockParser.formatDeadline(deadline, System.currentTimeMillis()) +
            " (in " + LightTimerParser.formatDelay(remaining) + ")"
    }

    /**
     * Called when the bridge starts: re-arm a persisted timer, firing
     * immediately if its deadline passed while the bridge was off.
     */
    @Synchronized
    fun rearmOnBridgeStart(context: Context) {
        val prefs = Prefs(context)
        val deadline = prefs.lightsTimerDeadlineMs
        val action = prefs.lightsTimerAction
        if (deadline <= 0L || action.isBlank()) return
        armTimer(context.applicationContext, action, deadline)
    }

    private fun armTimer(appContext: Context, action: String, deadlineMs: Long) {
        val gen = ++timerGeneration
        timerThread?.interrupt()
        timerThread = thread(name = "lights-timer", isDaemon = true) {
            try {
                var remaining = deadlineMs - System.currentTimeMillis()
                while (remaining > 0) {
                    Thread.sleep(minOf(remaining, 30_000L))
                    if (gen != timerGeneration) return@thread
                    remaining = deadlineMs - System.currentTimeMillis()
                }
                if (gen != timerGeneration) return@thread
                // Clear first so a crash can't refire it on restart.
                val prefs = Prefs(appContext)
                if (prefs.lightsTimerDeadlineMs == deadlineMs) {
                    prefs.lightsTimerDeadlineMs = 0L
                    prefs.lightsTimerAction = ""
                }
                cancelScene()
                val result = AiDotController(appContext).execute(action)
                notify(appContext, "⏰ Timer fired.\n$result")
            } catch (e: InterruptedException) {
                // Replaced/cancelled: the newer arm owns the timer now.
            } catch (e: Exception) {
                // Best effort; status command shows the real state.
            }
        }
    }

    private fun notify(context: Context, text: String) {
        try {
            val prefs = Prefs(context)
            if (prefs.isConfigured()) {
                TelegramApi(prefs.botToken).sendMessage(prefs.chatId, text)
            }
        } catch (e: Exception) {
            // Notification is best-effort; the action itself already ran.
        }
    }
}
