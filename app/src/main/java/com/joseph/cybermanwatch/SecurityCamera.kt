package com.joseph.cybermanwatch

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Security camera (v2.0): the Moto G watches the room.
 *
 * Two modes sharing one Camera2 session:
 *  - ARMED (motion alerts): low-res YUV frames are sampled ~2x/sec,
 *    frame-differenced on a coarse luma grid; sustained motion past
 *    the sensitivity threshold (with a 60s alert cooldown) captures a
 *    JPEG snapshot, sends it to the paired Telegram chat (buzzes the
 *    watch) and best-effort uploads it to CybermanServer /files/.
 *  - LIVE (Command Center preview): the latest frame is kept as NV21
 *    and JPEG-encoded on demand for /api/camera/frame polling.
 *    Live auto-stops after 60s without a frame poll, so a closed
 *    browser tab doesn't leave the camera running.
 *
 * Armed state is OFF by default and only ever turned on by an
 * explicit command (wrist, app button, or token-authenticated API).
 * It IS persisted: if the bridge restarts (app update, reboot +
 * bridge start) an armed camera re-arms itself — that's the point
 * of a security camera — and `camera status` / the app card always
 * show the true state. Disarming clears the persisted flag.
 * No audio is ever captured. Android shows the camera indicator
 * dot the whole time the session runs; battery/heat cost is real,
 * so the phone wants to stay plugged in while armed.
 *
 * Pure logic (MotionLogic / MotionGate / CameraCommandParse /
 * NotifyValidation) is unit-tested; the Android glue is below.
 */

enum class Sensitivity(val pixelDelta: Int, val changedFraction: Double) {
    LOW(40, 0.06),
    MEDIUM(28, 0.025),
    HIGH(18, 0.01);

    companion object {
        /** Lenient parse for persisted prefs: unknown -> MEDIUM. */
        fun parse(name: String?): Sensitivity =
            parseStrict(name) ?: MEDIUM

        /** Strict parse for API input (v2.1.7): unknown/missing ->
         *  null so the endpoint can 400 instead of silently
         *  defaulting to medium. */
        fun parseStrict(name: String?): Sensitivity? =
            values().firstOrNull {
                it.name.equals(name?.trim(), ignoreCase = true)
            }
    }
}

/**
 * Capture mode per camera (v2.1.8). Wire values are shared with
 * Command Center: "photo" | "photo_video" | "video"; labels
 * Photo | Photo+Video | Video. Default photo_video. Video-only
 * still takes a snapshot for the Telegram/watch thumbnail buzz,
 * but saves/uploads no photo — only the clip (+ local -thumb.jpg).
 */
enum class CaptureMode(val wire: String, val label: String) {
    PHOTO("photo", "Photo"),
    PHOTO_VIDEO("photo_video", "Photo+Video"),
    VIDEO("video", "Video");

    val includesVideo: Boolean get() = this != PHOTO
    val includesPhoto: Boolean get() = this != VIDEO

    companion object {
        val DEFAULT = PHOTO_VIDEO
        val OPTIONS: List<CaptureMode> = listOf(PHOTO, PHOTO_VIDEO, VIDEO)

        /** Lenient parse for persisted prefs: unknown -> default. */
        fun parse(wire: String?): CaptureMode =
            parseStrict(wire) ?: DEFAULT

        /** Strict parse for API input: unknown/missing -> null (400). */
        fun parseStrict(wire: String?): CaptureMode? =
            values().firstOrNull {
                it.wire.equals(wire?.trim(), ignoreCase = true)
            }

        fun normalize(wire: String?): String? = parseStrict(wire)?.wire
        fun labelFor(wire: String?): String? = parseStrict(wire)?.label
        fun selected(current: String?, option: String): Boolean {
            val cur = normalize(current) ?: return false
            return cur == normalize(option)
        }
    }
}

/** Pure video-size choice: largest supported size at or under
 *  640x480, preferring the motion frame's aspect ratio. */
object VideoSizeChoice {
    fun choose(sizes: List<Pair<Int, Int>>,
               frameW: Int, frameH: Int): Pair<Int, Int>? {
        val usable = sizes.filter {
            it.first in 176..640 && it.second in 144..480 &&
                it.first % 2 == 0 && it.second % 2 == 0
        }
        if (usable.isEmpty()) return null
        val frameAspect = if (frameH > 0) frameW.toDouble() / frameH
            else 4.0 / 3.0
        return usable.sortedWith(
            compareBy<Pair<Int, Int>> {
                kotlin.math.abs(it.first.toDouble() / it.second - frameAspect)
            }.thenByDescending { it.first.toLong() * it.second }
        ).first()
    }

    /** Recorder fps from AE target ranges: 30 if supported, else
     *  24, else the best available upper bound (15..30). */
    fun chooseFps(ranges: List<Pair<Int, Int>>): Int {
        if (ranges.any { 30 in it.first..it.second }) return 30
        if (ranges.any { 24 in it.first..it.second }) return 24
        val best = ranges.maxOfOrNull { it.second } ?: return 30
        return best.coerceIn(15, 30)
    }

    /** Orientation hint for the recorder from sensor orientation and
     *  facing (front cameras mirror). Pure. */
    fun orientationHint(sensorOrientation: Int, front: Boolean): Int {
        val base = ((sensorOrientation % 360) + 360) % 360
        return if (front) (360 - base) % 360 else base
    }
}

object MotionLogic {
    const val GRID_W = 32
    const val GRID_H = 24

    /**
     * Downsamples a luma plane to a [GRID_W]x[GRID_H] grid of mean
     * brightness (0..255). [luma] is the raw plane bytes; rows may be
     * padded to [rowStride]. Pure — synthetic frames in tests.
     */
    fun gridFromLuma(
        luma: ByteArray, width: Int, height: Int, rowStride: Int,
        gridW: Int = GRID_W, gridH: Int = GRID_H
    ): IntArray {
        val grid = IntArray(gridW * gridH)
        if (width <= 0 || height <= 0) return grid
        for (gy in 0 until gridH) {
            val y0 = gy * height / gridH
            val y1 = maxOf(y0 + 1, (gy + 1) * height / gridH)
            for (gx in 0 until gridW) {
                val x0 = gx * width / gridW
                val x1 = maxOf(x0 + 1, (gx + 1) * width / gridW)
                var sum = 0L
                var count = 0
                var y = y0
                while (y < y1 && y < height) {
                    val rowOff = y * rowStride
                    var x = x0
                    while (x < x1 && x < width) {
                        val idx = rowOff + x
                        if (idx in luma.indices) {
                            sum += luma[idx].toInt() and 0xFF
                            count++
                        }
                        x += 2 // sample every other pixel: plenty for a grid
                    }
                    y += 2
                }
                grid[gy * gridW + gx] =
                    if (count == 0) 0 else (sum / count).toInt()
            }
        }
        return grid
    }

    /**
     * Fraction of grid cells that changed by more than [pixelDelta],
     * after removing the mean brightness shift — so the room lights
     * switching on/off (every cell shifts together) doesn't read as
     * motion, but something moving through the frame does.
     */
    fun changedFraction(prev: IntArray, cur: IntArray, pixelDelta: Int): Double {
        val n = minOf(prev.size, cur.size)
        if (n == 0) return 0.0
        var meanShift = 0.0
        for (i in 0 until n) meanShift += (cur[i] - prev[i]).toDouble()
        meanShift /= n
        var changed = 0
        for (i in 0 until n) {
            val delta = (cur[i] - prev[i]) - meanShift
            if (kotlin.math.abs(delta) > pixelDelta) changed++
        }
        return changed.toDouble() / n
    }

