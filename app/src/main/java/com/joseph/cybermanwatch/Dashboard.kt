package com.joseph.cybermanwatch

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** Wrapping row: children flow left-to-right and wrap to the next
 *  line instead of being squeezed (v2.1.1: Lock/Lights button text
 *  wrapped vertically inside half-width cards). */
class FlowLayout(context: android.content.Context) :
    ViewGroup(context) {
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val maxW = MeasureSpec.getSize(wSpec) - paddingLeft - paddingRight
        var x = 0; var y = 0; var lineH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            measureChild(c, wSpec, hSpec)
            val lp = c.layoutParams as? MarginLayoutParams
            val cw = c.measuredWidth + (lp?.leftMargin ?: 0) +
                (lp?.rightMargin ?: 0)
            val ch = c.measuredHeight + (lp?.topMargin ?: 0) +
                (lp?.bottomMargin ?: 0)
            if (x > 0 && x + cw > maxW) { x = 0; y += lineH; lineH = 0 }
            x += cw; lineH = maxOf(lineH, ch)
        }
        setMeasuredDimension(
            MeasureSpec.getSize(wSpec),
            y + lineH + paddingTop + paddingBottom)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int,
                          r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        var x = paddingLeft; var y = paddingTop; var lineH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val lp = c.layoutParams as? MarginLayoutParams
            val cw = c.measuredWidth + (lp?.leftMargin ?: 0) +
                (lp?.rightMargin ?: 0)
            val ch = c.measuredHeight + (lp?.topMargin ?: 0) +
                (lp?.bottomMargin ?: 0)
            if (x > paddingLeft && x - paddingLeft + cw > maxW) {
                x = paddingLeft; y += lineH; lineH = 0
            }
            c.layout(x + (lp?.leftMargin ?: 0),
                y + (lp?.topMargin ?: 0),
                x + (lp?.leftMargin ?: 0) + c.measuredWidth,
                y + (lp?.topMargin ?: 0) + c.measuredHeight)
            x += cw; lineH = maxOf(lineH, ch)
        }
    }
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) =
        MarginLayoutParams(context, attrs)
    override fun generateDefaultLayoutParams() = MarginLayoutParams(
        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
    override fun checkLayoutParams(p: LayoutParams?) =
        p is MarginLayoutParams
}

/** Pure dashboard formatting/state logic (unit-tested). */
/** Real installed-package version, shown in dashboard + Settings. */
object AppVersion {
    fun format(versionName: String?, versionCode: Long): String {
        val name = versionName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "unknown"
        return if (versionCode > 0) "v$name ($versionCode)"
            else "v$name"
    }

    fun current(context: android.content.Context): String = try {
        val info = context.packageManager
            .getPackageInfo(context.packageName, 0)
        format(info.versionName, info.longVersionCode)
    } catch (e: Exception) {
        format(null, 0)
    }

    /** Bare versionName (e.g. "2.1.4") for the phone API status,
     *  so Command Center labels the real installed build. */
    fun versionName(context: android.content.Context): String = try {
        context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }
}

object DashboardLogic {
    /** SYSTEM ONLINE only when every known service answered. */
    fun systemLabel(watch: Boolean?, lights: Boolean?,
                    mac: Boolean?, server: Boolean?): String {
        val states = listOf(watch, lights, mac, server)
        return when {
            states.all { it == true } -> "● SYSTEM ONLINE"
            states.all { it == null } -> "● CHECKING…"
            else -> "● PARTIALLY ONLINE"
        }
    }

    /** Mac camera buttons: always visible (v2.1.1), enabled only
     *  when Command Center answered. Returns arm/disarm/live. */
    fun macCamButtons(reachable: Boolean,
                      armed: Boolean?): Triple<Boolean, Boolean, Boolean> =
        Triple(reachable && armed != true,
            reachable && armed == true, reachable)

    fun lightsSummary(text: String): String {
        val parsed = ApiRoutes.parseBulbStatus(text)
        val on = parsed["on"] as? Boolean
        val pct = parsed["percent"] as? Int
        val kelvin = parsed["kelvin"] as? Int
        if (on == null) return text.lineSequence().firstOrNull()
            ?.removePrefix("💡 ") ?: "Lights status unknown"
        return buildString {
            append(if (on) "On" else "Off")
            if (pct != null) append(" · $pct%")
            if (kelvin != null) append(" · ${kelvin}K")
        }
    }

    fun bulbName(text: String): String? =
        text.lineSequence().firstOrNull { it.trimStart().startsWith("•") }
            ?.trim()?.removePrefix("•")?.substringBefore(":")?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Concise one-liner for the card; [macCameraLabel] is the
     *  full detail behind the Details toggle. */
    fun macCameraShortLabel(status: Map<String, Any?>?): String =
        when {
            status == null -> "Mac: unreachable"
            status["recording"] == true -> "Mac: ARMED · ● recording"
            status["armed"] == true -> "Mac: ARMED"
            else -> "Mac: off"
        }

    /** Sensitivity segmented control (v2.1.7): wire values in
     *  display order; labels Low/Medium/High. */
    val SENSITIVITY_OPTIONS = listOf("low", "medium", "high")

    fun sensitivityLabel(value: String): String =
        value.replaceFirstChar { it.uppercase() }

    /** Strict normalize: unknown/missing -> null (no highlight),
     *  never a silent medium. */
    fun normalizeSensitivity(raw: String?): String? =
        Sensitivity.parseStrict(raw)?.name?.lowercase()

    fun sensitivitySelected(current: String?, option: String): Boolean {
        val cur = normalizeSensitivity(current) ?: return false
        return cur == normalizeSensitivity(option)
    }

    /** Capture segmented control (v2.1.8): wire values in display
     *  order; labels Photo / Photo+Video / Video. */
    val CAPTURE_OPTIONS = CaptureMode.OPTIONS.map { it.wire }

    fun captureLabel(value: String): String =
        CaptureMode.labelFor(value) ?: value

    /** Strict normalize: unknown/missing -> null (no highlight). */
    fun normalizeCaptureMode(raw: String?): String? =
        CaptureMode.normalize(raw)

    fun captureSelected(current: String?, option: String): Boolean =
        CaptureMode.selected(current, option)

    /** Honest per-mode explanation for contentDescription/toast. */
    fun captureDescription(cameraLabel: String, wire: String): String =
        when (CaptureMode.parseStrict(wire)) {
            CaptureMode.PHOTO ->
                "$cameraLabel capture Photo: motion saves a photo"
            CaptureMode.PHOTO_VIDEO ->
                "$cameraLabel capture Photo+Video: motion saves a " +
                    "photo and a 12 second clip"
            CaptureMode.VIDEO ->
                "$cameraLabel capture Video only: watch gets a " +
                    "thumbnail buzz, no photo is saved, motion " +
                    "saves a 12 second clip"
            null -> "$cameraLabel capture $wire"
        }

    /** Website Video card status (v2.1.9), from the nowPlayingMap
     *  browser-session fields. */
    fun videoStatusLine(np: Map<String, Any?>): String =
        VideoText.phoneStatusLine(
            hasVideoSession = np["hasVideoSession"] == true,
            videoApp = np["videoApp"].asStr(),
            videoTitle = np["videoTitle"].asStr(),
            videoPlaying = np["videoPlaying"] == true)

    fun macCameraLabel(status: Map<String, Any?>?): String {
        if (status == null) return "Mac camera: Command Center unreachable"
        val armed = status["armed"] == true
        val alerts = status["alertCount"].asInt() ?: 0
        val err = status["lastError"].asStr()
        return buildString {
            append("Mac camera: ").append(if (armed) "ARMED" else "Off")
            append(" · alerts ").append(alerts)
            normalizeSensitivity(status["sensitivity"].asStr())?.let {
                append(" · sensitivity ").append(it)
            }
            normalizeCaptureMode(status["captureMode"].asStr())?.let {
                append("\nCapture: ").append(captureLabel(it))
                if (it == CaptureMode.VIDEO.wire) append(
                    " (watch gets a thumbnail buzz; no photo is saved)")
            }
            if (status["recording"] == true) {
                append("\n● Recording a clip now…")
            }
            status["lastVideoNote"].asStr()
                ?.takeIf { it.isNotBlank() }?.let {
                    append("\n").append(it)
                }
            if (status["awakeHeld"] == true) append(" · Mac kept awake")
            if (!err.isNullOrBlank()) append("\n⚠ ").append(err)
        }
    }
}

/**
 * v2.1.0 in-app Command Center dashboard (Joseph's approved mockup).
 * Live data only, reusing the same controllers as wrist commands;
 * every card shows an honest offline/unknown state instead of
 * invented values. Polling runs only while visible + resumed.
 */
class Dashboard(private val activity: Activity, private val prefs: Prefs) {

    private val handler = Handler(Looper.getMainLooper())
    private val commands = CommandHandler(activity)
    @Volatile private var visible = false
    private var tick = 0
    private val inFlight = mutableSetOf<String>()

    // Service reachability for header/pills; null = not checked yet.
    private var watchOk: Boolean? = null
    private var lightsOk: Boolean? = null
    private var macOk: Boolean? = null
    private var serverOk: Boolean? = null
    private var macCamArmed: Boolean? = null
    private var lastArtKey: String? = null

    private val bg = Color.parseColor("#0B0F14")
    private val cardBg = Color.parseColor("#151D26")
    private val cardBorder = Color.parseColor("#26313D")
    private val insetBg = Color.parseColor("#0E151D")
    private val textMain = Color.parseColor("#E8EEF2")
    private val textMuted = Color.parseColor("#9FB0BE")
    private val textHint = Color.parseColor("#6E8091")
    private val accent = Color.parseColor("#2CE8D5")
    private val onAccent = Color.parseColor("#04211C")
    private val silver = Color.parseColor("#C7D2DC")
    private val okColor = Color.parseColor("#3DDC97")
    private val warnColor = Color.parseColor("#FFB454")
    private val errColor = Color.parseColor("#FF7A7A")

    private fun dp(v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, radiusDp: Int,
                        stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun text(s: String, size: Float = 14.5f,
                     color: Int = textMuted, bold: Boolean = false) =
        TextView(activity).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(dp(3).toFloat(), 1f)
        }

