package com.joseph.cybermanwatch

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * v1.6 phone-side extras: clipboard, camera, battery guardian.
 * Pure decision/format logic (ClipText, BatteryLogic) is unit-tested;
 * the Android glue below it is thin. Camera only ever fires on an
 * explicit paired-chat 'photo' command — never on a timer or trigger.
 */

/** Watch-safe clipboard text: Telegram caps messages at 4096 chars. */
object ClipText {
    const val MAX_CHARS = 3500

    fun truncate(text: String, max: Int = MAX_CHARS): String {
        if (text.length <= max) return text
        var cut = max
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut) +
            "\n… (truncated, ${text.length} chars total)"
    }
}

object BatteryLogic {
    const val LOW = 20
    const val CRITICAL = 10

    sealed class Decision {
        /** Send one alert for [threshold]; persist flags accordingly. */
        data class Alert(val threshold: Int) : Decision()
        /** Charging or back above LOW: clear alerted flags, stay quiet. */
        object Reset : Decision()
        object None : Decision()
    }

    /**
     * Once per discharge cycle per threshold. Charging (or recovering
     * above LOW) resets the cycle. Dropping straight past both
     * thresholds alerts only the critical one.
     */
    fun decide(levelPct: Int, charging: Boolean,
               alerted20: Boolean, alerted10: Boolean): Decision {
        if (charging || levelPct > LOW) {
            return if (alerted20 || alerted10) Decision.Reset else Decision.None
        }
        if (levelPct <= CRITICAL && !alerted10) return Decision.Alert(CRITICAL)
        if (levelPct <= LOW && !alerted20) return Decision.Alert(LOW)
        return Decision.None
    }

    fun alertText(levelPct: Int, threshold: Int): String =
        if (threshold <= CRITICAL)
            "🪫 Phone battery critical: $levelPct%. Plug in soon or the " +
                "bridge (and your watch link) dies with it."
        else
            "🔋 Phone battery low: $levelPct%."

    fun format(levelPct: Int?, charging: Boolean, macText: String?,
               macConfigured: Boolean): String {
        val phone = if (levelPct == null) "📱 Phone battery: unknown"
            else "📱 Phone battery: $levelPct%" +
                if (charging) " (charging)" else ""
        val mac = when {
            macText != null -> "\n🖥 Mac battery: $macText"
            macConfigured -> "\n🖥 Mac battery: couldn't reach the Mac agent"
            else -> ""
        }
        return phone + mac
    }
}

data class PhoneBatteryState(val levelPct: Int?, val charging: Boolean)

object PhoneBattery {
    fun read(context: Context): PhoneBatteryState {
        val intent = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return PhoneBatteryState(null, false)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return PhoneBatteryState(pct, charging)
    }
}

object PhoneClipboard {
    /** Sets the phone clipboard on the main thread; blocks briefly. */
    fun set(context: Context, text: String): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        Handler(Looper.getMainLooper()).post {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                    as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CybermanWatch", text))
                ok = true
            } catch (e: Exception) {
                ok = false
            } finally {
                latch.countDown()
            }
        }
        return latch.await(3, TimeUnit.SECONDS) && ok
    }
}

/**
 * One-shot Camera2 still capture, no preview surface, no dependencies.
 * Blocking; call off the UI thread. Returns downscaled JPEG bytes or
 * throws with a plain-language message.
 */
object CameraCapture {

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    fun capture(context: Context, front: Boolean): ByteArray {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val wantFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT
            else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == wantFacing
        } ?: cm.cameraIdList.firstOrNull()
            ?: throw IllegalStateException("no camera found on this phone")

        val chars = cm.getCameraCharacteristics(cameraId)
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.sortedByDescending { it.width.toLong() * it.height }
            ?: throw IllegalStateException("camera reports no JPEG sizes")
        // Largest size up to ~2MP keeps the watch photo quick to send.
        val size = sizes.firstOrNull { it.width <= 1920 && it.height <= 1920 }
            ?: sizes.last()
        val sensorOrientation =
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val thread = HandlerThread("cyberman-camera").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(
            size.width, size.height, ImageFormat.JPEG, 2)
        val latch = CountDownLatch(1)
        val jpegRef = AtomicReference<ByteArray?>(null)
        val failureRef = AtomicReference<String?>(null)
        reader.setOnImageAvailableListener({ r ->
            try {
                r.acquireLatestImage()?.use { image ->
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    jpegRef.set(bytes)
                }
            } catch (e: Exception) {
                failureRef.set(e.javaClass.simpleName)
            } finally {
                latch.countDown()
            }
        }, handler)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            val opened = CountDownLatch(1)
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera; opened.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    failureRef.set("camera disconnected"); camera.close()
                    opened.countDown(); latch.countDown()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    failureRef.set("camera error $error"); camera.close()
                    opened.countDown(); latch.countDown()
                }
            }, handler)
            if (!opened.await(5, TimeUnit.SECONDS) || device == null)
                throw IllegalStateException(failureRef.get() ?: "camera didn't open")

            val configured = CountDownLatch(1)
            @Suppress("DEPRECATION")
            device!!.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s; configured.countDown()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        failureRef.set("capture session failed"); configured.countDown()
                    }
                }, handler)
            if (!configured.await(5, TimeUnit.SECONDS) || session == null)
                throw IllegalStateException(failureRef.get() ?: "camera session failed")

            val request = device!!.createCaptureRequest(
                CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.JPEG_QUALITY, 85.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            }.build()
            session!!.capture(request, null, handler)

            if (!latch.await(10, TimeUnit.SECONDS))
                throw IllegalStateException("camera timed out")
            val raw = jpegRef.get() ?: throw IllegalStateException(
                failureRef.get() ?: "camera returned no image")
            return downscale(raw)
        } finally {
            try { session?.close() } catch (e: Exception) { }
            try { device?.close() } catch (e: Exception) { }
            try { reader.close() } catch (e: Exception) { }
            thread.quitSafely()
        }
    }

    /** Cap width at 1280 so Mercury/Telegram delivery stays snappy. */
    private fun downscale(jpeg: ByteArray): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 1280) return jpeg
        val opts = BitmapFactory.Options().apply {
            inSampleSize = if (bounds.outWidth > 2560) 4 else 2
        }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: return jpeg
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