    fun isMotion(prev: IntArray, cur: IntArray, sensitivity: Sensitivity): Boolean =
        changedFraction(prev, cur, sensitivity.pixelDelta) >=
            sensitivity.changedFraction
}

/**
 * Alert gate: motion must show in [consecutiveNeeded] samples in a
 * row (kills single-frame noise / auto-exposure flicker), and alerts
 * are at most one per [cooldownMs] so a person standing in frame
 * doesn't spam the watch.
 */
class MotionGate(
    private val cooldownMs: Long = 60_000,
    private val consecutiveNeeded: Int = 2
) {
    private var consecutive = 0
    private var lastAlertMs = Long.MIN_VALUE / 2

    /** Returns true exactly when an alert should fire now. */
    @Synchronized
    fun feed(motion: Boolean, nowMs: Long): Boolean {
        if (!motion) {
            consecutive = 0
            return false
        }
        consecutive++
        if (consecutive < consecutiveNeeded) return false
        if (nowMs - lastAlertMs < cooldownMs) {
            // Blocked by cooldown: require a fresh consecutive pair
            // after it expires rather than alerting on stale motion.
            consecutive = 0
            return false
        }
        lastAlertMs = nowMs
        consecutive = 0
        return true
    }

    @Synchronized
    fun reset() {
        consecutive = 0
    }
}

/** Wrist command parsing: "camera arm front", "security off", ... */
object CameraCommandParse {
    sealed class Parsed {
        data class Arm(val front: Boolean) : Parsed()
        object Disarm : Parsed()
        object Status : Parsed()
        object Help : Parsed()
        data class Invalid(val message: String) : Parsed()
    }

    const val USAGE = "📹 Usage:\n" +
        "camera arm — motion alerts, back camera\n" +
        "camera arm front — motion alerts, front camera\n" +
        "camera off — disarm\n" +
        "camera status — is it armed? last motion?"

    fun parse(arg: String): Parsed {
        val tokens = DictationText.structuredArg(arg)
            .split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return Parsed.Status
        val front = tokens.any { it in setOf("front", "selfie", "face") }
        return when (tokens[0]) {
            "arm", "on", "start", "watch" -> Parsed.Arm(front)
            "off", "disarm", "stop", "end" -> Parsed.Disarm
            "status", "check" -> Parsed.Status
            "help" -> Parsed.Help
            // "camera front" alone is a photo (handled by the parser
            // routing); reaching here with a facing word means arm.
            "front", "selfie", "face" -> Parsed.Arm(true)
            "rear", "back" -> Parsed.Arm(false)
            else -> Parsed.Invalid(USAGE)
        }
    }

    /** True when a `camera ...` argument is a security command rather
     *  than a one-shot photo ("camera", "camera front" stay photos). */
    fun isSecurityArg(arg: String): Boolean {
        val first = DictationText.structuredArg(arg)
            .split(' ').firstOrNull { it.isNotEmpty() } ?: return false
        return first in setOf(
            "arm", "off", "disarm", "status", "check", "stop", "help", "on"
        )
    }
}

/** Validation for POST /api/notify (Mac camera alert -> watch buzz). */
object NotifyValidation {
    const val MAX_TEXT_CHARS = 1000
    const val MAX_PHOTO_BASE64_CHARS = 4_000_000 // ~3 MB JPEG

    fun error(body: Map<String, Any?>): String? {
        val text = body["text"].asStr()?.trim()
        val photo = body["photoBase64"].asStr()?.trim()
        if (text.isNullOrEmpty() && photo.isNullOrEmpty()) {
            return "missing 'text' and/or 'photoBase64'"
        }
        if (text != null && text.length > MAX_TEXT_CHARS) {
            return "text too long (max $MAX_TEXT_CHARS chars)"
        }
        if (photo != null && photo.length > MAX_PHOTO_BASE64_CHARS) {
            return "photoBase64 too large (max ~3 MB JPEG)"
        }
        return null
    }
}

/** Caps /api/notify so a stuck caller can't buzz-spam the watch. */
class NotifyLimiter(
    private val maxPerWindow: Int = 6,
    private val windowMs: Long = 60_000
) {
    private val hits = ArrayDeque<Long>()

    @Synchronized
    fun allow(nowMs: Long): Boolean {
        while (hits.isNotEmpty() && nowMs - hits.first() > windowMs) {
            hits.removeFirst()
        }
        if (hits.size >= maxPerWindow) return false
        hits.addLast(nowMs)
        return true
    }
}

/** Pure retry/staleness policy for camera recovery (v2.0.2). */
object CameraRecovery {
    val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 15_000)
    const val FRAME_STALE_MS = 5_000L

    fun delayForAttempt(attempt: Int): Long =
        RETRY_DELAYS_MS[minOf(maxOf(attempt, 0), RETRY_DELAYS_MS.size - 1)]

    /** True when a wanted session produced no frame recently. */
    fun frameStale(sessionStartedAtMs: Long, lastFrameAtMs: Long,
                   nowMs: Long): Boolean {
        val ref = maxOf(sessionStartedAtMs, lastFrameAtMs)
        return ref > 0 && nowMs - ref > FRAME_STALE_MS
    }
}

/** v2.0.3: armed facing and live-view facing are separate. Live view
 * borrows the single camera session; if it views the other camera
 * while armed, motion is honestly paused (not silently re-aimed)
 * and the armed facing resumes when live view stops. */
object LiveFacingPolicy {
    fun sessionFront(armed: Boolean, armedFront: Boolean,
                     live: Boolean, liveFront: Boolean): Boolean =
        if (live) liveFront else armedFront
    fun motionPaused(armed: Boolean, armedFront: Boolean,
                     live: Boolean, liveFront: Boolean): Boolean =
        armed && live && liveFront != armedFront
    /** Parse API facing: "front"/"rear"/"back", null if absent/bad. */
    fun parseFacing(v: String?): Boolean? = when (v?.trim()?.lowercase()) {
        "front", "selfie" -> true
        "rear", "back" -> false
        else -> null
    }
}