    /** Single-line text that shrinks to fit its column instead of
     *  clipping (v2.1.3: header title/version clipped on Moto G). */
    private fun fitText(s: String, maxSize: Float, minSize: Float,
                        color: Int, bold: Boolean = false) =
        text(s, maxSize, color, bold).apply {
            isSingleLine = true
            maxLines = 1
            ellipsize = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            if (Build.VERSION.SDK_INT >= 26) {
                setAutoSizeTextTypeUniformWithConfiguration(
                    minSize.toInt(), maxSize.toInt(), 1,
                    android.util.TypedValue.COMPLEX_UNIT_SP)
            }
        }

    private fun btn(label: String, primary: Boolean = false,
                    onClick: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        isSingleLine = true
        maxLines = 1
        minWidth = dp(72)
        textSize = 14.5f
        if (primary) setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (primary) onAccent else silver)
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#332CE8D5")),
            rounded(if (primary) accent else Color.parseColor("#1B2632"),
                999, if (primary) null else cardBorder), null)
        minHeight = dp(46)
        stateListAnimator = null
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(8); bottomMargin = dp(8) }
    }

    /** Segmented Low/Medium/High button (v2.1.7): current value
     *  highlighted accent, others plain; disabled = dimmed. */
    private fun segBtn(label: String, description: String,
                       onClick: () -> Unit) =
        btn(label, onClick = onClick).apply {
            contentDescription = description
            minWidth = dp(84)
        }

    private fun styleSeg(b: Button, selected: Boolean,
                         enabled: Boolean) {
        b.isEnabled = enabled
        b.alpha = if (enabled) 1f else 0.4f
        b.setTypeface(b.typeface,
            if (selected) Typeface.BOLD else Typeface.NORMAL)
        b.setTextColor(if (selected) onAccent else silver)
        b.background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#332CE8D5")),
            rounded(
                if (selected) accent else Color.parseColor("#1B2632"),
                999, if (selected) null else cardBorder), null)
    }

    private fun row(vararg views: View) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    private fun flow(vararg views: View) = FlowLayout(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT)
        views.forEach { addView(it) }
    }

    /** Force a status TextView onto one ellipsized line. */
    private fun oneLine(v: TextView): TextView = v.apply {
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** Hidden-by-default detail text behind a Details button. */
    private fun detailsText(): TextView =
        text("", 13.5f, textMuted).apply {
            visibility = View.GONE
            background = rounded(insetBg, 12, cardBorder)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6); bottomMargin = dp(6) }
        }

    /** Status one-liner + real Details/Hide toggle button. */
    private fun statusRow(state: TextView,
                          details: TextView): LinearLayout {
        lateinit var toggle: Button
        toggle = btn("Details") {
            val show = details.visibility != View.VISIBLE
            details.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "Hide" else "Details"
        }
        return row(state.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }, toggle)
    }

    private fun card(title: String, right: TextView? = null,
                     content: LinearLayout.() -> Unit): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, 18, cardBorder)
            setPadding(dp(16), dp(14), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        header.addView(text("● $title", 16.5f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (right != null) header.addView(right)
        card.addView(header)
        card.content()
        return card
    }

    private fun halfCard(title: String, content: LinearLayout.() -> Unit) =
        card(title, content = content).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { bottomMargin = dp(14); rightMargin = dp(7) }
        }

    private fun toast(msg: String) =
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()

    /** Run blocking work off-UI; deliver result on UI if still visible. */
    private fun bg(key: String, work: () -> Unit) {
        synchronized(inFlight) {
            if (key in inFlight) return
            inFlight.add(key)
        }
        thread {
            try { work() } catch (e: Exception) { }
            synchronized(inFlight) { inFlight.remove(key) }
        }
    }

    private fun ui(block: () -> Unit) = handler.post {
        if (visible) block()
    }

    // ---- Views ---------------------------------------------------------
    private lateinit var systemPill: TextView
    private val pills = mutableMapOf<String, TextView>()
    private lateinit var lightsState: TextView
    private lateinit var lightsName: TextView
    private lateinit var lightsSwitch: Switch
    private lateinit var lightsSeek: SeekBar
    private lateinit var lightsPct: TextView
    private var lightsSeekFromUser = false
    private lateinit var musicTitle: TextView
    private lateinit var musicArtist: TextView
    private lateinit var musicApp: TextView
    private lateinit var musicArt: ImageView
    private lateinit var playBtn: Button
    private lateinit var videoState: TextView
    private lateinit var videoPhoneBtn: Button
    private lateinit var volumeSeek: SeekBar
    private var volumeFromUser = false
    private lateinit var macState: TextView
    private lateinit var serverState: TextView
    private lateinit var phoneCamState: TextView
    private lateinit var phoneCamDetails: TextView
    private lateinit var macCamState: TextView
    private lateinit var macCamDetails: TextView
    private var phoneShort = "Phone: checking…"
    private var macShort = "Mac: checking…"
    private lateinit var macArmBtn: Button
    private lateinit var macDisarmBtn: Button
    private lateinit var macLiveBtn: Button
    private var macCamReachable = false
    // Sensitivity segmented buttons (v2.1.7), keyed by wire value.
    private val phoneSensBtns = mutableMapOf<String, Button>()
    private val macSensBtns = mutableMapOf<String, Button>()
    private var macCamSensitivity: String? = null
    // Capture segmented buttons (v2.1.8), keyed by wire value.
    private val phoneCaptureBtns = mutableMapOf<String, Button>()
    private val macCaptureBtns = mutableMapOf<String, Button>()
    private var macCamCaptureMode: String? = null
    private lateinit var alertsState: TextView
    private lateinit var alertsStrip: LinearLayout
    private lateinit var alertsViewAllBtn: Button
    /** Content box of the open View all dialog, if any. */
    private var allAlertsBox: LinearLayout? = null
    /** Thumb ImageViews waiting on an in-flight fetch, by cache key. */
    private val pendingThumbs =
        mutableMapOf<String, MutableList<ImageView>>()
    private var macAlerts: List<CameraAlert> = emptyList()
    private var serverAlerts: List<CameraAlert> = emptyList()
    /** Phone-local alerts (filesDir/camera-alerts), primary for phone. */
    private var phoneAlerts: List<CameraAlert> = emptyList()
    private var macAlertsError: String? = null
    private var macAlertsLoaded = false
    private var alertsRenderedKey: String? = null
    private var alertsLastFetchMs = 0L
    private val alertCache = AlertImageCache()
    /** Thumbnail fetches: at most 3 at a time, daemon threads. */
    private val thumbPool = java.util.concurrent.Executors
        .newFixedThreadPool(3) { r ->
            Thread(r, "alert-thumb").apply { isDaemon = true }
        }
    private lateinit var textsState: TextView
    private lateinit var clipsState: TextView
    private lateinit var sparkReply: TextView
    private lateinit var sparkInput: EditText

    val view: View by lazy { build() }

    private fun build(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(18), dp(16), dp(20))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Header: icon + title + system pill (mockup).
        root.addView(row(
            ImageView(activity).apply {
                setImageResource(activity.resources.getIdentifier(
                    "cyberman_full", "drawable", activity.packageName))
                contentDescription = "Cyberman"
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                    .apply { rightMargin = dp(12) }
            },
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(fitText("CYBERMAN", 25f, 16f, textMain, true))
                addView(fitText("COMMAND CENTER", 17f, 12f, accent, true))
                addView(fitText(
                    "CybermanWatch ${AppVersion.current(activity)}",
                    14f, 11f, silver, true))
                systemPill = text("● CHECKING…", 13f, accent, bold = true)
                    .apply {
                        background = rounded(insetBg, 999, accent)
                        setPadding(dp(12), dp(5), dp(12), dp(5))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(6) }
                    }
                addView(systemPill)
            }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        // Status pills.
        val pillRow = FlowLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        for (name in listOf("Watch", "Lights", "Mac", "Server")) {
            val pill = text("● $name", 13.5f, silver, bold = true).apply {
                background = rounded(Color.parseColor("#1B2632"), 999,
                    cardBorder)
                setPadding(dp(13), dp(7), dp(13), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8); bottomMargin = dp(8) }
            }
            pills[name] = pill
            pillRow.addView(pill)
        }
        root.addView(pillRow)

        // Lights.
        lightsName = text("Checking…", 13f, textHint)
        root.addView(card("Lights", lightsName) {
            lightsState = text("Checking lights…", 15f, textMuted)
            lightsSwitch = Switch(activity).apply {
                isChecked = false
                setOnCheckedChangeListener { _, checked ->
                    if (lightsSeekFromUser) return@setOnCheckedChangeListener
                    lightsAction(if (checked) "on" else "off")
                }
            }
            addView(row(lightsState.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }, lightsSwitch))
            lightsPct = text("—", 14f, accent, bold = true)
            lightsSeek = SeekBar(activity).apply {
                max = 100
                progress = 0
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(silver)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object :
                    SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) lightsPct.text = "$p%"
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) { }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        val p = sb?.progress ?: return
                        lightsAction(p.coerceIn(1, 100).toString())
                    }
                })
            }
            addView(row(lightsSeek, lightsPct))
            // Scene chips wrap to a second row instead of clipping
            // Sunrise/Party off the right edge (v2.1.3).
            addView(flow(*listOf("Movie", "Night", "Focus",
                "Sunrise", "Party").map { scene ->
                btn(scene) { lightsAction(scene.lowercase(Locale.US)) }
            }.toTypedArray()))
        })

        // Music.
        musicApp = text("", 13f, textHint)
        root.addView(card("Music", musicApp) {
            musicArt = ImageView(activity).apply {
                setImageResource(activity.resources.getIdentifier(
                    "cyberman_full", "drawable", activity.packageName))
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(insetBg, 14, cardBorder)
                layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
                    .apply { rightMargin = dp(14) }
            }
            musicTitle = text("Nothing playing", 17f, textMain, bold = true)
            musicArtist = text("Tap play or ask for an artist",
                14f, textMuted)
            playBtn = btn("▶", primary = true) { musicAction("toggle") }
                .apply { textSize = 20f; minWidth = dp(64); minHeight = dp(64) }
            val controls = row(
                btn("↺") { musicAction("replay") }
                    .apply { textSize = 18f; minWidth = dp(52) },
                playBtn,
                btn("⏭") { musicAction("next") }
                    .apply { textSize = 18f; minWidth = dp(52) }
            )
            volumeSeek = SeekBar(activity).apply {
                max = 100
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(silver)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object :
                    SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        sb: SeekBar?, p: Int, fromUser: Boolean) { }
                    override fun onStartTrackingTouch(sb: SeekBar?) { }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        val p = sb?.progress ?: return
                        volumeFromUser = true
                        bg("volume") {
                            val msg = commands.setVolumePercent(p)
                            ui { toast(msg); refreshMusic() }
                        }
                    }
                })
            }
            addView(row(musicArt, LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(musicTitle)
                addView(musicArtist)
                addView(controls)
            }))
            // Volume on its own full-width row; inside the controls
            // row it was squeezed/clipped off the card (v2.1.3 audit).
            addView(row(text("Vol", 12f, textHint), volumeSeek))
        })

        // Website Video (v2.1.9): browser video on phone + Mac.
        root.addView(card("Website Video") {
            videoState = oneLine(text("No browser video on phone",
                14.5f, textMuted))
            addView(videoState)
            videoPhoneBtn = btn("Phone ▶", primary = true) {
                phoneVideoAction("toggle")
            }
            addView(flow(
                videoPhoneBtn,
                btn("Phone Vol−") { phoneVideoAction("volume down") },
                btn("Phone Vol+") { phoneVideoAction("volume up") },
                btn("Mac ▶/❚❚", primary = true) {
                    macVideoAction("toggle")
                },
                btn("Mac Vol−") { macVideoAction("volumeDown") },
                btn("Mac Vol+") { macVideoAction("volumeUp") }
            ))
        })

        // Mac + Server side by side.
        val macServer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        macState = text("Checking Mac…", 14.5f, textMuted)
        macServer.addView(halfCard("Mac") {
            addView(macState)
            addView(flow(
                btn("Screenshot") { macScreenshot() },
                btn("Lock", primary = true) { macLock() }
            ))
        })
        serverState = text("Checking server…", 14.5f, textMuted)
        macServer.addView(halfCard("Server") {
            addView(serverState)
            addView(flow(
                btn("Files", primary = true) {
                    openBrowser(CybermanServerClient(
                        prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
                        .browserUrl("/files/"))
                },
                btn("Lights") {
                    openBrowser(CybermanServerClient(
                        prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
                        .browserUrl("/lights/"))
                }
            ))
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = 0
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(7)
        })
        root.addView(macServer)

        // Security cameras. Concise one-line status per camera;
        // full detail only behind a real Details button. No
        // explanatory paragraphs, no overlay labels.
        root.addView(card("Security Cameras") {
            addView(text("Phone camera", 15.5f, textMain, bold = true))
            phoneCamState = oneLine(text(phoneShort, 14.5f, textMuted))
            phoneCamDetails = detailsText()
            addView(statusRow(phoneCamState, phoneCamDetails))
            addView(phoneCamDetails)
            addView(flow(
                btn("Arm rear", primary = true) { armPhone(false) },
                btn("Arm front") { armPhone(true) },
                btn("Disarm") {
                    SecurityCamera.disarm(activity)
                    toast("Phone camera disarmed.")
                    refreshCamera()
                }
            ))
            addView(flow(
                btn("Live rear") { liveView(false) },
                btn("Live front") { liveView(true) }
            ))
            addView(text("Sensitivity", 13.5f, textMuted, bold = true))
            addView(flow().apply {
                for (opt in DashboardLogic.SENSITIVITY_OPTIONS) {
                    addView(segBtn(
                        DashboardLogic.sensitivityLabel(opt),
                        "Phone camera sensitivity $opt") {
                        setPhoneSensitivity(opt)
                    }.also { phoneSensBtns[opt] = it })
                }
            })
            updatePhoneSensButtons()
            addView(text("Capture", 13.5f, textMuted, bold = true))
            addView(flow().apply {
                for (opt in DashboardLogic.CAPTURE_OPTIONS) {
                    addView(segBtn(
                        DashboardLogic.captureLabel(opt),
                        DashboardLogic.captureDescription(
                            "Phone camera", opt)) {
                        setPhoneCapture(opt)
                    }.also { phoneCaptureBtns[opt] = it })
                }
            })
            updatePhoneCaptureButtons()
            addView(text("Mac camera", 15.5f, textMain, bold = true))
            macCamState = oneLine(text(macShort, 14.5f, textMuted))
            macCamDetails = detailsText()
            addView(statusRow(macCamState, macCamDetails))
            addView(macCamDetails)
            macArmBtn = btn("Arm Mac", primary = true) {
                setMacCameraArmed(true) }
            macDisarmBtn = btn("Disarm Mac") { setMacCameraArmed(false) }
            macLiveBtn = btn("Live view") { macLiveView() }
            addView(flow(macArmBtn, macDisarmBtn, macLiveBtn))
            addView(text("Sensitivity", 13.5f, textMuted, bold = true))
            addView(flow().apply {
                for (opt in DashboardLogic.SENSITIVITY_OPTIONS) {
                    addView(segBtn(
                        DashboardLogic.sensitivityLabel(opt),
                        "Mac camera sensitivity $opt") {
                        setMacSensitivity(opt)
                    }.also { macSensBtns[opt] = it })
                }
            })
            addView(text("Capture", 13.5f, textMuted, bold = true))
            addView(flow().apply {
                for (opt in DashboardLogic.CAPTURE_OPTIONS) {
                    addView(segBtn(
                        DashboardLogic.captureLabel(opt),
                        DashboardLogic.captureDescription(
                            "Mac camera", opt)) {
                        setMacCapture(opt)
                    }.also { macCaptureBtns[opt] = it })
                }
            })
            updateMacCamButtons()
            // Recent alerts (v2.1.4), integrated at the bottom of
            // this card — no separate Camera Alerts card. Mac
            // snapshots from Command Center, phone snapshots from
            // CybermanServer when it answers (silently absent when
            // it doesn't). View all opens the full history.
            addView(View(activity).apply {
                setBackgroundColor(cardBorder)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                ).apply { topMargin = dp(14); bottomMargin = dp(12) }
            })
            addView(text("Recent alerts", 15.5f, textMain, bold = true))
            alertsState = oneLine(text("Loading Mac camera alerts…",
                14f, textMuted))
            addView(alertsState)
            alertsStrip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(alertsStrip)
            })
            alertsViewAllBtn = btn("View all", primary = true) {
                showAllAlerts()
            }
            addView(flow(alertsViewAllBtn, btn("Refresh alerts") {
                refreshAlerts(force = true)
            }))
        })

        // Texts + Clipboard side by side.
        val textsClips = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        textsState = text("Latest messages", 14f, textMuted)
        textsClips.addView(halfCard("Texts") {
            addView(textsState)
            addView(flow(btn("Open", primary = true) { openTexts() }))
        })
        clipsState = text("Time machine ready", 14f, textMuted)
        textsClips.addView(halfCard("Clipboard") {
            addView(clipsState)
            addView(flow(btn("Browse") { openClips() }))
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = 0
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(7)
        })
        root.addView(textsClips)

        // Talk to Spark.
        root.addView(card("Talk to Spark") {
            sparkReply = text("", 14.5f, silver).apply {
                visibility = View.GONE
                background = rounded(insetBg, 12, cardBorder)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            addView(sparkReply)
            sparkInput = EditText(activity).apply {
                hint = "Ask Spark anything…"
                inputType = InputType.TYPE_CLASS_TEXT
                textSize = 15f
                setTextColor(textMain)
                setHintTextColor(textHint)
                background = rounded(insetBg, 999, cardBorder)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                minHeight = dp(52)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { rightMargin = dp(8) }
            }
            addView(row(sparkInput, btn("Send", primary = true) {
                sendSpark()
            }))
        })

        return ScrollView(activity).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(root)
        }
    }

    // ---- Polling lifecycle ----------------------------------------------
    private val ticker = object : Runnable {
        override fun run() {
            if (!visible) return
            tick++
            refreshLocal()
            if (tick % 3 == 1) refreshNetwork()
            handler.postDelayed(this, 5_000)
        }
    }

    fun start() {
        if (visible) return
        visible = true
        tick = 0
        handler.post(ticker)
    }

    fun stop() {
        visible = false
        handler.removeCallbacks(ticker)
    }

    private fun refreshLocal() {
        watchOk = BridgeService.isRunning
        updatePills()
        refreshMusic()
        refreshCamera()
        val count = try {
            ClipHistoryStore.load(activity).size
        } catch (e: Exception) { 0 }
        clipsState.text = if (count == 0) "Time machine ready"
            else "$count clip${if (count == 1) "" else "s"} saved"
        textsState.text = when {
            !SmsStore.canRead(activity) -> "Grant SMS access in Settings"
            else -> "Latest messages"
        }
    }

    private fun refreshNetwork() {
        refreshLights()
        refreshMac()
        refreshServer()
        refreshMacCamera()
        refreshAlerts()
    }

    private fun updatePills() {
        fun set(name: String, ok: Boolean?) {
            val pill = pills[name] ?: return
            pill.text = "● $name"
            pill.setTextColor(when (ok) {
                true -> okColor
                false -> errColor
                null -> silver
            })
        }
        set("Watch", watchOk)
        set("Lights", lightsOk)
        set("Mac", macOk)
        set("Server", serverOk)
        systemPill.text = DashboardLogic.systemLabel(
            watchOk, lightsOk, macOk, serverOk)
        systemPill.setTextColor(
            if (systemPill.text.contains("SYSTEM")) accent else warnColor)
    }

    // ---- Lights ----------------------------------------------------------
    private fun lightsAction(arg: String) {
        lightsState.text = "Working…"
        bg("lights") {
            val result = AiDotController(activity).execute(arg)
            ui {
                toast(result.lineSequence().firstOrNull() ?: result)
                refreshLights()
            }
        }
    }

    private fun refreshLights() {
        if (prefs.aidotEmail.isBlank() || prefs.aidotPassword.isBlank()) {
            lightsOk = false
            lightsName.text = "Not set up"
            lightsState.text = "Add AiDot login in Settings"
            updatePills()
            return
        }
        bg("lightsStatus") {
            val result = AiDotController(activity).execute("status")
            val parsed = ApiRoutes.parseBulbStatus(result)
            ui {
                lightsOk = parsed["on"] != null
                lightsName.text = DashboardLogic.bulbName(result)
                    ?: "AiDot"
                lightsState.text = DashboardLogic.lightsSummary(result)
                val on = parsed["on"] as? Boolean
                val pct = parsed["percent"] as? Int
                if (on != null) {
                    lightsSeekFromUser = true
                    lightsSwitch.isChecked = on
                    lightsSeekFromUser = false
                }
                if (pct != null) {
                    lightsSeek.progress = pct
                    lightsPct.text = "$pct%"
                }
                updatePills()
            }
        }
    }

    // ---- Music -----------------------------------------------------------
    private fun musicAction(action: String) {
        bg("music") {
            val command = when (action) {
                "toggle" -> ParsedCommand(Command.TOGGLE, "")
                "next" -> ParsedCommand(Command.NEXT, "")
                "replay" -> ParsedCommand(Command.REPLAY, "")
                else -> ParsedCommand(Command.TOGGLE, "")
            }
            val msg = synchronized(commands) { commands.execute(command) }
            ui {
                if (!msg.isNullOrBlank()) toast(msg)
                handler.postDelayed({ if (visible) refreshMusic() }, 600)
            }
        }
    }

    private fun refreshMusic() {
        val np = try {
            synchronized(commands) { commands.nowPlayingMap(true) }
        } catch (e: Exception) {
            emptyMap()
        }
        val title = np["title"].asStr()
        val artist = np["artist"].asStr()
        val album = np["album"].asStr()
        val app = np["app"].asStr()
        val playing = np["playing"] == true
        musicTitle.text = title ?: "Nothing playing"
        musicArtist.text = when {
            artist != null && album != null -> "$artist · $album"
            artist != null -> artist
            title != null -> "Unknown artist"
            else -> "Tap play or ask for an artist"
        }
        musicApp.text = when (app) {
            null -> ""
            "com.pandora.android" -> "Pandora"
            else -> app.substringAfterLast('.')
                .replaceFirstChar { it.uppercase() }
        }
        playBtn.text = if (playing) "❚❚" else "▶"
        videoState.text = DashboardLogic.videoStatusLine(np)
        videoPhoneBtn.text =
            if (np["videoPlaying"] == true) "Phone ❚❚" else "Phone ▶"
        val vol = np["volumePercent"].asInt()
        if (vol != null && !volumeFromUser) volumeSeek.progress = vol
        volumeFromUser = false
        val art64 = np["artBase64"].asStr()
        val artKey = (title ?: "") + "|" + (art64?.length ?: 0)
        if (artKey != lastArtKey) {
            lastArtKey = artKey
            if (art64 != null) {
                try {
                    val bytes = android.util.Base64.decode(
                        art64, android.util.Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size)
                    if (bmp != null) musicArt.setImageBitmap(bmp)
                } catch (e: Exception) { }
            } else {
                musicArt.setImageResource(activity.resources.getIdentifier(
                    "cyberman_full", "drawable", activity.packageName))
            }
        }
    }

    // ---- Website Video (v2.1.9) ------------------------------------------
    private fun phoneVideoAction(arg: String) {
        bg("phoneVideo") {
            val msg = synchronized(commands) {
                commands.execute(ParsedCommand(Command.VIDEO, arg))
            }
            ui {
                if (!msg.isNullOrBlank()) toast(msg)
                handler.postDelayed({ if (visible) refreshMusic() }, 600)
            }
        }
    }

    private fun macVideoAction(action: String) {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        bg("macVideo") {
            val resp = MacCameraLanClient.videoMac(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, action)
            ui { toast(VideoText.macReply(resp)) }
        }
    }

    // ---- Mac -------------------------------------------------------------
    private fun macClient() =
        MacClient(prefs.macHost, prefs.macPort, prefs.macToken,
            prefs.macAgentTlsFingerprint)

    private fun refreshMac() {
        if (!prefs.isMacConfigured()) {
            macOk = false
            macState.text = "Not set up — add Mac address + token in Settings"
            updatePills()
            return
        }
        bg("macStatus") {
            val result = macClient().execute(
                MacCommandParser.MacAction.Status)
            val msg = (result as? MacResult.Text)?.message ?: ""
            ui {
                macOk = !msg.contains("unreachable") &&
                    !msg.contains("isn't set up") &&
                    !msg.contains("No Mac pairing")
                // Compact: battery line + host line if present.
                val lines = msg.lines().filter { it.isNotBlank() }
                macState.text = lines.take(3).joinToString("\n")
                    .ifBlank { "Mac status unknown" }
                updatePills()
            }
        }
    }

    private fun macLock() {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        bg("macLock") {
            val result = macClient().execute(
                MacCommandParser.MacAction.Lock)
            ui {
                toast((result as? MacResult.Text)?.message
                    ?: "Lock sent.")
                refreshMac()
            }
        }
    }

    private fun macScreenshot() {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        toast("Asking your Mac for a screenshot…")
        bg("macShot") {
            val result = macClient().execute(
                MacCommandParser.MacAction.Screenshot)
            ui {
                when (result) {
                    is MacResult.Photo -> showScreenshot(result.jpeg)
                    is MacResult.Text -> toast(result.message)
                }
            }
        }
    }

    private fun showScreenshot(jpeg: ByteArray) {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        if (bmp == null) {
            toast("Mac sent an unreadable screenshot.")
            return
        }
        val image = ImageView(activity).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        AlertDialog.Builder(activity)
            .setTitle("Mac screenshot")
            .setView(image)
            .setPositiveButton("Save .jpg") { _, _ ->
                saveJpeg(jpeg, "cyberman-mac")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun saveJpeg(jpeg: ByteArray, prefix: String) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date())
        saveJpegNamed(jpeg, "$prefix-$stamp.jpg")
    }

    private fun saveJpegNamed(jpeg: ByteArray, name: String) =
        saveBytesNamed(jpeg, name)

    /** Save alert bytes to Downloads; MIME follows the extension
     *  (.mp4 clips save as video/mp4, photos as images). */
    private fun saveBytesNamed(bytes: ByteArray, name: String) {
        bg("saveBytes") {
            val where = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE,
                            when {
                                name.lowercase(Locale.US)
                                    .endsWith(".mp4") -> "video/mp4"
                                name.lowercase(Locale.US)
                                    .endsWith(".png") -> "image/png"
                                else -> "image/jpeg"
                            })
                        put(MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = activity.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("no uri")
                    activity.contentResolver.openOutputStream(uri)
                        ?.use { it.write(bytes) }
                        ?: throw IllegalStateException("no stream")
                    "Downloads/$name"
                } else {
                    val dir = activity.getExternalFilesDir(
                        Environment.DIRECTORY_PICTURES)
                    val file = File(dir, name)
                    FileOutputStream(file).use { it.write(bytes) }
                    file.absolutePath
                }
            } catch (e: Exception) {
                null
            }
            ui {
                toast(if (where != null) "Saved $where"
                    else "Couldn't save that file.")
            }
        }
    }

    // ---- Server ----------------------------------------------------------
    private fun refreshServer() {
        bg("serverStatus") {
            val result = CybermanServerClient(
                prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken).statusText()
            ui {
                serverOk = result.contains("ONLINE")
                val lines = result.lines().filter { it.isNotBlank() }
                serverState.text = if (serverOk == true) {
                    lines.drop(1).take(3).joinToString("\n")
                        .ifBlank { "Online" }
                } else {
                    "Unreachable at ${prefs.serverHost}:${prefs.serverPort}" +
                        " — iPhone plugged in + jailbroken?"
                }
                updatePills()
            }
        }
    }

    private fun openBrowser(url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("No browser found to open $url")
        }
    }

    // ---- Cameras ---------------------------------------------------------
    private fun refreshCamera() {
        val status = SecurityCamera.status()
        phoneShort = status.shortLabel()
        if (::phoneCamState.isInitialized) {
            phoneCamState.text = phoneShort
            phoneCamState.setTextColor(
                if (status.armed && status.sessionRunning) okColor
                else if (status.armed || status.live) warnColor
                else textMuted)
        }
        if (::phoneCamDetails.isInitialized)
            phoneCamDetails.text = status.format()
        updatePhoneSensButtons()
        updatePhoneCaptureButtons()
    }

    /** Phone highlight from persisted prefs: every path that
     *  changes sensitivity (dashboard, Settings, phone API, arm)
     *  writes prefs, and prefs stays right even before the bridge
     *  restores the live value into SecurityCamera. */
    private fun updatePhoneSensButtons() {
        val current = prefs.cameraSensitivity
        for ((opt, b) in phoneSensBtns) {
            styleSeg(b,
                DashboardLogic.sensitivitySelected(current, opt), true)
        }
    }

    private fun setPhoneSensitivity(option: String) {
        val sens = Sensitivity.parseStrict(option) ?: return
        SecurityCamera.setSensitivity(activity, sens)
        toast("Phone camera sensitivity: $option")
        refreshCamera()
    }

    /** Phone capture highlight from persisted prefs (same reason
     *  as sensitivity: every path writes prefs). */
    private fun updatePhoneCaptureButtons() {
        val current = prefs.cameraCaptureMode
        for ((opt, b) in phoneCaptureBtns) {
            styleSeg(b,
                DashboardLogic.captureSelected(current, opt), true)
        }
    }

    private fun setPhoneCapture(option: String) {
        val mode = CaptureMode.parseStrict(option) ?: return
        SecurityCamera.setCaptureMode(activity, mode)
        toast(DashboardLogic.captureDescription("Phone camera", option))
        refreshCamera()
    }

    private fun updateMacCaptureButtons() {
        for ((opt, b) in macCaptureBtns) {
            styleSeg(b,
                DashboardLogic.captureSelected(macCamCaptureMode, opt),
                macCamReachable)
        }
    }

    private fun setMacCapture(option: String) {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        bg("macCamCapture") {
            val resp = MacCameraLanClient.setCaptureMode(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, option)
            ui {
                if (resp["ok"] == false) {
                    toast(resp["error"].asStr()
                        ?: "Mac camera error")
                } else {
                    val status = resp["macCamera"].asMap()
                    macCamCaptureMode = DashboardLogic
                        .normalizeCaptureMode(
                            status?.get("captureMode").asStr())
                        ?: option
                    macCamReachable = true
                    toast(DashboardLogic.captureDescription(
                        "Mac camera", option))
                    updateMacCaptureButtons()
                }
                refreshMacCamera()
            }
        }
    }

    private fun updateMacSensButtons() {
        for ((opt, b) in macSensBtns) {
            styleSeg(b,
                DashboardLogic.sensitivitySelected(
                    macCamSensitivity, opt),
                macCamReachable)
        }
    }

    private fun setMacSensitivity(option: String) {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        bg("macCamSensitivity") {
            val resp = MacCameraLanClient.setSensitivity(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, option)
            ui {
                if (resp["ok"] == false) {
                    toast(resp["error"].asStr()
                        ?: "Mac camera error")
                } else {
                    val status = resp["macCamera"].asMap()
                    macCamSensitivity = DashboardLogic
                        .normalizeSensitivity(
                            status?.get("sensitivity").asStr())
                        ?: option
                    macCamReachable = true
                    toast("Mac camera sensitivity: $option")
                    updateMacSensButtons()
                }
                refreshMacCamera()
            }
        }
    }

    private fun armPhone(front: Boolean) {
        if (!CameraCapture.hasPermission(activity)) {
            toast("Grant camera permission in Settings first.")
            return
        }
        val err = SecurityCamera.arm(activity, front)
        toast(err ?: "Phone camera arming (${if (front) "front" else "rear"})…")
        refreshCamera()
    }

    private fun liveView(front: Boolean) {
        if (!CameraCapture.hasPermission(activity)) {
            toast("Grant camera permission in Settings first.")
            return
        }
        val err = SecurityCamera.startLive(activity, front)
        if (err != null) {
            toast(err)
            return
        }
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setBackgroundColor(Color.BLACK)
            minimumHeight = dp(300)
        }
        val liveHandler = Handler(Looper.getMainLooper())
        var open = true
        val frameTicker = object : Runnable {
            override fun run() {
                if (!open) return
                val jpeg = SecurityCamera.frameJpeg()
                if (jpeg != null) {
                    val bmp = BitmapFactory.decodeByteArray(
                        jpeg, 0, jpeg.size)
                    if (bmp != null) image.setImageBitmap(bmp)
                }
                liveHandler.postDelayed(this, 400)
            }
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Phone camera — ${if (front) "front" else "rear"}")
            .setView(image)
            .setPositiveButton("Save .jpg") { _, _ ->
                SecurityCamera.frameJpeg()?.let {
                    saveJpeg(it, "cyberman-phone")
                } ?: toast("No frame yet.")
            }
            .setNegativeButton("Stop live") { _, _ ->
                SecurityCamera.stopLive()
            }
            .create()
        dialog.setOnDismissListener {
            open = false
            liveHandler.removeCallbacks(frameTicker)
            refreshCamera()
        }
        dialog.show()
        liveHandler.post(frameTicker)
    }

    private fun refreshMacCamera() {
        if (!prefs.isMacConfigured()) {
            macShort = "Mac: not set up"
            macCamState.text = macShort
            macCamDetails.text =
                "Set up Mac control in Settings first."
                macCamReachable = false
            updateMacCamButtons()
            return
        }
        bg("macCamStatus") {
            val resp = MacCameraLanClient.status(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint)
            ui {
                val status = resp["macCamera"].asMap()
                macCamArmed = status?.get("armed") as? Boolean
                macCamReachable = resp["ok"] != false
                if (macCamReachable) {
                    // Older CC without the field: no highlight,
                    // buttons still try (and error honestly).
                    macCamSensitivity = DashboardLogic
                        .normalizeSensitivity(
                            status?.get("sensitivity").asStr())
                    macCamCaptureMode = DashboardLogic
                        .normalizeCaptureMode(
                            status?.get("captureMode").asStr())
                }
                if (resp["ok"] == false) {
                    macShort = "Mac: unreachable"
                    macCamDetails.text =
                        resp["error"].asStr() ?: "Mac camera error"
                } else {
                    macShort = DashboardLogic
                        .macCameraShortLabel(status)
                    macCamDetails.text =
                        DashboardLogic.macCameraLabel(status)
                }
                macCamState.text = macShort
                macCamState.setTextColor(
                    if (macCamArmed == true && macCamReachable) okColor
                    else textMuted)
                        updateMacCamButtons()
            }
        }
    }

    private fun updateMacCamButtons() {
        if (!::macArmBtn.isInitialized) return
        fun state(b: Button, enabled: Boolean) {
            b.isEnabled = enabled
            b.alpha = if (enabled) 1f else 0.4f
        }
        val (arm, disarm, live) = DashboardLogic.macCamButtons(
            macCamReachable, macCamArmed)
        state(macArmBtn, arm)
        state(macDisarmBtn, disarm)
        state(macLiveBtn, live)
        updateMacSensButtons()
        updateMacCaptureButtons()
    }

    private fun setMacCameraArmed(target: Boolean) {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        macShort = "Mac: ${if (target) "arming" else "disarming"}…"
        macCamState.text = macShort
        bg("macCamArm") {
            val resp = MacCameraLanClient.setArmed(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, target)
            ui {
                when {
                    resp["ok"] == false -> toast(
                        resp["error"].asStr() ?: "Mac camera error")
                    else -> toast(
                        if (target) "Mac camera armed. Green light " +
                            "stays on; screen can sleep."
                        else "Mac camera disarmed.")
                }
                refreshMacCamera()
            }
        }
    }

    private fun macLiveView() {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setBackgroundColor(Color.BLACK)
            minimumHeight = dp(300)
        }
        val statusLine = text("Starting Mac camera…", 13.5f, textMuted)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(image); addView(statusLine)
        }
        var open = true
        var latest: ByteArray? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Mac camera — live")
            .setView(box)
            .setPositiveButton("Save .jpg") { _, _ ->
                latest?.let { saveJpeg(it, "cyberman-mac") }
                    ?: toast("No frame yet.")
            }
            .setNegativeButton("Stop live", null)
            .create()
        dialog.setOnDismissListener {
            open = false
            thread {
                MacCameraLanClient.setLiveView(
                    prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, false)
            }
            refreshMacCamera()
        }
        dialog.show()
        thread {
            val start = MacCameraLanClient.setLiveView(
                prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, true)
            if (start["ok"] == false) {
                handler.post {
                    if (open) statusLine.text =
                        start["error"].asStr()
                            ?: "Mac camera live view failed."
                }
                return@thread
            }
            while (open) {
                val resp = MacCameraLanClient.frame(
                    prefs.macHost, prefs.macToken, prefs.macTlsFingerprint)
                val b64 = resp["frameBase64"].asStr()
                if (b64 != null) {
                    val jpeg = try {
                        android.util.Base64.decode(
                            b64, android.util.Base64.DEFAULT)
                    } catch (e: Exception) { null }
                    if (jpeg != null) {
                        latest = jpeg
                        val bmp = BitmapFactory.decodeByteArray(
                            jpeg, 0, jpeg.size)
                        handler.post {
                            if (open && bmp != null) {
                                image.setImageBitmap(bmp)
                                statusLine.text =
                                    "Live · green light on while viewing"
                            }
                        }
                    }
                } else {
                    val err = resp["error"].asStr()
                    handler.post {
                        if (open) statusLine.text = err
                            ?: "Waiting for Mac camera frame…"
                    }
                }
                try { Thread.sleep(500) } catch (e: Exception) { }
            }
        }
    }

    // ---- Camera alerts (v2.1.4, video v2.1.8) ---------------------------
    /**
     * Mac alerts + phone-local alerts (filesDir/camera-alerts) are
     * primary; phone copies on CybermanServer merge in only when
     * the server answers and the local copy isn't already shown —
     * offline is silent. Auto-refresh at most once a minute while
     * visible; the Refresh button forces it. Recent alerts strip
     * at the bottom of the Security Cameras card shows the newest
     * few thumbnails (video tiles carry a ▶ badge); View all opens
     * the full history. Tap to enlarge/play + Save .jpg/.mp4.
     */
    private fun mergedAlerts(): List<CameraAlert> =
        CameraAlertsLogic.merge(macAlerts, serverAlerts, phoneAlerts)
    private fun refreshAlerts(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && macAlertsLoaded &&
            now - alertsLastFetchMs < 60_000) return
        alertsLastFetchMs = now
        if (!prefs.isMacConfigured()) {
            macAlertsLoaded = true
            macAlerts = emptyList()
            macAlertsError = "Set up Mac control in Settings."
            renderAlerts()
        } else {
            bg("alertsMac") {
                val resp = MacCameraLanClient.alerts(
                    prefs.macHost, prefs.macToken, prefs.macTlsFingerprint)
                ui {
                    macAlertsLoaded = true
                    if (resp["ok"] == false) {
                        macAlertsError = resp["error"].asStr()
                            ?: "Couldn't load Mac camera alerts."
                    } else {
                        macAlertsError = null
                        macAlerts = CameraAlertsLogic
                            .parseMacAlerts(resp)
                    }
                    renderAlerts()
                }
            }
        }
        // Phone-local alerts: primary for phone, no network.
        bg("alertsLocal") {
            val local = try {
                SecurityCamera.localAlerts(activity)
            } catch (e: Exception) {
                emptyList()
            }
            ui {
                if (CameraAlertsLogic.listKey(local) !=
                    CameraAlertsLogic.listKey(phoneAlerts)) {
                    phoneAlerts = local
                    renderAlerts()
                }
            }
        }
        // Server is optional: separate fetch so a sleeping iPhone
        // never delays Mac alerts, and failure changes nothing.
        bg("alertsServer") {
            val json = CybermanServerClient(
                prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken).filesJson()
            val parsed = json?.let {
                CameraAlertsLogic.parseServerAlerts(it)
            }
            if (parsed != null) {
                ui {
                    if (CameraAlertsLogic.listKey(parsed) !=
                        CameraAlertsLogic.listKey(serverAlerts)) {
                        serverAlerts = parsed
                        renderAlerts()
                    }
                }
            }
        }
    }

    private fun renderAlerts() {
        if (!::alertsState.isInitialized) return
        val merged = mergedAlerts()
        val now = System.currentTimeMillis()
        alertsState.text = when {
            !macAlertsLoaded && merged.isEmpty() ->
                "Loading Mac camera alerts…"
            macAlertsError != null && merged.isEmpty() -> macAlertsError!!
            merged.isEmpty() -> "No alerts yet."
            else -> buildString {
                append(merged.size)
                    .append(if (merged.size == 1) " alert" else " alerts")
                if (macAlertsError != null)
                    append(" · ⚠ ").append(macAlertsError)
            }
        }
        alertsState.setTextColor(
            if (macAlertsError != null && merged.isEmpty()) errColor
            else textMuted)
        if (::alertsViewAllBtn.isInitialized) {
            alertsViewAllBtn.text =
                if (merged.isEmpty()) "View all"
                else "View all (${merged.size})"
        }
        val key = CameraAlertsLogic.listKey(merged)
        if (key == alertsRenderedKey) return
        alertsRenderedKey = key
        // Strip: newest few, fixed-width cells, sideways scroll.
        alertsStrip.removeAllViews()
        for (alert in CameraAlertsLogic.recentAlerts(merged)) {
            alertsStrip.addView(alertThumbCell(alert, now, dp(104)))
        }
        // Keep an open View all dialog in sync with fresh data.
        allAlertsBox?.let { fillAllAlerts(it, merged, now) }
    }

    /** View all: full alert history dialog, tap to enlarge/save. */
    private fun showAllAlerts() {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val merged = mergedAlerts()
        fillAllAlerts(box, merged, System.currentTimeMillis())
        allAlertsBox = box
        AlertDialog.Builder(activity)
            .setTitle("All camera alerts")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Refresh") { _, _ ->
                // Dialog stays open; renderAlerts refills it when
                // the fresh list lands. Reopen if it was dismissed
                // by the button — so keep a handle and reshow.
                refreshAlerts(force = true)
                showAllAlerts()
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener {
                if (allAlertsBox === box) allAlertsBox = null
            }
            .show()
        // Fetch fresh in the background too (throttled to 1/min).
        refreshAlerts()
    }

    private fun fillAllAlerts(box: LinearLayout,
                              merged: List<CameraAlert>, now: Long) {
        box.removeAllViews()
        val history = CameraAlertsLogic.historyAlerts(merged)
        box.addView(text(when {
            !macAlertsLoaded && history.isEmpty() ->
                "Loading Mac camera alerts…"
            macAlertsError != null && history.isEmpty() ->
                macAlertsError!!
            history.isEmpty() ->
                "No camera alerts yet. Arm a camera and motion " +
                    "photos/clips will show here."
            else -> buildString {
                append(history.size)
                    .append(if (history.size == 1) " alert" else " alerts")
                append(" · tap an alert to enlarge/play + save")
                if (phoneAlerts.isNotEmpty())
                    append("\nIncludes phone alerts saved on this phone")
                if (serverAlerts.isNotEmpty())
                    append("\nIncludes phone alerts from CybermanServer")
                if (macAlertsError != null)
                    append("\n⚠ ").append(macAlertsError)
            }
        }, 14f,
            if (macAlertsError != null && history.isEmpty()) errColor
            else textMuted))
        var row: LinearLayout? = null
        history.forEachIndexed { index, alert ->
            if (index % 3 == 0) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                box.addView(row)
            }
            row?.addView(alertThumbCell(alert, now, null))
        }
        // Pad a short last row so cells keep equal width.
        val remainder = history.size % 3
        if (remainder != 0) {
            repeat(3 - remainder) {
                row?.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, dp(1), 1f)
                })
            }
        }
    }

    /**
     * One thumbnail cell. [fixedWidthPx] set for the card strip;
     * null = equal-weight cell in the View all grid.
     */
    private fun alertThumbCell(alert: CameraAlert, now: Long,
                               fixedWidthPx: Int?): LinearLayout {
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(insetBg, 12, cardBorder)
            contentDescription = "Camera alert ${alert.name}" +
                if (alert.isVideo) " (video)" else ""
            tag = alert.thumbCacheKey
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(84))
        }
        val frame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(image)
            // Video tiles: ▶ badge + duration over the thumbnail.
            CameraAlertsLogic.videoBadge(alert)?.let { badge ->
                addView(text(badge, 12f, Color.WHITE, bold = true).apply {
                    background = rounded(
                        Color.parseColor("#B3000000"), 999)
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.START
                    ).apply { leftMargin = dp(6); bottomMargin = dp(6) }
                })
            }
        }
        val cell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = if (fixedWidthPx != null) {
                LinearLayout.LayoutParams(
                    fixedWidthPx,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8); topMargin = dp(8) }
            } else {
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { rightMargin = dp(6) }
            }
            addView(frame)
            addView(text(
                "${alert.sourceLabel} · " +
                    CameraAlertsLogic.timeLabel(alert.timeUnixMs, now),
                11f, textHint).apply {
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            setOnClickListener { openAlert(alert) }
        }
        val cached = alertCache.get(alert.thumbCacheKey)
            ?: if (!alert.isVideo) alertCache.get(alert.cacheKey) else null
        if (cached != null) {
            decodeThumb(cached)?.let { image.setImageBitmap(it) }
        } else {
            // One fetch per alert even when strip + dialog both
            // show it; every waiting cell gets the bitmap.
            val first = synchronized(pendingThumbs) {
                val waiting = pendingThumbs.getOrPut(alert.thumbCacheKey) {
                    mutableListOf()
                }
                waiting.add(image)
                waiting.size == 1
            }
            if (first) thumbPool.execute {
                val bytes = fetchAlertThumb(alert)
                if (bytes != null) {
                    alertCache.put(alert.thumbCacheKey, bytes)
                }
                val bmp = bytes?.let { decodeThumb(it) }
                ui {
                    val waiting = synchronized(pendingThumbs) {
                        pendingThumbs.remove(alert.thumbCacheKey)
                    }.orEmpty()
                    if (bmp != null) for (view in waiting) {
                        if (view.tag == alert.thumbCacheKey)
                            view.setImageBitmap(bmp)
                    }
                }
            }
        }
        return cell
    }

    /** Downsampled decode for grid thumbnails (~256px). */
    private fun decodeThumb(bytes: ByteArray):
            android.graphics.Bitmap? = try {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 256 &&
            bounds.outHeight / (sample * 2) >= 192) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Exception) {
        null
    }

    /**
     * Blocking fetch of one named alert file's bytes from wherever
     * the alert lives (phone-local file, CybermanServer, or CC LAN
     * imageBase64). Null on any failure. Caps follow the file type.
     */
    private fun fetchAlertFileBytes(alert: CameraAlert,
                                    name: String): ByteArray? {
        val cap = CameraAlertsLogic.localAlertCapBytes(name)
        if (alert.fromPhoneLocal) {
            val safe = CameraAlertsLogic.validLocalAlertName(name)
                ?: return null
            val file = File(SecurityCamera.alertsDir(activity), safe)
            if (!file.isFile || file.length() > cap) return null
            return try {
                file.readBytes().takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                null
            }
        }
        if (alert.fromServer) {
            return CybermanServerClient(
                prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
                .fetchFileBytes(name, maxBytes = cap.toInt())
        }
        if (!prefs.isMacConfigured()) return null
        val resp = MacCameraLanClient.alertImage(
            prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, name)
        val b64 = CameraAlertsLogic.parseAlertImage(resp)
            ?: return null
        return decodeBase64Capped(b64, cap)
    }

    private fun decodeBase64Capped(b64: String, cap: Long): ByteArray? {
        // Base64 inflates by 4/3; reject before decoding huge strings.
        if (b64.length > cap / 3 * 4 + 1024) return null
        return try {
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                .takeIf { it.isNotEmpty() && it.size <= cap }
        } catch (e: Exception) {
            null
        }
    }

    /** Thumbnail bytes: the paired/-thumb jpg for video, the photo
     *  itself for photo alerts. */
    private fun fetchAlertThumb(alert: CameraAlert): ByteArray? {
        val name = if (alert.isVideo) {
            alert.thumbnailName ?: return null
        } else alert.name
        return fetchAlertFileBytes(alert, name)
    }

    /** Full photo bytes for the enlarged view. */
    private fun fetchAlertImage(alert: CameraAlert): ByteArray? =
        fetchAlertFileBytes(alert, alert.name)

    /**
     * Clip bytes for playback/save: phone-local file direct,
     * CybermanServer download, or CC LAN videoBase64.
     */
    private fun fetchAlertVideo(alert: CameraAlert): ByteArray? {
        if (alert.fromPhoneLocal || alert.fromServer) {
            return fetchAlertFileBytes(alert, alert.name)
        }
        if (!prefs.isMacConfigured()) return null
        val resp = MacCameraLanClient.alertVideo(
            prefs.macHost, prefs.macToken, prefs.macTlsFingerprint, alert.name)
        val b64 = CameraAlertsLogic.parseAlertVideo(resp)
            ?: return null
        return decodeBase64Capped(
            b64, CameraAlertsLogic.localAlertCapBytes(alert.name))
    }

    /**
     * Enlarged alert view (v2.1.6) with Previous/Next through the
     * full loaded history list (newest first; Previous = newer,
     * Next = older), whether opened from the Recent strip or the
     * View all grid. Counter shows position; buttons disable at
     * the ends (no wrap); caption/title/Save (.jpg/.mp4) follow the
     * current alert; video plays in a VideoView with controls;
     * swipe left/right on the photo/caption also navigates.
     */
    /**
     * Blocking delete routed by source (v2.3.2). Null = deleted
     * (or already gone); else a user-facing error. Paired-variant
     * 404s are fine; auth/lockout/unreachable are reported.
     */
    private fun deleteAlertEverywhere(alert: CameraAlert): String? {
        if (alert.fromPhoneLocal) {
            val result = SecurityCamera
                .deleteLocalAlert(activity, alert.name)
                ?: return "Couldn't delete that alert."
            return if (result.failed.isEmpty()) null
                else "Couldn't delete: " +
                    result.failed.joinToString(", ")
        }
        val names = CameraAlertsLogic.remoteDeleteNames(alert)
        if (names.isEmpty()) return "Invalid alert name."
        if (alert.fromServer) {
            val client = CybermanServerClient(
                prefs.serverHost, prefs.serverPort,
                prefs.serverTlsFingerprint, prefs.serverToken)
            var mainGone = false
            for ((i, name) in names.withIndex()) {
                when (val code = client.deleteFile(name)) {
                    200 -> if (i == 0) mainGone = true
                    404 -> if (i == 0) mainGone = true
                    401, 403 -> return "CybermanServer rejected " +
                        "the token (HTTP $code) — check Settings."
                    429 -> return "CybermanServer locked out " +
                        "requests (HTTP 429) — wait a minute."
                    -1 -> return "Couldn't reach CybermanServer " +
                        "to delete — is it paired and online?"
                    else -> if (i == 0) return "CybermanServer " +
                        "answered HTTP $code on delete."
                }
            }
            return if (mainGone) null
                else "Couldn't delete that alert from CybermanServer."
        }
        if (!prefs.isMacConfigured()) {
            return "Set up Mac control in Settings first."
        }
        val resp = MacCameraLanClient.deleteAlert(
            prefs.macHost, prefs.macToken,
            prefs.macTlsFingerprint, alert)
        return if (resp["ok"] == true) null
            else resp["error"].asStr()
                ?: "Command Center couldn't delete that alert."
    }

    private fun openAlert(alert: CameraAlert) {
        val merged = CameraAlertsLogic.historyAlerts(
            mergedAlerts())
        val list = if (merged.any { it.cacheKey == alert.cacheKey })
            merged else listOf(alert)
        val start = list.indexOfFirst {
            it.cacheKey == alert.cacheKey
        }.coerceAtLeast(0)
        showAlertViewer(list, start)
    }

    private fun showAlertViewer(list: List<CameraAlert>, start: Int) {
        var index = start
        var currentBytes: ByteArray? = null
        var requestToken = 0
        val image = ImageView(activity).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            minimumHeight = dp(260)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val video = VideoView(activity).apply {
            setBackgroundColor(Color.BLACK)
            minimumHeight = dp(260)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        }
        val mediaFrame = FrameLayout(activity).apply {
            addView(image)
            addView(video)
        }
        val caption = text("", 13f, textMuted).apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        val counter = text("", 14f, textMain, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        lateinit var prevBtn: Button
        lateinit var nextBtn: Button
        lateinit var deleteBtn: Button
        lateinit var dialog: AlertDialog
        var cacheFile: File? = null

        fun stopPlayback() {
            try {
                if (video.isPlaying) video.pause()
                video.stopPlayback()
            } catch (e: Exception) { }
        }

        fun playVideo(alert: CameraAlert, bytes: ByteArray) {
            // VideoView needs a file/URI: stage bytes in cacheDir.
            // Phone-local clips play straight from their real file.
            val file = if (alert.fromPhoneLocal) {
                val safe = CameraAlertsLogic
                    .validLocalAlertName(alert.name)
                safe?.let {
                    File(SecurityCamera.alertsDir(activity), it)
                }?.takeIf { it.isFile }
            } else null
            val playFile = file ?: try {
                val dir = File(activity.cacheDir, "alert-clips")
                    .apply { mkdirs() }
                File(dir, CameraAlertsLogic.saveName(alert)).apply {
                    writeBytes(bytes)
                }.also { cacheFile = it }
            } catch (e: Exception) {
                null
            }
            if (playFile == null) {
                caption.text = "Couldn't stage that clip for " +
                    "playback.\n${alert.name}"
                return
            }
            image.visibility = View.GONE
            video.visibility = View.VISIBLE
            val controller = MediaController(activity)
            controller.setAnchorView(video)
            video.setMediaController(controller)
            video.setOnErrorListener { _, _, _ ->
                caption.text = "Couldn't play that clip on this " +
                    "phone.\n${alert.name}"
                true
            }
            video.setVideoPath(playFile.absolutePath)
            video.requestFocus()
            video.start()
        }

        fun showPhoto(alert: CameraAlert, bytes: ByteArray) {
            stopPlayback()
            video.visibility = View.GONE
            image.visibility = View.VISIBLE
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?.let { image.setImageBitmap(it) }
            caption.text = "${CameraAlertsLogic.subtitle(
                alert, System.currentTimeMillis())}\n${alert.name}"
        }

        fun show(i: Int) {
            stopPlayback()
            index = i
            val alert = list[index]
            val now = System.currentTimeMillis()
            dialog.setTitle("${alert.sourceLabel} camera alert" +
                if (alert.isVideo) " (video)" else "")
            caption.text = "${CameraAlertsLogic.subtitle(alert, now)}\n${alert.name}"
            counter.text = CameraAlertsLogic.counterLabel(index, list.size)
            prevBtn.isEnabled =
                CameraAlertsLogic.navTarget(index, -1, list.size) != null
            nextBtn.isEnabled =
                CameraAlertsLogic.navTarget(index, 1, list.size) != null
            prevBtn.alpha = if (prevBtn.isEnabled) 1f else 0.35f
            nextBtn.alpha = if (nextBtn.isEnabled) 1f else 0.35f
            // Delete (v2.3.2) for every source: phone-local files,
            // Mac-local via CC LAN, server via DELETE /api/files.
            deleteBtn.visibility = View.VISIBLE
            // Save button follows the current alert type.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.text =
                if (alert.isVideo) "Save .mp4" else "Save .jpg"
            val token = ++requestToken
            currentBytes = null
            if (alert.isVideo) {
                // Show the thumbnail while the clip loads.
                video.visibility = View.GONE
                image.visibility = View.VISIBLE
                alertCache.get(alert.thumbCacheKey)?.let { thumb ->
                    BitmapFactory.decodeByteArray(thumb, 0, thumb.size)
                        ?.let { image.setImageBitmap(it) }
                }
                caption.text = "Loading alert clip…\n${alert.name}"
                thread(name = "alert-clip", isDaemon = true) {
                    val bytes = fetchAlertVideo(alert)
                    ui {
                        if (token != requestToken) return@ui
                        if (bytes != null) {
                            currentBytes = bytes
                            caption.text = "${CameraAlertsLogic.subtitle(
                                alert, System.currentTimeMillis())}" +
                                "\n${alert.name}"
                            playVideo(alert, bytes)
                        } else {
                            caption.text = "Couldn't load that alert " +
                                "clip — is " +
                                when {
                                    alert.fromPhoneLocal ->
                                        "the clip still on this phone?"
                                    alert.fromServer ->
                                        "CybermanServer reachable?"
                                    else -> "Command Center reachable?"
                                } + "\n${alert.name}"
                        }
                    }
                }
            } else {
                val cached = alertCache.get(alert.cacheKey)
                    ?: alertCache.get(alert.thumbCacheKey)
                if (cached != null) {
                    currentBytes = cached
                    showPhoto(alert, cached)
                } else {
                    caption.text = "Loading alert photo…\n${alert.name}"
                    bg("alertOpen") {
                        val bytes = fetchAlertImage(alert)
                        if (bytes != null) {
                            alertCache.put(alert.cacheKey, bytes)
                        }
                        ui {
                            if (token != requestToken) return@ui
                            if (bytes != null) {
                                currentBytes = bytes
                                showPhoto(alert, bytes)
                            } else {
                                caption.text = "Couldn't load that " +
                                    "alert photo — is " +
                                    when {
                                        alert.fromPhoneLocal ->
                                            "the photo still on this phone?"
                                        alert.fromServer ->
                                            "CybermanServer reachable?"
                                        else ->
                                            "Command Center reachable?"
                                    } + "\n${alert.name}"
                            }
                        }
                    }
                }
            }
            // Prefetch neighbor thumbnails/photos (not whole clips)
            // so Previous/Next feels instant.
            for (d in listOf(-1, 1)) {
                val n = CameraAlertsLogic.navTarget(index, d, list.size)
                    ?: continue
                val neighbor = list[n]
                if (alertCache.get(neighbor.thumbCacheKey) == null &&
                    alertCache.get(neighbor.cacheKey) == null) {
                    thumbPool.execute {
                        fetchAlertThumb(neighbor)?.let {
                            alertCache.put(neighbor.thumbCacheKey, it)
                        }
                    }
                }
            }
        }
        fun nav(delta: Int) {
            CameraAlertsLogic.navTarget(index, delta, list.size)
                ?.let { show(it) }
        }
        prevBtn = btn("← Previous") { nav(-1) }
        nextBtn = btn("Next →") { nav(1) }
        val navRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), 0)
            addView(prevBtn); addView(counter); addView(nextBtn)
        }
        // Delete this alert (v2.3.1 phone, v2.3.2 Mac/server):
        // confirm naming the source, delete paired files wherever
        // they live, refresh, close viewer (its list is stale).
        deleteBtn = btn("Delete alert") {
            val alert = list[index]
            val where = CameraAlertsLogic.deleteSourceLabel(alert)
            AlertDialog.Builder(activity)
                .setTitle("Delete this ${alert.sourceLabel} alert?")
                .setMessage(
                    "${alert.name}\n\nThe photo, video and " +
                        "thumbnail files for this alert will be " +
                        "deleted from $where. This can't be undone.")
                .setPositiveButton("Delete") { _, _ ->
                    stopPlayback()
                    bg("alertDelete") {
                        val error = deleteAlertEverywhere(alert)
                        ui {
                            if (error != null) {
                                toast(error)
                            } else {
                                alertCache.remove(alert.cacheKey)
                                alertCache.remove(alert.thumbCacheKey)
                                macAlerts = macAlerts.filterNot {
                                    it.cacheKey == alert.cacheKey }
                                serverAlerts = serverAlerts.filterNot {
                                    it.cacheKey == alert.cacheKey }
                                phoneAlerts = phoneAlerts.filterNot {
                                    it.cacheKey == alert.cacheKey }
                                renderAlerts()
                                toast("Alert deleted.")
                                dialog.dismiss()
                                refreshAlerts(force = true)
                            }
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }.apply {
            setTextColor(errColor)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        }
        var downX = 0f
        val swipe = View.OnTouchListener { _, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x; true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = event.x - downX
                    when {
                        dx > dp(64) -> { nav(-1); true }
                        dx < -dp(64) -> { nav(1); true }
                        else -> false
                    }
                }
                else -> false
            }
        }
        image.setOnTouchListener(swipe)
        // VideoView keeps its own touches for the media controller;
        // swipe nav lives on the photo + caption area.
        caption.setOnTouchListener(swipe)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(mediaFrame); addView(caption); addView(navRow)
            addView(deleteBtn)
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("Camera alert")
            .setView(box)
            .setPositiveButton("Save .jpg") { _, _ ->
                val bytes = currentBytes
                val alert = list[index]
                if (bytes != null) saveBytesNamed(
                    bytes, CameraAlertsLogic.saveName(alert))
                else toast("That alert is still loading.")
            }
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnDismissListener {
            requestToken++
            stopPlayback()
            try { cacheFile?.delete() } catch (e: Exception) { }
        }
        dialog.show()
        show(start)
    }
    // ---- Texts -----------------------------------------------------------
    private fun openTexts() {
        if (!SmsStore.canRead(activity)) {
            toast("Grant SMS access in Settings first. " +
                SmsStore.permissionHint())
            return
        }
        bg("texts") {
            val items = SmsStore.latestInbox(activity, 10)
            ui { showTexts(items) }
        }
    }

    private fun showTexts(items: List<SmsItem>) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        // Compose fields first so per-message Reply can fill them;
        // they are added to the layout after the message list.
        val toField = EditText(activity).apply {
            hint = "To: name or number"
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(textMain); setHintTextColor(textHint)
        }
        val msgField = EditText(activity).apply {
            hint = "Message"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(textMain); setHintTextColor(textHint)
        }
        // Exact reply target (real address) held apart from the
        // displayed masked/name label in toField.
        var replyTarget: SmsCandidate? = null
        var replyLabel = ""
        val replyBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val replyBarText = text("", 14f, accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun clearReply() {
            replyTarget = null; replyLabel = ""
            replyBar.visibility = View.GONE
            toField.setText(""); toField.hint = "To: name or number"
            msgField.hint = "Message"
        }
        replyBar.addView(replyBarText)
        replyBar.addView(btn("Clear") { clearReply() })
        toField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {
                // Manual edit drops the exact reply target: never
                // send to a hidden address the label no longer shows.
                if (replyTarget != null && c.toString() != replyLabel) {
                    replyTarget = null; replyLabel = ""
                    replyBar.visibility = View.GONE
                    msgField.hint = "Message"
                }
            }
            override fun afterTextChanged(e: Editable?) {}
        })
        val scroll = ScrollView(activity)
        if (items.isEmpty()) {
            container.addView(text("No texts found.", 15f, textMuted))
        }
        for (item in items) {
            container.addView(text(
                "${item.senderLabel} · ${item.timeLabel}",
                13f, accent, bold = true))
            container.addView(text(item.body, 15f, textMain))
            val reason = SmsReply.disabledReason(item.address)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            row.addView(btn("Reply") {
                if (reason == null) {
                    replyTarget = SmsCandidate(item.senderLabel, item.address)
                    replyLabel = item.senderLabel
                    toField.setText(replyLabel)
                    msgField.hint = "Reply to ${item.senderLabel}"
                    replyBarText.text = "Replying to ${item.senderLabel}"
                    replyBar.visibility = View.VISIBLE
                    msgField.requestFocus()
                    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                }
            }.apply {
                isEnabled = reason == null
                alpha = if (reason == null) 1f else 0.45f
            })
            if (reason != null) {
                row.addView(text(reason, 13f, textMuted).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { leftMargin = dp(10) }
                })
            }
            container.addView(row)
        }
        container.addView(replyBar)
        container.addView(toField)
        container.addView(msgField)
        scroll.addView(container)
        AlertDialog.Builder(activity)
            .setTitle("Texts")
            .setView(scroll)
            .setPositiveButton("Send…") { _, _ ->
                val to = toField.text.toString().trim()
                val msg = msgField.text.toString().trim()
                val exact = replyTarget
                if (msg.isEmpty() || (exact == null && to.isEmpty())) {
                    toast("Fill in who it's to and the message.")
                } else if (exact != null) {
                    // Explicit confirmation, exact sender address.
                    confirmText(exact, msg)
                } else {
                    resolveAndConfirmText(to, msg)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun resolveAndConfirmText(to: String, msg: String) {
        bg("resolveText") {
            val digits = SmsText.digits(to)
            val looksLikeNumber = digits.length >= 7 &&
                to.all { it.isDigit() || it in "+()-. " }
            val contacts = SmsStore.contacts(activity)
            ui {
                if (looksLikeNumber) {
                    val found = contacts.firstOrNull {
                        SmsText.sameNumber(it.number, to)
                    }
                    confirmText(found ?: SmsCandidate(
                        SmsStore.nameFor(activity, to), to), msg)
                    return@ui
                }
                when (val r = ContactMatcher.resolve(contacts, to)) {
                    is ContactMatcher.Resolution.One ->
                        confirmText(r.candidate, msg)
                    is ContactMatcher.Resolution.Ambiguous -> {
                        val labels = r.candidates.map {
                            "${it.name} (${it.masked})"
                        }.toTypedArray()
                        AlertDialog.Builder(activity)
                            .setTitle("Which ${to}?")
                            .setItems(labels) { _, which ->
                                confirmText(r.candidates[which], msg)
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    ContactMatcher.Resolution.None -> toast(
                        if (!SmsStore.canContacts(activity))
                            "Contacts access isn't granted — use a number."
                        else "No contact matching \"$to\".")
                }
            }
        }
    }

    private fun confirmText(candidate: SmsCandidate, msg: String) {
        AlertDialog.Builder(activity)
            .setTitle("Send text?")
            .setMessage("To ${candidate.name} (${candidate.masked}):\n\n$msg")
            .setPositiveButton("Send") { _, _ ->
                bg("sendText") {
                    val parts = try {
                        SmsStore.send(activity, candidate, msg)
                    } catch (e: Exception) {
                        -1
                    }
                    ui {
                        toast(when {
                            parts > 0 -> "📱 Text sent to ${candidate.name}."
                            parts == 0 -> "Text couldn't be sent — " +
                                "check SMS permission in Settings."
                            else -> "Text failed to send."
                        })
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Clipboard -------------------------------------------------------
    private fun openClips() {
        val entries = try {
            ClipHistoryStore.load(activity)
        } catch (e: Exception) {
            emptyList()
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val search = EditText(activity).apply {
            hint = "Search clips…"
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(textMain); setHintTextColor(textHint)
        }
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun render(query: String) {
            listBox.removeAllViews()
            val shown = if (query.isBlank()) {
                entries.mapIndexed { i, e -> (i + 1) to e }
            } else {
                ClipHistoryLogic.search(entries, query)
            }
            if (shown.isEmpty()) {
                listBox.addView(text(
                    if (entries.isEmpty())
                        "No clips yet — clips Cyberman touches land here."
                    else "No clips match \"$query\".",
                    15f, textMuted))
                return
            }
            for ((number, entry) in shown.take(50)) {
                listBox.addView(Button(activity).apply {
                    text = "$number. ${ClipHistoryLogic.preview(entry.text)}"
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(silver)
                    background = rounded(insetBg, 12, cardBorder)
                    minHeight = dp(48)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        // PhoneClipboard.set blocks on a latch posted to
                        // the main thread — must run off-UI.
                        bg("clipRestore") {
                            val ok = PhoneClipboard.set(activity, entry.text)
                            if (ok) {
                                ClipHistoryStore.record(
                                    activity, entry.text, ClipSource.PHONE)
                            }
                            ui {
                                toast(if (ok)
                                    "📋 Restored to phone clipboard."
                                else "Couldn't set the clipboard.")
                            }
                        }
                    }
                })
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                render(s?.toString()?.trim() ?: "")
            }
            override fun beforeTextChanged(
                s: CharSequence?, a: Int, b: Int, c: Int) { }
            override fun onTextChanged(
                s: CharSequence?, a: Int, b: Int, c: Int) { }
        })
        container.addView(search)
        container.addView(listBox)
        render("")
        AlertDialog.Builder(activity)
            .setTitle("Clipboard time machine")
            .setView(ScrollView(activity).apply { addView(container) })
            .setNegativeButton("Close", null)
            .show()
    }

    // ---- Spark -----------------------------------------------------------
    private fun sendSpark() {
        val message = sparkInput.text.toString().trim()
        if (message.isEmpty()) return
        val topic = prefs.relayTopic
        if (topic.isBlank() || !RelayTopic.isValid(topic)) {
            toast("Set up Talk to Spark in Settings first " +
                "(create a relay topic).")
            return
        }
        sparkInput.setText("")
        sparkReply.visibility = View.VISIBLE
        sparkReply.text = "✨ Sent to Spark — waiting for the reply…"
        val id = RelayCodec.newId()
        val sinceSec = System.currentTimeMillis() / 1000 - 5
        bg("spark") {
            val client = RelayClient(topic)
            if (!client.sendToSpark(message, id)) {
                ui {
                    sparkReply.text =
                        "⚠️ Couldn't reach the Spark relay. Check Wi-Fi."
                }
                return@bg
            }
            val deadline = System.currentTimeMillis() + 120_000
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(4_000)
                val replies = client.pollReplies(sinceSec) ?: continue
                val match = replies.map { it.second }
                    .firstOrNull { it.id == id }
                if (match != null) {
                    ui { sparkReply.text = "✨ Spark: ${match.text}" }
                    return@bg
                }
            }
            ui {
                sparkReply.text = "✨ No reply yet — Spark may answer " +
                    "on your watch instead. Try again in a minute."
            }
        }
    }
}
