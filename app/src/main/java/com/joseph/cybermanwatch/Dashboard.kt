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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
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

    fun current(activity: Activity): String = try {
        val info = activity.packageManager
            .getPackageInfo(activity.packageName, 0)
        format(info.versionName, info.longVersionCode)
    } catch (e: Exception) {
        format(null, 0)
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

    fun macCameraLabel(status: Map<String, Any?>?): String {
        if (status == null) return "Mac camera: Command Center unreachable"
        val armed = status["armed"] == true
        val alerts = status["alertCount"].asInt() ?: 0
        val err = status["lastError"].asStr()
        return buildString {
            append("Mac camera: ").append(if (armed) "ARMED" else "Off")
            append(" · alerts ").append(alerts)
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
    private lateinit var volumeSeek: SeekBar
    private var volumeFromUser = false
    private lateinit var macState: TextView
    private lateinit var serverState: TextView
    private lateinit var cameraState: TextView
    private lateinit var macCamState: TextView
    private lateinit var macArmBtn: Button
    private lateinit var macDisarmBtn: Button
    private lateinit var macLiveBtn: Button
    private var macCamReachable = false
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
                        prefs.serverHost, prefs.serverPort)
                        .browserUrl("/files/"))
                },
                btn("Lights") {
                    openBrowser(CybermanServerClient(
                        prefs.serverHost, prefs.serverPort)
                        .browserUrl("/lights/"))
                }
            ))
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = 0
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(7)
        })
        root.addView(macServer)

        // Security cameras.
        cameraState = text("Checking…", 14f, errColor)
        root.addView(card("Security Cameras", cameraState) {
            addView(text("Phone camera", 15.5f, textMain, bold = true))
            addView(text("Motion alerts to watch", 13.5f, textMuted))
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
            macCamState = text("Mac camera: checking…", 14.5f, textMuted)
            addView(macCamState)
            addView(text("Mac camera", 15.5f, textMain, bold = true))
            macArmBtn = btn("Arm Mac", primary = true) {
                setMacCameraArmed(true) }
            macDisarmBtn = btn("Disarm Mac") { setMacCameraArmed(false) }
            macLiveBtn = btn("Live view") { macLiveView() }
            addView(flow(macArmBtn, macDisarmBtn, macLiveBtn))
            updateMacCamButtons()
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

    // ---- Mac -------------------------------------------------------------
    private fun macClient() =
        MacClient(prefs.macHost, prefs.macPort, prefs.macToken)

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
        val name = "$prefix-$stamp.jpg"
        bg("saveJpeg") {
            val where = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = activity.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("no uri")
                    activity.contentResolver.openOutputStream(uri)
                        ?.use { it.write(jpeg) }
                        ?: throw IllegalStateException("no stream")
                    "Downloads/$name"
                } else {
                    val dir = activity.getExternalFilesDir(
                        Environment.DIRECTORY_PICTURES)
                    val file = File(dir, name)
                    FileOutputStream(file).use { it.write(jpeg) }
                    file.absolutePath
                }
            } catch (e: Exception) {
                null
            }
            ui {
                toast(if (where != null) "Saved $where"
                    else "Couldn't save the photo.")
            }
        }
    }

    // ---- Server ----------------------------------------------------------
    private fun refreshServer() {
        bg("serverStatus") {
            val result = CybermanServerClient(
                prefs.serverHost, prefs.serverPort).statusText()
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
        cameraState.text = status.format()
        cameraState.setTextColor(
            if (status.armed && status.sessionRunning) okColor
            else if (status.armed) warnColor else errColor)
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
            macCamState.text =
                "Mac camera: set up Mac control in Settings first"
            macCamReachable = false
            updateMacCamButtons()
            return
        }
        bg("macCamStatus") {
            val resp = MacCameraLanClient.status(
                prefs.macHost, prefs.macToken)
            ui {
                val status = resp["macCamera"].asMap()
                macCamArmed = status?.get("armed") as? Boolean
                macCamReachable = resp["ok"] != false
                macCamState.text = if (resp["ok"] == false)
                    "Mac camera: ${resp["error"].asStr() ?: "error"}"
                else DashboardLogic.macCameraLabel(status)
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
    }

    private fun setMacCameraArmed(target: Boolean) {
        if (!prefs.isMacConfigured()) {
            toast("Set up Mac control in Settings first.")
            return
        }
        macCamState.text = "Mac camera: ${if (target) "arming" else "disarming"}…"
        bg("macCamArm") {
            val resp = MacCameraLanClient.setArmed(
                prefs.macHost, prefs.macToken, target)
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
                MacCameraLanClient.setPreview(
                    prefs.macHost, prefs.macToken, false)
            }
            refreshMacCamera()
        }
        dialog.show()
        thread {
            val start = MacCameraLanClient.setPreview(
                prefs.macHost, prefs.macToken, true)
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
                    prefs.macHost, prefs.macToken)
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
        if (items.isEmpty()) {
            container.addView(text("No texts found.", 15f, textMuted))
        }
        for (item in items) {
            container.addView(text(
                "${item.senderLabel} · ${item.timeLabel}",
                13f, accent, bold = true))
            container.addView(text(item.body, 15f, textMain).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            })
        }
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
        container.addView(toField)
        container.addView(msgField)
        val scroll = ScrollView(activity).apply { addView(container) }
        AlertDialog.Builder(activity)
            .setTitle("Texts")
            .setView(scroll)
            .setPositiveButton("Send…") { _, _ ->
                val to = toField.text.toString().trim()
                val msg = msgField.text.toString().trim()
                if (to.isEmpty() || msg.isEmpty()) {
                    toast("Fill in who it's to and the message.")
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