data class SecurityCameraStatus(
    val armed: Boolean,
    val live: Boolean,
    val front: Boolean,
    val sensitivity: Sensitivity,
    val sessionRunning: Boolean,
    val lastMotionAtMs: Long,
    val alertCount: Int,
    val lastError: String?,
    val lastAlertNote: String?,
    val arming: Boolean = false,
    val lastFrameAtMs: Long = 0,
    val armedFront: Boolean = front,
    val liveFront: Boolean = front,
    val captureMode: CaptureMode = CaptureMode.DEFAULT,
    val recording: Boolean = false,
    val lastVideoNote: String? = null
) {
    val motionPaused: Boolean get() =
        LiveFacingPolicy.motionPaused(armed, armedFront, live, liveFront)
    fun facingLabel(f: Boolean) = if (f) "front" else "rear"

    /** Concise one-liner for the dashboard card; [format] is the
     *  full detail behind the Details toggle. */
    fun shortLabel(): String {
        val base = when {
            armed && sessionRunning && motionPaused ->
                "Phone: ARMED ${facingLabel(armedFront)} · motion paused"
            armed && sessionRunning ->
                "Phone: ARMED ${facingLabel(armedFront)}" +
                    if (live) " + live ${facingLabel(liveFront)}" else ""
            armed -> "Phone: arming…"
            live && sessionRunning -> "Phone: live ${facingLabel(liveFront)}"
            live -> "Phone: live starting…"
            else -> "Phone: off"
        }
        // Capture mode lives in format() (Details); the one-liner
        // only grows for the transient recording state.
        return if (recording) "$base · ● recording" else base
    }

    fun format(nowMs: Long = System.currentTimeMillis()): String = buildString {
        append("📹 Security camera: ")
        append(
            when {
                armed && sessionRunning && !motionPaused ->
                    "ARMED (${facingLabel(armedFront)} camera, " +
                        "${sensitivity.name.lowercase()} sensitivity)"
                armed && motionPaused ->
                    "ARMED (${facingLabel(armedFront)} camera) — motion " +
                        "paused while live view uses the " +
                        "${facingLabel(liveFront)} camera"
                armed -> "ARMING… (${facingLabel(armedFront)} " +
                    "camera, retrying — not watching yet)"
                live && sessionRunning ->
                    "live view only (${facingLabel(liveFront)} camera, not armed)"
                live -> "live view starting… (${facingLabel(liveFront)} camera, retrying)"
                else -> "off"
            }
        )
        if (live && armed) append(" + live view (${facingLabel(liveFront)})")
        if (motionPaused) append(
            "\nStop live view and motion watching resumes on the " +
                "${facingLabel(armedFront)} camera.")
        append("\nCapture: ").append(captureMode.label)
        if (captureMode == CaptureMode.VIDEO) append(
            " (watch gets a thumbnail buzz; no photo is saved)")
        if (recording) append("\n● Recording a clip now…")
        append("\nMotion alerts sent: ").append(alertCount)
        if (lastMotionAtMs > 0) {
            append("\nLast motion: ").append(timeLabel(lastMotionAtMs))
            val mins = (nowMs - lastMotionAtMs) / 60_000
            if (mins >= 1) append(" (${mins}m ago)")
        } else {
            append("\nLast motion: none yet")
        }
        lastAlertNote?.let { append("\n").append(it) }
        lastVideoNote?.let { append("\n").append(it) }
        lastError?.let { append("\n⚠️ ").append(it) }
        if (armed) append(
            "\nKeep the phone plugged in — camera + motion watch " +
                "drains battery and warms the phone. 'camera off' disarms."
        )
    }

    companion object {
        fun timeLabel(ms: Long): String =
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
    }
}

/**
 * The camera session itself. All public calls are thread-safe;
 * Camera2 work happens on a dedicated handler thread.
 *
 * v2.0.2 recovery: opening NEVER holds [lock] while awaiting
 * Camera2 callbacks (v2.0.0 deadlocked itself: onOpened needed the
 * lock ensureSessionLocked held across the latch await, so every
 * open timed out as "camera didn't open" while armed stayed true).
 * Failed opens retry with backoff (2s/5s/15s) via a watchdog that
 * also reopens a session whose frames stall; status only says
 * ARMED once frames are actually flowing.
 */
object SecurityCamera {
    private const val SAMPLE_INTERVAL_MS = 400L
    private const val LIVE_IDLE_STOP_MS = 60_000L
    private const val ALERT_COOLDOWN_MS = 60_000L
    /** Motion clip length (v2.1.8): ~12s, no audio, ever. */
    const val CLIP_MS = 12_000L
    /** A partial clip shorter than this is discarded, not kept. */
    const val MIN_CLIP_MS = 2_000L
    const val ALERTS_DIR = "camera-alerts"

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var beforeCamera: (() -> Unit)? = null

    @Volatile private var armed = false
    @Volatile private var live = false
    @Volatile private var front = false // desired session facing
    @Volatile private var armedFront = false
    @Volatile private var liveFront = false
    @Volatile private var sensitivity = Sensitivity.MEDIUM
    @Volatile private var captureMode = CaptureMode.DEFAULT
    @Volatile private var captureModeLoaded = false
    @Volatile private var recording = false
    @Volatile private var lastVideoNote: String? = null
    /** Session was configured WITH the recorder surface. */
    @Volatile private var sessionHasRecorder = false
    /** Recorder surface configure failed once: don't retry it until
     *  the mode/facing changes (motion/snapshot keep working). */
    @Volatile private var videoUnavailableNote: String? = null
    @Volatile private var sessionRunning = false
    @Volatile private var opening = false
    @Volatile private var lastMotionAtMs = 0L
    @Volatile private var alertCount = 0
    @Volatile private var lastError: String? = null
    @Volatile private var lastAlertNote: String? = null
    @Volatile private var sessionStartedAtMs = 0L
    @Volatile private var lastFrameAtMs = 0L

    private var generation = 0
    private var retryAttempt = 0
    private var nextRetryAtMs = 0L
    private var watchdog: Thread? = null

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var yuvReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var previewTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var sensorOrientation = 90
    private var frameWidth = 0
    private var frameHeight = 0

    // Recorder (v2.1.8): persistent input surface lives for the
    // session; a fresh MediaRecorder is prepared per clip onto it.
    private var recorderSurface: Surface? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoFps = 30
    private var activeRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordingStartedAtMs = 0L
    private var recordingStamp: String? = null
    private var clipStopThread: Thread? = null

    private var prevGrid: IntArray? = null
    private var lastSampleMs = 0L
    private val gate = MotionGate(ALERT_COOLDOWN_MS, consecutiveNeeded = 2)

    @Volatile private var latestNv21: ByteArray? = null
    @Volatile private var latestFrameAtMs = 0L
    @Volatile private var frameSeq = 0L
    private var cachedJpeg: ByteArray? = null
    private var cachedJpegSeq = -1L
    @Volatile private var lastLivePollMs = 0L

    private val stillLatch = AtomicReference<CountDownLatch?>(null)
    private val stillJpeg = AtomicReference<ByteArray?>(null)

    fun init(context: Context, beforeCameraHook: () -> Unit) {
        appContext = context.applicationContext
        beforeCamera = beforeCameraHook
        loadCaptureMode(context)
    }

    fun isSessionRunning(): Boolean = sessionRunning
    fun isArmed(): Boolean = armed
    fun isRecording(): Boolean = recording
    fun captureMode(): CaptureMode = captureMode

    private fun loadCaptureMode(context: Context) {
        if (captureModeLoaded) return
        captureMode = CaptureMode.parse(Prefs(context).cameraCaptureMode)
        captureModeLoaded = true
    }

    fun status(): SecurityCameraStatus = SecurityCameraStatus(
        armed, live, front, sensitivity, sessionRunning,
        lastMotionAtMs, alertCount, lastError, lastAlertNote,
        arming = (armed || live) && !sessionRunning,
        lastFrameAtMs = lastFrameAtMs,
        armedFront = armedFront, liveFront = liveFront,
        captureMode = captureMode,
        recording = recording,
        lastVideoNote = lastVideoNote
    )

