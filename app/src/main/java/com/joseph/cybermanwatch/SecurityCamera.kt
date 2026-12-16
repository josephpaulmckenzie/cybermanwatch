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
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.ByteArrayOutputStream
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
        fun parse(name: String?): Sensitivity =
            values().firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }
                ?: MEDIUM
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

data class SecurityCameraStatus(
    val armed: Boolean,
    val live: Boolean,
    val front: Boolean,
    val sensitivity: Sensitivity,
    val sessionRunning: Boolean,
    val lastMotionAtMs: Long,
    val alertCount: Int,
    val lastError: String?,
    val lastAlertNote: String?
) {
    fun format(nowMs: Long = System.currentTimeMillis()): String = buildString {
        append("📹 Security camera: ")
        append(
            when {
                armed -> "ARMED (${if (front) "front" else "back"} camera, " +
                    "${sensitivity.name.lowercase()} sensitivity)"
                live -> "live view only (not armed)"
                else -> "off"
            }
        )
        if (armed && !sessionRunning) append(" — camera session not running!")
        if (live && armed) append(" + live view")
        append("\nMotion alerts sent: ").append(alertCount)
        if (lastMotionAtMs > 0) {
            append("\nLast motion: ").append(timeLabel(lastMotionAtMs))
            val mins = (nowMs - lastMotionAtMs) / 60_000
            if (mins >= 1) append(" (${mins}m ago)")
        } else {
            append("\nLast motion: none yet")
        }
        lastAlertNote?.let { append("\n").append(it) }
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
 */
object SecurityCamera {
    private const val SAMPLE_INTERVAL_MS = 400L
    private const val LIVE_IDLE_STOP_MS = 60_000L
    private const val ALERT_COOLDOWN_MS = 60_000L

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var beforeCamera: (() -> Unit)? = null

    @Volatile private var armed = false
    @Volatile private var live = false
    @Volatile private var front = false
    @Volatile private var sensitivity = Sensitivity.MEDIUM
    @Volatile private var sessionRunning = false
    @Volatile private var lastMotionAtMs = 0L
    @Volatile private var alertCount = 0
    @Volatile private var lastError: String? = null
    @Volatile private var lastAlertNote: String? = null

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

    private var prevGrid: IntArray? = null
    private var lastSampleMs = 0L
    private val gate = MotionGate(ALERT_COOLDOWN_MS, consecutiveNeeded = 2)

    // Latest live frame (NV21) + cached JPEG encode of it.
    @Volatile private var latestNv21: ByteArray? = null
    @Volatile private var latestFrameAtMs = 0L
    @Volatile private var frameSeq = 0L
    private var cachedJpeg: ByteArray? = null
    private var cachedJpegSeq = -1L
    @Volatile private var lastLivePollMs = 0L

    // Pending still-capture latch (motion snapshot / photo command).
    private val stillLatch = AtomicReference<CountDownLatch?>(null)
    private val stillJpeg = AtomicReference<ByteArray?>(null)

    fun init(context: Context, beforeCameraHook: () -> Unit) {
        appContext = context.applicationContext
        beforeCamera = beforeCameraHook
    }

    fun isSessionRunning(): Boolean = sessionRunning
    fun isArmed(): Boolean = armed

    fun status(): SecurityCameraStatus = SecurityCameraStatus(
        armed, live, front, sensitivity, sessionRunning,
        lastMotionAtMs, alertCount, lastError, lastAlertNote
    )

    /**
     * Arms motion alerts. Returns an error string, or null on success.
     * Persists the armed flag so a bridge restart re-arms.
     */
    fun arm(context: Context, frontCamera: Boolean, sens: Sensitivity? = null): String? {
        appContext = context.applicationContext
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
            val facingChanged = sessionRunning && front != frontCamera
            front = frontCamera
            armed = true
            gate.reset()
            prevGrid = null
            val prefs = Prefs(context)
            prefs.cameraArmed = true
            prefs.cameraFront = frontCamera
            prefs.cameraSensitivity = sensitivity.name
            if (facingChanged) stopSessionLocked()
            return ensureSessionLocked(context)
        }
    }

    fun disarm(context: Context): String? {
        synchronized(lock) {
            val wasArmed = armed
            armed = false
            gate.reset()
            prevGrid = null
            val prefs = Prefs(context)
            prefs.cameraArmed = false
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

    /** Starts live-view frame capture. Error string or null. */
    fun startLive(context: Context, frontCamera: Boolean): String? {
        appContext = context.applicationContext
        if (!CameraCapture.hasPermission(context)) {
            return "camera permission not granted yet — open CybermanWatch " +
                "on the phone, Step 3 — Permissions, Grant camera access"
        }
        synchronized(lock) {
            val facingChanged = sessionRunning && front != frontCamera
            front = frontCamera
            if (armed) {
                // One session, one facing: live view choice moves the
                // armed camera too (persisted, shown in status).
                val prefs = Prefs(context)
                prefs.cameraFront = frontCamera
                prevGrid = null
                gate.reset()
            }
            live = true
            lastLivePollMs = System.currentTimeMillis()
            if (facingChanged) stopSessionLocked()
            val err = ensureSessionLocked(context)
            if (err != null) live = false
            return err
        }
    }

    fun stopLive() {
        synchronized(lock) {
            live = false
            if (!armed) stopSessionLocked()
        }
    }

    /** Bridge start: re-arm if Joseph left it armed. */
    fun restoreOnBridgeStart(context: Context) {
        appContext = context.applicationContext
        val prefs = Prefs(context)
        sensitivity = Sensitivity.parse(prefs.cameraSensitivity)
        if (!prefs.cameraArmed) return
        val err = arm(context, prefs.cameraFront, sensitivity)
        if (err != null) {
            // Don't silently stay "armed" with no camera: clear the
            // persisted flag and surface why in status.
            prefs.cameraArmed = false
            armed = false
            lastError = "couldn't re-arm after restart: $err"
            android.util.Log.w("CybermanWatch", "security camera re-arm failed: $err")
        } else {
            android.util.Log.i("CybermanWatch", "security camera re-armed")
        }
    }

    /** Bridge destroy: stop the camera; persisted armed flag stays so
     *  the next bridge start re-arms. */
    fun onBridgeStop() {
        synchronized(lock) {
            live = false
            armed = false
            stopSessionLocked()
        }
    }

    /**
     * Latest live frame as JPEG, or null when the camera is off / no
     * frame yet. Polling this is the live-view keepalive.
     */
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

    /**
     * Still-capture snapshot from the running session (motion alert /
     * photo command while armed). Blocking; never call on the camera
     * handler thread. Null when no session or capture fails.
     */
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

    // ------------------------------------------------------------ session

    /** Caller holds [lock]. Returns error string or null. */
    private fun ensureSessionLocked(context: Context): String? {
        if (sessionRunning) return null
        try { beforeCamera?.invoke() } catch (e: Exception) { }
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val wantFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT
            else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = try {
            cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == wantFacing
            } ?: cm.cameraIdList.firstOrNull()
        } catch (e: Exception) {
            null
        } ?: return "no camera found on this phone"

        val chars = cm.getCameraCharacteristics(cameraId)
        sensorOrientation =
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return "camera reports no stream sizes"
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)
            ?.sortedBy { it.width.toLong() * it.height }
            ?: return "camera reports no YUV sizes"
        // ~640x480: enough to see a person, cheap to diff/encode.
        val yuvSize = yuvSizes.firstOrNull {
            it.width >= 320 && it.width <= 640 && it.height <= 480
        } ?: yuvSizes.firstOrNull { it.width <= 640 } ?: yuvSizes.first()
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)
            ?.sortedByDescending { it.width.toLong() * it.height }
            ?: return "camera reports no JPEG sizes"
        val jpegSize = jpegSizes.firstOrNull {
            it.width <= 1280 && it.height <= 1280
        } ?: jpegSizes.last()

        val ht = HandlerThread("cyberman-seccam").apply { start() }
        val h = Handler(ht.looper)
        thread = ht
        handler = h
        frameWidth = yuvSize.width
        frameHeight = yuvSize.height

        val yuv = ImageReader.newInstance(
            yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 3)
        yuvReader = yuv
        yuv.setOnImageAvailableListener({ reader -> onFrame(reader) }, h)

        val jpeg = ImageReader.newInstance(
            jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        jpegReader = jpeg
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

        // Dummy preview surface: same Motorola HAL quirk as one-shot
        // photo (still/YUV-only sessions can error; AE needs preview).
        val tex = SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) }
        previewTexture = tex
        val preview = Surface(tex)
        previewSurface = preview

        val failure = AtomicReference<String?>(null)
        val opened = CountDownLatch(1)
        try {
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(lock) { device = camera }
                    opened.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    failure.set("camera disconnected")
                    camera.close()
                    onSessionDied("camera disconnected")
                    opened.countDown()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    failure.set(CameraErrors.message(error))
                    camera.close()
                    onSessionDied(CameraErrors.message(error))
                    opened.countDown()
                }
            }, h)
        } catch (e: SecurityException) {
            cleanupLocked()
            return "camera permission was denied — grant it in " +
                "CybermanWatch Step 3 — Permissions"
        } catch (e: Exception) {
            cleanupLocked()
            return "couldn't open camera (${e.javaClass.simpleName})"
        }
        if (!opened.await(5, TimeUnit.SECONDS)) {
            cleanupLocked()
            return failure.get() ?: "camera didn't open"
        }
        val dev = device ?: run {
            cleanupLocked()
            return failure.get() ?: "camera didn't open"
        }

        val configured = CountDownLatch(1)
        @Suppress("DEPRECATION")
        dev.createCaptureSession(
            listOf(preview, yuv.surface, jpeg.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    synchronized(lock) { session = s }
                    configured.countDown()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    failure.set("capture session failed")
                    configured.countDown()
                }
            }, h)
        if (!configured.await(5, TimeUnit.SECONDS) || session == null) {
            cleanupLocked()
            return failure.get() ?: "camera session failed"
        }

        return try {
            val request = dev.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                addTarget(yuv.surface)
                set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON)
            }.build()
            session!!.setRepeatingRequest(request, null, h)
            sessionRunning = true
            lastError = null
            prevGrid = null
            gate.reset()
            android.util.Log.i("CybermanWatch",
                "security camera session running (${if (front) "front" else "back"})")
            null
        } catch (e: Exception) {
            cleanupLocked()
            "couldn't start camera preview (${e.javaClass.simpleName})"
        }
    }

    private fun onSessionDied(message: String) {
        synchronized(lock) {
            if (!sessionRunning && device == null) return
            lastError = message
            sessionRunning = false
            // Armed/live intent stays visible in status; Joseph can
            // re-arm. Don't auto-retry in a hot loop against a dead HAL.
            cleanupLocked()
        }
    }

    /** Caller holds [lock]. */
    private fun stopSessionLocked() {
        sessionRunning = false
        cleanupLocked()
    }

    /** Caller holds [lock]. */
    private fun cleanupLocked() {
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
            // Live idle stop: nobody polling frames -> camera off
            // (unless armed for motion).
            if (live && now - lastLivePollMs > LIVE_IDLE_STOP_MS) {
                live = false
                if (!armed) {
                    handler?.post {
                        synchronized(lock) { if (!armed && !live) stopSessionLocked() }
                    }
                    return
                }
            }
            if (live) {
                latestNv21 = toNv21(image)
                latestFrameAtMs = now
                frameSeq++
            }
            if (!armed) return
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
            if (prev == null) return // first frame is the baseline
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

    private fun sendAlert(atMs: Long) {
        val context = appContext ?: return
        val prefs = Prefs(context)
        val jpeg = snapshotJpeg() ?: frameJpeg()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date(atMs))
        val filename = "cyberman-motion-$stamp.jpg"
        // Upload first (fast LAN) so the caption can say where it saved.
        var savedNote = "snapshot not saved (no image)"
        if (jpeg != null) {
            val saved = CybermanServerClient(prefs.serverHost, prefs.serverPort)
                .uploadSnapshot(filename, jpeg)
            savedNote = if (saved != null) {
                "saved to CybermanServer /files/$saved"
            } else {
                "couldn't save to CybermanServer " +
                    "(${prefs.serverHost}:${prefs.serverPort})"
            }
        }
        lastAlertNote = "Last alert ${SecurityCameraStatus.timeLabel(atMs)}: $savedNote"
        val caption = "🚨 Motion detected — " +
            "${if (front) "front" else "back"} camera, " +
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