    /**
     * Sets + persists the phone capture mode (dashboard, Settings,
     * phone API). If armed/live and the session's surface set must
     * change (photo <-> video modes), the session restarts; a clip
     * in progress is finalized/discarded first, never leaked.
     */
    fun setCaptureMode(context: Context, mode: CaptureMode) {
        appContext = context.applicationContext
        var restart = false
        synchronized(lock) {
            val surfaceSetChanges =
                captureMode.includesVideo != mode.includesVideo
            captureMode = mode
            captureModeLoaded = true
            Prefs(context).cameraCaptureMode = mode.wire
            // A fresh mode choice deserves a fresh video attempt.
            videoUnavailableNote = null
            if (surfaceSetChanges && (armed || live)) {
                stopRecordingLocked("capture mode changed")
                if (sessionRunning || opening) {
                    stopSessionLocked()
                    restart = true
                }
            }
        }
        if (restart) {
            thread(name = "seccam-mode-restart", isDaemon = true) {
                val err = ensureSession(context)
                if (err != null) scheduleRetry()
            }
        }
    }

    /** App-private dir holding phone motion photos/clips. */
    fun alertsDir(context: Context): File =
        File(context.filesDir, ALERTS_DIR).apply { mkdirs() }

    /** Phone-local alerts, newest first (dashboard + phone API). */
    fun localAlerts(context: Context): List<CameraAlert> {
        val dir = alertsDir(context)
        val files = dir.listFiles()?.filter { it.isFile }
            ?.map { Triple(it.name, it.lastModified(), it.length()) }
            ?: emptyList()
        val alerts = CameraAlertsLogic.localPhoneAlerts(files)
        // Fill clip durations from the files themselves (cheap,
        // header-only) so tiles/API can show ▶ 0:12.
        return alerts.map { a ->
            if (!a.isVideo || a.durationSec != null) a
            else a.copy(durationSec = probeDurationSec(File(dir, a.name)))
        }
    }

    /**
     * Deletes one phone-local alert's photo+video+thumbnail
     * files (v2.3.1). Null = invalid name (nothing touched);
     * see CameraAlertsLogic.deleteLocalAlertFiles.
     */
    fun deleteLocalAlert(context: Context,
                         name: String?): AlertDeleteResult? =
        CameraAlertsLogic.deleteLocalAlertFiles(
            alertsDir(context), name)

    private val durationCache =
        java.util.concurrent.ConcurrentHashMap<String, Double>()

    private fun probeDurationSec(file: File): Double? {
        val key = "${file.name}:${file.length()}:${file.lastModified()}"
        durationCache[key]?.let { return it }
        val probed = probeDurationSecUncached(file)
        if (probed != null) {
            if (durationCache.size > 128) durationCache.clear()
            durationCache[key] = probed
        }
        return probed
    }

    private fun probeDurationSecUncached(file: File): Double? = try {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(
                android.media.MediaMetadataRetriever
                    .METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 }?.div(1000.0)
        } finally {
            try { retriever.release() } catch (e: Exception) { }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Arms motion alerts. Error string or null. The first open is
     * attempted synchronously; on failure the watchdog keeps
     * retrying with backoff and status shows ARMING… until frames
     * flow. Persists the armed flag so a bridge restart re-arms.
     */
    fun arm(context: Context, frontCamera: Boolean, sens: Sensitivity? = null): String? {
        appContext = context.applicationContext
        loadCaptureMode(context)
        if (!CameraCapture.hasPermission(context)) {
            return "camera permission not granted yet — open CybermanWatch " +
                "on the phone, Step 3 — Permissions, Grant camera access"
        }
        if (!BridgeService.isRunning) {
            return "the bridge isn't running — start it in CybermanWatch " +
                "(Step 4) so alerts can reach your watch"
        }
        synchronized(lock) {
            if (sens != null) sensitivity = sens
            armedFront = frontCamera
            // Live view keeps the session; motion pauses if facings differ.
            val want = LiveFacingPolicy.sessionFront(
                true, armedFront, live, liveFront)
            val facingChanged = sessionRunning && front != want
            // Live-only session may lack the recorder surface the
            // armed capture mode needs (same facing only; a borrowed
            // other-facing live session fixes itself when live ends).
            val recorderMismatch = sessionRunning && front == want &&
                sessionHasRecorder != captureMode.includesVideo
            front = want
            armed = true
            gate.reset()
            prevGrid = null
            val prefs = Prefs(context)
            prefs.cameraArmed = true
            prefs.cameraFront = frontCamera
            prefs.cameraSensitivity = sensitivity.name
            if (facingChanged || recorderMismatch) stopSessionLocked()
        }
        val err = ensureSession(context)
        if (err != null) {
            scheduleRetry()
            return "$err — retrying automatically"
        }
        return null
    }

    fun disarm(context: Context): String? {
        synchronized(lock) {
            val wasArmed = armed
            armed = false
            // Finalize/discard any clip in progress; never leak it.
            stopRecordingLocked("disarmed")
            retryAttempt = 0
            nextRetryAtMs = 0
            gate.reset()
            prevGrid = null
            Prefs(context).cameraArmed = false
            if (!live) stopSessionLocked()
            return if (wasArmed) null else "wasn't armed"
        }
    }

    fun setSensitivity(context: Context, sens: Sensitivity) {
        synchronized(lock) {
            sensitivity = sens
            Prefs(context).cameraSensitivity = sens.name
            gate.reset()
            prevGrid = null
        }
    }

    /** Starts live view. A stale/dead session is force-restarted. */
    fun startLive(context: Context, frontCamera: Boolean): String? {
        appContext = context.applicationContext
        loadCaptureMode(context)
        if (!CameraCapture.hasPermission(context)) {
            return "camera permission not granted yet — open CybermanWatch " +
                "on the phone, Step 3 — Permissions, Grant camera access"
        }
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val stale = sessionRunning && CameraRecovery.frameStale(
                sessionStartedAtMs, lastFrameAtMs, now)
            val facingChanged = sessionRunning && front != frontCamera
            // Never persist live facing over the armed facing.
            liveFront = frontCamera
            front = frontCamera
            prevGrid = null
            gate.reset()
            live = true
            lastLivePollMs = now
            if (facingChanged || stale) {
                if (stale) android.util.Log.w("CybermanWatch",
                    "live view: session frames stale, restarting camera")
                stopSessionLocked()
            }
        }
        val err = ensureSession(context)
        if (err != null) {
            scheduleRetry()
            return "$err — retrying automatically"
        }
        return null
    }

    fun stopLive() {
        val reopen = synchronized(lock) { endLiveLocked() }
        if (reopen) reopenArmedSession()
    }

    /** Ends live view under [lock]. Returns true if the session must
     * reopen on the armed facing (live was borrowing the other camera). */
    private fun endLiveLocked(): Boolean {
        if (!live) return false
        live = false
        prevGrid = null
        gate.reset()
        if (!armed) {
            stopSessionLocked()
            return false
        }
        val want = armedFront
        val needsSwitch = front != want
        front = want
        if (needsSwitch) {
            stopRecordingLocked("live view ended")
            stopSessionLocked()
        }
        return needsSwitch
    }

    private fun reopenArmedSession() {
        val context = appContext ?: return
        thread(name = "seccam-reopen-armed", isDaemon = true) {
            val err = ensureSession(context)
            if (err != null) scheduleRetry()
        }
    }

    /** Bridge start: re-arm if Joseph left it armed. Async — never
     *  block onStartCommand; retries continue via the watchdog and
     *  the persisted flag is kept until Joseph disarms. */
    fun restoreOnBridgeStart(context: Context) {
        appContext = context.applicationContext
        val prefs = Prefs(context)
        sensitivity = Sensitivity.parse(prefs.cameraSensitivity)
        captureMode = CaptureMode.parse(prefs.cameraCaptureMode)
        captureModeLoaded = true
        if (!prefs.cameraArmed) return
        thread(name = "seccam-rearm", isDaemon = true) {
            val err = arm(context, prefs.cameraFront, sensitivity)
            if (err != null) {
                lastError = "couldn't re-arm after restart: $err"
                android.util.Log.w("CybermanWatch",
                    "security camera re-arm pending: $err")
            } else {
                android.util.Log.i("CybermanWatch", "security camera re-armed")
            }
        }
    }

    /** Bridge destroy: stop the camera; persisted armed flag stays. */
    fun onBridgeStop() {
        synchronized(lock) {
            live = false
            armed = false
            retryAttempt = 0
            nextRetryAtMs = 0
            stopSessionLocked()
        }
    }

    fun frameJpeg(): ByteArray? {
        if (!sessionRunning) return null
        lastLivePollMs = System.currentTimeMillis()
        synchronized(lock) {
            val seq = frameSeq
            if (cachedJpeg != null && cachedJpegSeq == seq) return cachedJpeg
            val nv21 = latestNv21 ?: return null
            val jpeg = encodeNv21(nv21, frameWidth, frameHeight) ?: return null
            cachedJpeg = jpeg
            cachedJpegSeq = seq
            return jpeg
        }
    }

    fun frameAtMs(): Long = latestFrameAtMs
    fun frameSeq(): Long = frameSeq

    fun snapshotJpeg(timeoutMs: Long = 6_000): ByteArray? {
        val dev: CameraDevice
        val sess: CameraCaptureSession
        val reader: ImageReader
        synchronized(lock) {
            if (!sessionRunning) return null
            dev = device ?: return null
            sess = session ?: return null
            reader = jpegReader ?: return null
        }
        val latch = CountDownLatch(1)
        stillJpeg.set(null)
        stillLatch.set(latch)
        return try {
            val request = dev.createCaptureRequest(
                CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.JPEG_QUALITY, 85.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            }.build()
            sess.capture(request, null, handler)
            if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) stillJpeg.get()
            else null
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch", "security snapshot failed", e)
            null
        } finally {
            stillLatch.compareAndSet(latch, null)
        }
    }

    // ------------------------------------------------------------ watchdog

    private fun scheduleRetry() {
        synchronized(lock) {
            nextRetryAtMs = System.currentTimeMillis() +
                CameraRecovery.delayForAttempt(retryAttempt)
            retryAttempt++
        }
        ensureWatchdog()
    }

    private fun ensureWatchdog() {
        synchronized(lock) {
            if (watchdog?.isAlive == true) return
            watchdog = thread(name = "seccam-watchdog", isDaemon = true) {
                watchdogLoop()
            }
        }
    }

    private fun watchdogLoop() {
        while (true) {
            try { Thread.sleep(1_000) } catch (e: InterruptedException) { }
            val now = System.currentTimeMillis()
            var action: String? = null
            synchronized(lock) {
                if (!armed && !live) {
                    watchdog = null
                    return
                }
                // Live idle expiry even if frames stalled. If armed,
                // hand the session back to the armed facing.
                if (live && now - lastLivePollMs > LIVE_IDLE_STOP_MS) {
                    val reopen = endLiveLocked()
                    if (!armed) {
                        watchdog = null
                        return
                    }
                    if (reopen) action = "retry"
                }
                if (opening) return@synchronized
                if (sessionRunning &&
                    CameraRecovery.frameStale(sessionStartedAtMs, lastFrameAtMs, now)
                ) {
                    action = "stale"
                } else if (!sessionRunning && now >= nextRetryAtMs) {
                    action = "retry"
                }
            }
            val context = appContext ?: continue
            when (action) {
                "stale" -> {
                    android.util.Log.w("CybermanWatch",
                        "security camera frames stalled, reopening")
                    synchronized(lock) { stopSessionLocked() }
                    val err = ensureSession(context)
                    if (err != null) scheduleRetry()
                }
                "retry" -> {
                    val err = ensureSession(context)
                    if (err != null) scheduleRetry()
                    else synchronized(lock) { retryAttempt = 0 }
                }
            }
        }
    }

    // ------------------------------------------------------------ session

    /**
     * Opens the session if not running. Error string or null.
     * [lock] is never held across Camera2 latch awaits — callbacks
     * run on the camera handler thread and must not need it.
     */
    private fun ensureSession(context: Context): String? {
        val gen: Int
        val wantFront: Boolean
        // Recorder surface only when armed in a video mode, and not
        // after a configure failure proved this phone can't do it
        // (until Joseph changes mode/facing: note cleared then).
        var wantRecorder: Boolean
        synchronized(lock) {
            if (sessionRunning) return null
            if (opening) return "camera is already opening"
            opening = true
            gen = ++generation
            wantFront = front
            wantRecorder = armed && captureMode.includesVideo &&
                videoUnavailableNote == null
        }
        fun fail(msg: String): String {
            synchronized(lock) {
                if (gen == generation) {
                    opening = false
                    lastError = msg
                }
            }
            android.util.Log.w("CybermanWatch", "security camera open failed: $msg")
            return msg
        }
        // Re-claim camera FGS type before every open (grant-after-start,
        // bridge restart): Android 14+ otherwise error 4s background opens.
        try { beforeCamera?.invoke() } catch (e: Exception) { }
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val wantFacing = if (wantFront) CameraCharacteristics.LENS_FACING_FRONT
            else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = try {
            cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == wantFacing
            } ?: cm.cameraIdList.firstOrNull()
        } catch (e: Exception) { null }
            ?: return fail("no camera found on this phone")

        val chars = cm.getCameraCharacteristics(cameraId)
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return fail("camera reports no stream sizes")
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)
            ?.sortedBy { it.width.toLong() * it.height }
            ?: return fail("camera reports no YUV sizes")
        val yuvSize = yuvSizes.firstOrNull {
            it.width >= 320 && it.width <= 640 && it.height <= 480
        } ?: yuvSizes.firstOrNull { it.width <= 640 } ?: yuvSizes.first()
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)
            ?.sortedByDescending { it.width.toLong() * it.height }
            ?: return fail("camera reports no JPEG sizes")
        val jpegSize = jpegSizes.firstOrNull {
            it.width <= 1280 && it.height <= 1280
        } ?: jpegSizes.last()

        val ht = HandlerThread("cyberman-seccam").apply { start() }
        val h = Handler(ht.looper)
        val yuv = ImageReader.newInstance(
            yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 3)
        yuv.setOnImageAvailableListener({ reader -> onFrame(reader) }, h)
        val jpeg = ImageReader.newInstance(
            jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        jpeg.setOnImageAvailableListener({ reader ->
            try {
                reader.acquireLatestImage()?.use { image ->
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    stillJpeg.set(bytes)
                }
            } catch (e: Exception) {
                android.util.Log.w("CybermanWatch", "still read failed", e)
            } finally {
                stillLatch.get()?.countDown()
            }
        }, h)
        val tex = SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) }
        val preview = Surface(tex)

        // Recorder surface (v2.1.8): persistent input surface, sized
        // from the camera's MediaRecorder output sizes (<=640x480).
        var recSurface: Surface? = null
        var recWidth = 0
        var recHeight = 0
        var recFps = 30
        if (wantRecorder) {
            val recSizes = try {
                map.getOutputSizes(MediaRecorder::class.java)
                    ?.map { it.width to it.height }
            } catch (e: Exception) { null }
            val chosen = recSizes?.let {
                VideoSizeChoice.choose(it, yuvSize.width, yuvSize.height)
            }
            if (chosen == null) {
                wantRecorder = false
                synchronized(lock) {
                    videoUnavailableNote =
                        "video unavailable on this phone: camera " +
                            "reports no usable video size (<=640x480)"
                    lastVideoNote = videoUnavailableNote
                }
            } else {
                recWidth = chosen.first
                recHeight = chosen.second
                recFps = VideoSizeChoice.chooseFps(
                    chars.get(
                        CameraCharacteristics
                            .CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        ?.map { it.lower to it.upper }
                        ?: emptyList())
                recSurface = try {
                    MediaCodec.createPersistentInputSurface()
                } catch (e: Exception) {
                    wantRecorder = false
                    synchronized(lock) {
                        videoUnavailableNote =
                            "video unavailable on this phone: " +
                                "couldn't create recorder surface " +
                                "(${e.javaClass.simpleName})"
                        lastVideoNote = videoUnavailableNote
                    }
                    null
                }
            }
        }

        fun cleanupLocals(dev: CameraDevice?, sess: CameraCaptureSession?) {
            try { sess?.close() } catch (e: Exception) { }
            try { dev?.close() } catch (e: Exception) { }
            try { yuv.close() } catch (e: Exception) { }
            try { jpeg.close() } catch (e: Exception) { }
            try { preview.release() } catch (e: Exception) { }
            try { tex.release() } catch (e: Exception) { }
            try { recSurface?.release() } catch (e: Exception) { }
            ht.quitSafely()
        }

        val failure = AtomicReference<String?>(null)
        val openedDevice = AtomicReference<CameraDevice?>(null)
        val opened = CountDownLatch(1)
        try {
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openedDevice.set(camera)
                    opened.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    failure.set("camera disconnected (code: disconnected)")
                    try { camera.close() } catch (e: Exception) { }
                    opened.countDown()
                    onSessionDied(gen, "camera disconnected")
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    failure.set(CameraErrors.message(error))
                    try { camera.close() } catch (e: Exception) { }
                    opened.countDown()
                    onSessionDied(gen, CameraErrors.message(error))
                }
            }, h)
        } catch (e: SecurityException) {
            cleanupLocals(null, null)
            return fail("camera permission was denied — grant it in " +
                "CybermanWatch Step 3 — Permissions")
        } catch (e: Exception) {
            cleanupLocals(null, null)
            return fail("couldn't open camera (${e.javaClass.simpleName}: ${e.message})")
        }
        if (!opened.await(5, TimeUnit.SECONDS)) {
            cleanupLocals(openedDevice.get(), null)
            return fail(failure.get() ?: "camera didn't open (timeout after 5s)")
        }
        val dev = openedDevice.get() ?: run {
            cleanupLocals(null, null)
            return fail(failure.get() ?: "camera didn't open")
        }

        fun configure(surfaces: List<Surface>):
                Pair<CameraCaptureSession?, String?> {
            val configuredSession =
                AtomicReference<CameraCaptureSession?>(null)
            val configureError = AtomicReference<String?>(null)
            val configured = CountDownLatch(1)
            try {
                @Suppress("DEPRECATION")
                dev.createCaptureSession(
                    surfaces,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            configuredSession.set(s)
                            configured.countDown()
                        }
                        override fun onConfigureFailed(
                            s: CameraCaptureSession) {
                            configureError.set(
                                "capture session configure failed")
                            configured.countDown()
                        }
                    }, h)
            } catch (e: Exception) {
                return null to ("couldn't create capture session " +
                    "(${e.javaClass.simpleName}: ${e.message})")
            }
            if (!configured.await(5, TimeUnit.SECONDS)) {
                return null to "camera session failed (timeout after 5s)"
            }
            val s = configuredSession.get()
            return s to if (s == null) {
                configureError.get() ?: "capture session configure failed"
            } else null
        }

        var sess: CameraCaptureSession?
        var configureErr: String?
        if (wantRecorder && recSurface != null) {
            val (s, err) = configure(
                listOf(preview, yuv.surface, jpeg.surface, recSurface))
            sess = s; configureErr = err
            if (sess == null) {
                // Fallback: this phone can't run preview+YUV+JPEG+
                // recorder together. Motion/live/snapshot must keep
                // working — retry the session without the recorder
                // and say so honestly instead of failing to arm.
                synchronized(lock) {
                    videoUnavailableNote =
                        "video unavailable on this phone: " +
                            (configureErr ?: "session configure failed") +
                            " with the recorder surface; motion " +
                            "photos still work"
                    lastVideoNote = videoUnavailableNote
                    lastError = videoUnavailableNote
                }
                android.util.Log.w("CybermanWatch",
                    "security camera: recorder session failed, " +
                        "falling back without video")
                try { recSurface.release() } catch (e: Exception) { }
                recSurface = null
                wantRecorder = false
                val (s2, err2) = configure(
                    listOf(preview, yuv.surface, jpeg.surface))
                sess = s2; configureErr = err2
            }
        } else {
            val (s, err) = configure(
                listOf(preview, yuv.surface, jpeg.surface))
            sess = s; configureErr = err
        }
        if (sess == null) {
            cleanupLocals(dev, null)
            return fail(failure.get() ?: configureErr
                ?: "camera session failed")
        }

        // Publish under lock only if still wanted/current.
        synchronized(lock) {
            if (gen != generation || (!armed && !live)) {
                opening = false
                cleanupLocals(dev, sess)
                return "camera start cancelled"
            }
            thread = ht
            handler = h
            device = dev
            session = sess
            yuvReader = yuv
            jpegReader = jpeg
            previewTexture = tex
            previewSurface = preview
            recorderSurface = recSurface
            videoWidth = recWidth
            videoHeight = recHeight
            videoFps = recFps
            sessionHasRecorder = recSurface != null
            sensorOrientation = orientation
            frameWidth = yuvSize.width
            frameHeight = yuvSize.height
            sessionStartedAtMs = System.currentTimeMillis()
            lastFrameAtMs = 0
            opening = false
        }
        return try {
            synchronized(lock) {
                if (gen == generation && session === sess) {
                    // Recorder target joins only while recording.
                    applyRepeatingRequestLocked(includeRecorder = false)
                    sessionRunning = true
                    prevGrid = null
                    gate.reset()
                    retryAttempt = 0
                }
            }
            ensureWatchdog()
            android.util.Log.i("CybermanWatch",
                "security camera session running " +
                    "(${if (wantFront) "front" else "back"}" +
                    if (sessionHasRecorder) ", video ${videoWidth}x$videoHeight" else "" +
                    ")")
            null
        } catch (e: Exception) {
            synchronized(lock) { if (gen == generation) stopSessionLocked() }
            fail("couldn't start camera preview " +
                "(${e.javaClass.simpleName}: ${e.message})")
        }
    }

    private fun onSessionDied(gen: Int, message: String) {
        var retry = false
        synchronized(lock) {
            if (gen != generation || opening) return
            if (!sessionRunning && device == null) return
            lastError = message
            sessionRunning = false
            cleanupLocked()
            retry = armed || live
        }
        if (retry) scheduleRetry()
    }

    /** Caller holds [lock]. */
    private fun stopSessionLocked() {
        sessionRunning = false
        opening = false
        generation++
        cleanupLocked()
    }

    /** Caller holds [lock]. */
    private fun cleanupLocked() {
        // Finalize/discard a clip before tearing the session down;
        // the recorder must never outlive its surface.
        stopRecordingLocked("camera session ended",
            resetRequest = false)
        try { session?.close() } catch (e: Exception) { }
        session = null
        try { device?.close() } catch (e: Exception) { }
        device = null
        try { yuvReader?.close() } catch (e: Exception) { }
        yuvReader = null
        try { jpegReader?.close() } catch (e: Exception) { }
        jpegReader = null
        try { previewSurface?.release() } catch (e: Exception) { }
        previewSurface = null
        try { previewTexture?.release() } catch (e: Exception) { }
        previewTexture = null
        try { recorderSurface?.release() } catch (e: Exception) { }
        recorderSurface = null
        sessionHasRecorder = false
        videoWidth = 0
        videoHeight = 0
        thread?.quitSafely()
        thread = null
        handler = null
        latestNv21 = null
        cachedJpeg = null
        cachedJpegSeq = -1
        prevGrid = null
    }

    // ------------------------------------------------------------ frames

    private fun onFrame(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage() ?: return
        } catch (e: Exception) {
            return
        }
        try {
            val now = System.currentTimeMillis()
            lastFrameAtMs = now
            if (lastError != null) lastError = null // frames flowing: healed
            if (live && now - lastLivePollMs > LIVE_IDLE_STOP_MS) {
                val reopen = synchronized(lock) { endLiveLocked() }
                if (reopen) reopenArmedSession()
                if (!armed) return
            }
            if (live) {
                latestNv21 = toNv21(image)
                latestFrameAtMs = now
                frameSeq++
            }
            if (!armed) return
            // Live view borrowing the other camera: motion paused.
            if (LiveFacingPolicy.motionPaused(armed, armedFront, live, liveFront)) return
            if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return
            lastSampleMs = now
            val plane = image.planes[0]
            val buf = plane.buffer
            val luma = ByteArray(buf.remaining())
            buf.get(luma)
            val grid = MotionLogic.gridFromLuma(
                luma, image.width, image.height, plane.rowStride)
            val prev = prevGrid
            prevGrid = grid
            if (prev == null) return
            val motion = MotionLogic.isMotion(prev, grid, sensitivity)
            if (gate.feed(motion, now)) {
                lastMotionAtMs = now
                alertCount++
                thread(name = "seccam-alert", isDaemon = true) { sendAlert(now) }
            }
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch", "security frame failed", e)
        } finally {
            try { image.close() } catch (e: Exception) { }
        }
    }

    // ------------------------------------------------------------ recording

    /**
     * Repeating preview request; the recorder surface is a target
     * only while a clip is recording, so idle armed frames don't
     * feed the encoder. Caller holds [lock].
     */
    private fun applyRepeatingRequestLocked(includeRecorder: Boolean) {
        val dev = device ?: return
        val sess = session ?: return
        val preview = previewSurface ?: return
        val yuv = yuvReader ?: return
        val request = dev.createCaptureRequest(
            if (includeRecorder) CameraDevice.TEMPLATE_RECORD
            else CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(preview)
            addTarget(yuv.surface)
            if (includeRecorder) recorderSurface?.let { addTarget(it) }
            set(CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON)
        }.build()
        sess.setRepeatingRequest(request, null, handler)
    }

    /**
     * Starts a ~12s no-audio clip for motion stamp [stamp]. Returns
     * an honest note fragment. All failures are contained: motion
     * photo/buzz already happened or proceed regardless.
     */
    private fun startRecording(stamp: String): String {
        val context = appContext ?: return "clip not recorded (no context)"
        synchronized(lock) {
            if (recording) return "already recording a clip"
            val surface = recorderSurface
            if (!sessionRunning || surface == null || !sessionHasRecorder) {
                val note = videoUnavailableNote
                    ?: "video unavailable on this phone: recorder " +
                        "surface isn't in the camera session"
                lastVideoNote = note
                return note
            }
            val file = File(alertsDir(context),
                "cyberman-motion-$stamp.mp4")
            var recorder: MediaRecorder? = null
            return try {
                @Suppress("DEPRECATION")
                recorder = MediaRecorder()
                recorder.apply {
                    // No audio source, ever: no mic permission needed
                    // and none is requested.
                    setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setOutputFile(file.absolutePath)
                    setVideoEncodingBitRate(1_500_000)
                    setVideoFrameRate(videoFps)
                    setVideoSize(videoWidth, videoHeight)
                    setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                    setOrientationHint(VideoSizeChoice.orientationHint(
                        sensorOrientation, front))
                    setInputSurface(surface)
                    prepare()
                }
                // Feed the recorder first, then start it, so the
                // first frames aren't lost to a black lead-in.
                applyRepeatingRequestLocked(includeRecorder = true)
                recorder.start()
                activeRecorder = recorder
                recordingFile = file
                recordingStamp = stamp
                recordingStartedAtMs = System.currentTimeMillis()
                recording = true
                lastVideoNote = "● Recording 12s clip " +
                    "cyberman-motion-$stamp.mp4…"
                clipStopThread = thread(
                    name = "seccam-clip-stop", isDaemon = true) {
                    try { Thread.sleep(CLIP_MS) }
                    catch (e: InterruptedException) { }
                    synchronized(lock) {
                        if (recording && recordingStamp == stamp) {
                            stopRecordingLocked("clip complete")
                        }
                    }
                }
                "recording a 12s clip"
            } catch (e: Exception) {
                try { recorder?.release() } catch (x: Exception) { }
                try { file.delete() } catch (x: Exception) { }
                try {
                    applyRepeatingRequestLocked(includeRecorder = false)
                } catch (x: Exception) { }
                val note = "video unavailable on this phone: " +
                    "recorder failed to start " +
                    "(${e.javaClass.simpleName}: ${e.message})"
                lastVideoNote = note
                lastError = note
                android.util.Log.w("CybermanWatch",
                    "security camera clip start failed", e)
                note
            }
        }
    }

    /**
     * Stops/finalizes the active clip. Caller holds [lock].
     * Partial clips >= ~2s are kept; shorter ones are discarded
     * with a note. Kept clips get retention + a best-effort
     * CybermanServer upload on a background thread (never blocks
     * the alert path or the caller).
     */
    private fun stopRecordingLocked(reason: String,
                                    resetRequest: Boolean = true) {
        val recorder = activeRecorder ?: run {
            recording = false
            return
        }
        val file = recordingFile
        val elapsed = System.currentTimeMillis() - recordingStartedAtMs
        activeRecorder = null
        recordingFile = null
        recordingStamp = null
        recording = false
        clipStopThread?.interrupt()
        clipStopThread = null
        var stopError: String? = null
        try {
            recorder.stop()
        } catch (e: Exception) {
            // stop() throws when no valid frames were recorded.
            stopError = "${e.javaClass.simpleName}: ${e.message}"
        }
        try { recorder.release() } catch (e: Exception) { }
        if (resetRequest && sessionRunning) {
            try {
                applyRepeatingRequestLocked(includeRecorder = false)
            } catch (e: Exception) {
                android.util.Log.w("CybermanWatch",
                    "security camera request reset failed", e)
            }
        }
        val keep = stopError == null && file != null &&
            file.exists() && file.length() > 0 && elapsed >= MIN_CLIP_MS
        if (!keep) {
            try { file?.delete() } catch (e: Exception) { }
            lastVideoNote = "Clip discarded ($reason" +
                (if (elapsed < MIN_CLIP_MS)
                    ", only ${elapsed / 1000}s recorded" else "") +
                (stopError?.let { "; recorder stop failed: $it" } ?: "") +
                ")"
            android.util.Log.w("CybermanWatch",
                "security camera clip discarded: $lastVideoNote")
            return
        }
        val kept = file!!
        val secs = (elapsed + 500) / 1000
        lastVideoNote = "Last clip: ${kept.name} (${secs}s, " +
            "${ServerFormat.humanSize(kept.length())}) saved on phone"
        android.util.Log.i("CybermanWatch",
            "security camera clip saved ${kept.name} " +
                "(${kept.length()} bytes, $reason)")
        val context = appContext ?: return
        thread(name = "seccam-clip-upload", isDaemon = true) {
            applyRetention(context)
            uploadClipBestEffort(context, kept)
        }
    }

    /** Newest 50 clips kept; older mp4 + its -thumb deleted. */
    private fun applyRetention(context: Context) {
        try {
            val dir = alertsDir(context)
            val names = dir.listFiles()?.filter { it.isFile }
                ?.map { it.name } ?: return
            for (name in CameraAlertsLogic.retentionDeletions(names)) {
                try { File(dir, name).delete() } catch (e: Exception) { }
            }
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch",
                "security camera retention failed", e)
        }
    }

    private fun uploadClipBestEffort(context: Context, file: File) {
        val prefs = Prefs(context)
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            lastVideoNote = "Last clip ${file.name} saved on phone; " +
                "couldn't read it for CybermanServer upload"
            return
        }
        val saved = CybermanServerClient(prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
            .uploadFile(file.name, bytes, "video/mp4",
                readTimeoutMs = 60_000)
        lastVideoNote = if (saved != null) {
            "Last clip: ${file.name} saved on phone + " +
                "CybermanServer /files/$saved"
        } else {
            "Last clip: ${file.name} saved on phone; couldn't " +
                "upload to CybermanServer " +
                "(${prefs.serverHost}:${prefs.serverPort})"
        }
    }

    /** Saves alert bytes into the local alerts dir; file or null. */
    private fun saveLocalAlert(context: Context, name: String,
                               bytes: ByteArray): File? = try {
        val file = File(alertsDir(context), name)
        FileOutputStream(file).use { it.write(bytes) }
        file
    } catch (e: Exception) {
        android.util.Log.w("CybermanWatch",
            "security camera local save failed for $name", e)
        null
    }

    private fun sendAlert(atMs: Long) {
        val context = appContext ?: return
        val prefs = Prefs(context)
        val mode = captureMode
        // Snapshot immediately in every mode: in Video mode it is
        // only the Telegram/watch thumbnail (+ local -thumb.jpg).
        val jpeg = snapshotJpeg() ?: frameJpeg()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date(atMs))
        val photoName = "cyberman-motion-$stamp.jpg"
        val notes = mutableListOf<String>()

        if (mode.includesVideo) {
            // Start the clip before any upload/Telegram work so the
            // 12s window covers the motion, not the network.
            notes += startRecording(stamp)
        }
        if (jpeg != null) {
            when {
                mode.includesPhoto -> {
                    val local = saveLocalAlert(context, photoName, jpeg)
                    if (local != null) notes += "photo saved on phone"
                    // Server upload as before (photo modes only).
                    val saved = CybermanServerClient(
                        prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
                        .uploadSnapshot(photoName, jpeg)
                    notes += if (saved != null) {
                        "saved to CybermanServer /files/$saved"
                    } else {
                        "couldn't save to CybermanServer " +
                            "(${prefs.serverHost}:${prefs.serverPort})"
                    }
                }
                else -> {
                    // Video only: thumbnail for the tile, no photo
                    // saved or uploaded as an alert.
                    val thumb = saveLocalAlert(context,
                        "cyberman-motion-$stamp-thumb.jpg", jpeg)
                    if (thumb != null) {
                        notes += "thumbnail saved on phone " +
                            "(no photo in Video mode)"
                    }
                }
            }
        } else {
            notes += "snapshot not saved (no image)"
        }
        val savedNote = notes.joinToString("; ")
        lastAlertNote = "Last alert " +
            "${SecurityCameraStatus.timeLabel(atMs)}: $savedNote"
        val caption = "🚨 Motion detected — " +
            "${if (armedFront) "front" else "rear"} camera, " +
            "${SecurityCameraStatus.timeLabel(atMs)}\n$savedNote"
        if (!prefs.isConfigured()) {
            lastError = "motion alert couldn't send: bot not configured"
            return
        }
        val api = TelegramApi(prefs.botToken)
        val sent = if (jpeg != null) {
            api.sendPhoto(prefs.chatId, jpeg, caption)
        } else false
        if (!sent) {
            // Text fallback so the watch still buzzes.
            val ok = api.sendMessage(prefs.chatId, caption)
            if (!ok) lastError = "motion alert send failed: ${api.lastError}"
        }
    }

    private fun encodeNv21(nv21: ByteArray, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0) return null
        return try {
            val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val out = ByteArrayOutputStream()
            yuv.compressToJpeg(Rect(0, 0, width, height), 70, out)
            out.toByteArray()
        } catch (e: Exception) {
            null
        }
    }

    /** YUV_420_888 -> NV21 (Y plane + interleaved VU), stride-aware. */
    private fun toNv21(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val nv21 = ByteArray(w * h * 3 / 2)
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        var pos = 0
        for (row in 0 until h) {
            val rowStart = row * yPlane.rowStride
            if (yPlane.pixelStride == 1) {
                yBuf.position(rowStart)
                yBuf.get(nv21, pos, w)
                pos += w
            } else {
                for (col in 0 until w) {
                    nv21[pos++] = yBuf.get(rowStart + col * yPlane.pixelStride)
                }
            }
        }
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val chromaW = w / 2
        val chromaH = h / 2
        for (row in 0 until chromaH) {
            for (col in 0 until chromaW) {
                val vIdx = row * vPlane.rowStride + col * vPlane.pixelStride
                val uIdx = row * uPlane.rowStride + col * uPlane.pixelStride
                nv21[pos++] = vPlane.buffer.get(vIdx)
                nv21[pos++] = uPlane.buffer.get(uIdx)
            }
        }
        return nv21
    }
}
