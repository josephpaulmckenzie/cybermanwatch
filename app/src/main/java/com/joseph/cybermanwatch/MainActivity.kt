package com.joseph.cybermanwatch

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Settings / setup screen.
 *
 * v1.5.0: visual redesign only — dark Cyberman-inspired theme (deep
 * charcoal-navy, silver, teal-cyan glow accent), header with live status
 * pills, and section cards. Every control, handler, label meaning and
 * flow is unchanged from v1.4.2; only how it looks changed.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var tokenField: EditText
    private lateinit var chatIdField: EditText
    private lateinit var statusLabel: TextView
    private lateinit var toggleButton: Button
    private lateinit var aidotEmailField: EditText
    private lateinit var aidotPasswordField: EditText
    private lateinit var aidotStatusLabel: TextView
    private lateinit var aidotBulbList: LinearLayout
    private lateinit var pairingLabel: TextView
    private lateinit var macHostField: EditText
    private lateinit var macPortField: EditText
    private lateinit var macTokenField: EditText
    private lateinit var macAgentFingerprintField: EditText
    private lateinit var macFingerprintField: EditText
    private lateinit var macStatusLabel: TextView
    private lateinit var relayTopicLabel: TextView
    private lateinit var apiStatusLabel: TextView
    private lateinit var apiTokenLabel: TextView
    private lateinit var apiFingerprintLabel: TextView
    private var shownApiToken: String = ""
    private lateinit var serverHostField: EditText
    private lateinit var serverPortField: EditText
    private lateinit var serverTokenField: EditText
    private lateinit var serverFingerprintField: EditText
    private lateinit var serverStatusLabel: TextView
    private lateinit var cameraStatusLabel: TextView
    private val cameraSensBtns = mutableMapOf<Sensitivity, Button>()
    private val cameraCaptureBtns = mutableMapOf<CaptureMode, Button>()
    private lateinit var bridgePill: TextView
    private lateinit var accessPill: TextView
    private val pairing = PairingManager()
    // v2.0.5: screenshots allowed; secrets masked by default, revealed
    // only on explicit tap, auto-remasked after SecretMask.REVEAL_MS
    // and whenever the screen pauses.
    private val remaskHandler = Handler(Looper.getMainLooper())
    private val remaskActions = mutableListOf<() -> Unit>()
    private var pendingPairingCode: String = ""
    private var pairingRevealed = false
    private var apiTokenRevealed = false
    private var relayRevealed = false
    @Volatile private var pairingActive = false
    // v2.1.0: in-app Command Center dashboard + bottom nav.
    private lateinit var dashboard: Dashboard
    private var showingDashboard = true
    private lateinit var dashNavBtn: Button
    private lateinit var settingsNavBtn: Button
    private lateinit var settingsScroll: ScrollView

    // ---- Palette -------------------------------------------------------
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun bodyText(text: String, size: Float = 14.5f, color: Int = textMuted) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            setLineSpacing(dp(3).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

    /** Inset info block (status readouts, pairing code, relay topic). */
    private fun infoBlock(text: String, mono: Boolean = false, size: Float = 14f) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(silver)
            if (mono) typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            background = rounded(insetBg, 12, cardBorder)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

    private fun primaryButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(onAccent)
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#66FFFFFF")),
            rounded(accent, 14), null
        )
        minHeight = dp(52)
        stateListAnimator = null
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    private fun secondaryButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        setTextColor(silver)
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#332CE8D5")),
            rounded(Color.parseColor("#1B2632"), 14, cardBorder), null
        )
        minHeight = dp(50)
        stateListAnimator = null
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    private fun input(hintText: String, type: Int, initial: String? = null) =
        EditText(this).apply {
            hint = hintText
            inputType = type
            if (initial != null) setText(initial)
            textSize = 15.5f
            setTextColor(textMain)
            setHintTextColor(textHint)
            background = rounded(insetBg, 12, cardBorder)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

    /** Show/Hide toggle for a password field; auto-remasks. */
    private fun revealButton(field: EditText, what: String): Button {
        var revealed = false
        lateinit var btn: Button
        fun remask() {
            revealed = false
            field.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            field.setSelection(field.text.length)
            btn.text = "Show $what"
        }
        remaskActions.add { if (revealed) remask() }
        btn = secondaryButton("Show $what") {
            if (revealed) {
                remask()
            } else {
                revealed = true
                field.inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                field.setSelection(field.text.length)
                btn.text = "Hide $what"
                remaskHandler.postDelayed(
                    { if (revealed) remask() }, SecretMask.REVEAL_MS)
            }
        }
        return btn
    }

    /** Reveal toggle for a secret shown in a label; auto-remasks. */
    private fun revealLabelButton(
        what: String, isRevealed: () -> Boolean,
        setRevealed: (Boolean) -> Unit, render: () -> Unit
    ): Button {
        lateinit var btn: Button
        fun remask() {
            if (!isRevealed()) return
            setRevealed(false)
            btn.text = "Reveal $what"
            render()
        }
        remaskActions.add { remask() }
        btn = secondaryButton("Reveal $what") {
            if (isRevealed()) {
                remask()
            } else {
                setRevealed(true)
                btn.text = "Hide $what"
                render()
                remaskHandler.postDelayed({ remask() }, SecretMask.REVEAL_MS)
            }
        }
        return btn
    }

    private fun styleCheck(check: CheckBox): CheckBox = check.apply {
        setTextColor(textMain)
        textSize = 15f
        buttonTintList = ColorStateList.valueOf(accent)
        minHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
    }

    /** Section card: glyph + title + subtitle, then the section's controls. */
    private fun card(
        glyph: String,
        title: String,
        subtitle: String,
        content: LinearLayout.() -> Unit
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, 18, cardBorder)
            setPadding(dp(18), dp(16), dp(18), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = glyph
            textSize = 17f
            setTextColor(accent)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(10) }
        })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply {
            text = title
            textSize = 17.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textMain)
        })
        titles.addView(TextView(this).apply {
            text = subtitle
            textSize = 13f
            setTextColor(textMuted)
        })
        header.addView(titles)
        card.addView(header)
        card.addView(View(this).apply {
            setBackgroundColor(cardBorder)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(12); bottomMargin = dp(12) }
        })
        card.content()
        return card
    }

    private fun pill(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(silver)
        background = rounded(Color.parseColor("#1B2632"), 999, cardBorder)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(8) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Camera granted after the bridge started: restart-claim the
        // foreground-service type so Android 14 while-in-use camera
        // access applies (otherwise 'photo' fails with error 4).
        if (requestCode == 2 && grantResults.firstOrNull() ==
                PackageManager.PERMISSION_GRANTED && BridgeService.isRunning) {
            try { BridgeService.start(this) } catch (e: Exception) { }
        }
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v2.0.5: screenshots allowed (Joseph's call). Secret fields
        // render as dots by default and only reveal on explicit tap
        // with auto-remask, so a screenshot can't leak a token.
        window.statusBarColor = bg
        window.navigationBarColor = bg
        prefs = Prefs(this)
        PhoneTls.init(this)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(root)
        }
        settingsScroll = scroll

        // ---- Header ----------------------------------------------------
        val version = AppVersion.current(this)
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // v2.0.6: Joseph's Cyberman icon (full art) in the header.
            addView(ImageView(this@MainActivity).apply {
                setImageResource(resources.getIdentifier(
                    "cyberman_full", "drawable", packageName))
                contentDescription = "Cyberman"
                layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
                    .apply { rightMargin = dp(12) }
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = "CybermanWatch"
                    textSize = 26f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(textMain)
                })
                addView(TextView(this@MainActivity).apply {
                    text = "$version · watch bridge"
                    textSize = 13.5f
                    setTextColor(textMuted)
                })
            })
        })
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14); bottomMargin = dp(14) }
            bridgePill = pill("● Bridge …")
            accessPill = pill("● Notifications …")
            addView(bridgePill)
            addView(accessPill)
        })
        root.addView(bodyText(
            "Forwards your phone notifications to your own private Telegram bot " +
                "(read them on your Apple Watch with Mercury), and lets you " +
                "control music etc. by messaging the bot. Everything goes only " +
                "to your bot — no other servers, no analytics."
        ))

        // ---- Step 1: bot ----------------------------------------------
        root.addView(card("⬢", "Step 1 — Create your bot", "Telegram bot token") {
            addView(bodyText(
                "In Telegram, message @BotFather, send /newbot, pick a name and a " +
                    "username ending in 'bot'. BotFather replies with a token. " +
                    "Treat that token like a password — anyone with it controls your bot."
            ))
            tokenField = input(
                "Bot token (from BotFather)",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                prefs.botToken
            )
            addView(tokenField)
            addView(revealButton(tokenField, "bot token"))
        })

        // ---- Step 2: pairing ------------------------------------------
        root.addView(card("⚿", "Step 2 — Pair your chat (secure)", "One-time code, only your chat") {
            addView(bodyText(
                "Tap Pair below. The app shows a one-time code — send that exact " +
                    "code to your bot in Telegram within 5 minutes. Only the chat " +
                    "that sends the code gets paired, so nobody else who messages " +
                    "your bot can take it over. Already paired? You don't need to " +
                    "pair again after updating."
            ))
            chatIdField = input(
                "Paired chat ID (set by pairing)",
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            ).apply {
                isEnabled = false
                setTextColor(textMuted)
                if (prefs.chatId != 0L) setText(SecretMask.DOTS)
            }
            addView(chatIdField)
            pairingLabel = infoBlock("", size = 15f)
            addView(pairingLabel)
            addView(revealLabelButton(
                "pairing code", { pairingRevealed },
                { pairingRevealed = it }, { renderPairingLabel() }))
            addView(primaryButton("Pair my chat") { startPairing() })
            addView(secondaryButton("Cancel pairing") { cancelPairing() })
            addView(primaryButton("Save settings") { saveSettings() })
            addView(secondaryButton("Send test message") { sendTest() })
        })

        // ---- Step 3: permissions --------------------------------------
        root.addView(card("✓", "Step 3 — Permissions", "Notification access + battery") {
            addView(secondaryButton("Grant notification access") {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            })
            addView(secondaryButton("Disable battery optimization for this app") {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            })
            addView(secondaryButton("Grant exact alarms (keeps bridge alive screen-off)") {
                // Android 12+: Settings -> Apps -> CybermanWatch ->
                // Alarms & reminders -> Allow. This opens that page.
                try {
                    if (Build.VERSION.SDK_INT >= 31) {
                        startActivity(Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:$packageName")))
                    } else {
                        toast("Exact alarms are automatic on this Android.")
                    }
                } catch (e: Exception) {
                    toast("Open Settings → Apps → CybermanWatch → " +
                        "Alarms & reminders → Allow")
                }
            })
            addView(secondaryButton("Grant Do Not Disturb access (optional, for 'dnd' command)") {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            })
            addView(bodyText(
                "Camera (optional, for the 'photo' command): the phone camera " +
                    "only ever fires when you send 'photo' from your paired " +
                    "chat. Grant access here, or leave it denied and 'photo' " +
                    "will just explain itself."
            ))
            addView(secondaryButton("Grant camera access (optional, for 'photo' command)") {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
            })
            addView(bodyText(
                "Texts (optional, for 'text'/'texts' commands): read and " +
                    "send real SMS from your watch. Every send asks for a " +
                    "yes/no confirmation on the watch first, showing who " +
                    "it's going to (last 4 digits only). If Android greys " +
                    "these out, long-press the CybermanWatch icon → App " +
                    "info → ⋮ → Allow restricted settings, then grant here."
            ))
            addView(secondaryButton("Grant SMS + contacts access (optional, for texts)") {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.SEND_SMS,
                        Manifest.permission.READ_SMS,
                        Manifest.permission.READ_CONTACTS
                    ), 3
                )
            })
        })

        // ---- Step 4: run ----------------------------------------------
        root.addView(card("▶", "Step 4 — Run it", "Bridge on/off + live status") {
            toggleButton = primaryButton("") { toggleService() }
            addView(toggleButton)
            statusLabel = infoBlock("", mono = true, size = 13.5f)
            addView(statusLabel)
        })

        // ---- Battery guardian -----------------------------------------
        root.addView(card("🔋", "Battery guardian", "Low-battery buzz on your wrist") {
            addView(bodyText(
                "Send 'battery' to your bot anytime for phone + Mac charge. " +
                    "With alerts on, your watch buzzes once at 20% and once " +
                    "at 10% phone battery (reset when you charge)."
            ))
            addView(styleCheck(CheckBox(this@MainActivity).apply {
                text = "Low-battery alerts to watch"
                isChecked = prefs.batteryAlertsEnabled
                setOnCheckedChangeListener { _, checked ->
                    prefs.batteryAlertsEnabled = checked
                }
            }))
        })

        // ---- AiDot lights ---------------------------------------------
        root.addView(card("◐", "AiDot lights (optional)", "Bulbs from your wrist") {
            addView(bodyText(
                "Control your AiDot bulbs from your watch: send 'lights on', " +
                    "'lights off', 'lights 50', 'lights red', 'lights warm' to " +
                    "your bot. Enter the same email + password as the AiDot app. " +
                    "They are stored encrypted on this phone only and sent only " +
                    "to AiDot to fetch your bulb list; the bulbs themselves are " +
                    "controlled directly over your home Wi-Fi. Phone and bulbs " +
                    "must be on the same Wi-Fi network."
            ))
            aidotEmailField = input(
                "AiDot email",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                prefs.aidotEmail
            )
            addView(aidotEmailField)
            aidotPasswordField = input(
                "AiDot password",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                prefs.aidotPassword
            )
            addView(aidotPasswordField)
            addView(revealButton(aidotPasswordField, "AiDot password"))
            addView(primaryButton("Save AiDot login") { saveAiDotLogin() })
            addView(secondaryButton("Find my bulbs") { findBulbs() })
            addView(secondaryButton("Test: lights on") { testLights("on") })
            addView(secondaryButton("Test: lights off") { testLights("off") })
            aidotStatusLabel = infoBlock(
                if (prefs.aidotEmail.isNotBlank())
                    "AiDot login saved. Tap 'Find my bulbs' to check it."
                else "AiDot not set up yet."
            )
            addView(aidotStatusLabel)
            addView(bodyText(
                "Bulb selection: leave all unchecked to control every bulb " +
                    "that's reachable (offline/unplugged ones are skipped). " +
                    "Check specific bulbs to control only those."
            ))
            aidotBulbList = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            addView(aidotBulbList)
        })

        // ---- Mac control ----------------------------------------------
        root.addView(card("▣", "Mac control (optional)", "CybermanMac from your wrist") {
            addView(bodyText(
                "Control your Mac from your watch via CybermanMac: send " +
                    "'mac status', 'mac lock', 'mac sleep', 'mac screenshot', " +
                    "'mac clipboard', " +
                    "'mac say <text>' to your bot. Start the CybermanMac agent " +
                    "on your Mac — it prints the Mac IP, port (8765) and " +
                    "pairing token. Enter them here. LAN only: phone and Mac " +
                    "must be on the same Wi-Fi (or Tailscale); never " +
                    "port-forward the agent. The token is stored encrypted."
            ))
            macHostField = input(
                "Mac IP / hostname (e.g. 192.168.1.20)",
                InputType.TYPE_CLASS_TEXT,
                prefs.macHost
            )
            addView(macHostField)
            macPortField = input(
                "Port (8765)",
                InputType.TYPE_CLASS_NUMBER,
                prefs.macPort.toString()
            )
            addView(macPortField)
            macTokenField = input(
                "CybermanMac pairing token",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                prefs.macToken
            )
            addView(macTokenField)
            addView(revealButton(macTokenField, "Mac token"))
            addView(infoBlock(
                "Mac agent TLS fingerprint: if the CybermanMac " +
                    "agent prints one at startup, paste it here " +
                    "(colons/spaces are fine) — Mac status / lock / " +
                    "screenshot / say / open then use pinned HTTPS " +
                    "only, with no plain-HTTP fallback. This is a " +
                    "different fingerprint from Command Center's " +
                    "below. " +
                    MacHttp.agentTransportText(
                        prefs.macAgentTlsFingerprint)))
            macAgentFingerprintField = input(
                "Mac agent TLS fingerprint (64 hex, blank = legacy HTTP)",
                InputType.TYPE_CLASS_TEXT,
                prefs.macAgentTlsFingerprint
            )
            addView(macAgentFingerprintField)
            addView(infoBlock(
                "Mac camera TLS fingerprint: Command Center prints " +
                    "it at startup (also in its status). Paste it " +
                    "here to pair — colons/spaces are fine. If " +
                    "Command Center's certificate ever rotates, " +
                    "paste the new fingerprint here to re-pair."))
            macFingerprintField = input(
                "Command Center TLS fingerprint (64 hex)",
                InputType.TYPE_CLASS_TEXT,
                prefs.macTlsFingerprint
            )
            addView(macFingerprintField)
            addView(primaryButton("Save Mac settings") { saveMacSettings() })
            addView(secondaryButton("Test Mac connection") { testMac() })
            macStatusLabel = infoBlock(
                if (prefs.isMacConfigured())
                    "Mac settings saved. Tap 'Test Mac connection' to check."
                else "Mac control not set up yet."
            )
            addView(macStatusLabel)
        })

        // ---- Command Center phone API (v1.9) --------------------------
        root.addView(card("▦", "Command Center (optional)",
            "Control this phone from your Mac") {
            addView(bodyText(
                "Lets Cyberman Command Center on your Mac drive this " +
                    "phone over your home Wi-Fi: battery, ring, photo, " +
                    "lights, music, texts, clipboard, Spark. LAN ONLY — " +
                    "HTTPS with a pinned certificate + token. Never " +
                    "port-forward port 8770. Off by default; only runs " +
                    "while the bridge runs. Generate a token here " +
                    "(shown once — only its hash is stored), then paste " +
                    "this phone's IP + the token + the TLS fingerprint " +
                    "below into Command Center Settings on your Mac. " +
                    "Regenerating revokes the old token. The plain-HTTP " +
                    "rollback below is only for recovery if pairing " +
                    "breaks — leave it off normally."
            ))
            addView(styleCheck(CheckBox(this@MainActivity).apply {
                text = "Enable phone API on port 8770"
                isChecked = prefs.phoneApiEnabled
                setOnCheckedChangeListener { _, checked ->
                    prefs.phoneApiEnabled = checked
                    PhoneApi.refresh(this@MainActivity)
                    refreshStatus()
                }
            }))
            addView(styleCheck(CheckBox(this@MainActivity).apply {
                text = "Plain HTTP rollback (recovery only — TLS off)"
                isChecked = prefs.phoneApiHttpRollback
                setOnCheckedChangeListener { _, checked ->
                    prefs.phoneApiHttpRollback = checked
                    PhoneApi.refresh(this@MainActivity)
                    refreshStatus()
                }
            }))
            apiFingerprintLabel = infoBlock("", mono = true, size = 13.5f)
            addView(apiFingerprintLabel)
            addView(secondaryButton("Copy TLS fingerprint") {
                copyApiFingerprint()
            })
            apiStatusLabel = infoBlock("", mono = true, size = 13.5f)
            addView(apiStatusLabel)
            apiTokenLabel = infoBlock(
                if (prefs.phoneApiTokenHash.isBlank())
                    "No token yet. Tap Generate token."
                else "Token already generated (shown only once, at " +
                    "generation). Generate again to replace it — the " +
                    "old token stops working immediately.",
                mono = true, size = 13.5f
            )
            addView(apiTokenLabel)
            addView(primaryButton("Generate token") { generateApiToken() })
            addView(revealLabelButton(
                "token", { apiTokenRevealed },
                { apiTokenRevealed = it }, { renderApiTokenLabel() }))
            addView(secondaryButton("Copy token") { copyApiToken() })
        })

        // ---- CybermanServer (v1.9) ------------------------------------
        root.addView(card("🖥", "CybermanServer (optional)",
            "Jailbroken iPhone 7 from your wrist") {
            addView(bodyText(
                "Send 'server status' or 'server files' to your bot and " +
                    "the phone asks your CybermanServer (jailbroken " +
                    "iPhone 7 dashboard) for battery/uptime/storage and " +
                    "its hosted files. Server v5 is HTTPS + token only: " +
                    "run the server-v5 update on your Mac, then paste " +
                    "the token and TLS fingerprint it prints here to " +
                    "pair. The token is stored encrypted. LAN only; " +
                    "the server IP can change when it rejoins Wi-Fi — " +
                    "update it here if 'server status' says it can't " +
                    "reach it."
            ))
            serverHostField = input(
                "CybermanServer IP (e.g. 192.168.254.82)",
                InputType.TYPE_CLASS_TEXT,
                prefs.serverHost
            )
            addView(serverHostField)
            serverPortField = input(
                "Port (8000)",
                InputType.TYPE_CLASS_NUMBER,
                prefs.serverPort.toString()
            )
            addView(serverPortField)
            serverTokenField = input(
                "CybermanServer token (from server-v5 update)",
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                prefs.serverToken
            )
            addView(serverTokenField)
            addView(revealButton(serverTokenField, "server token"))
            addView(infoBlock(
                "CybermanServer TLS fingerprint: the server-v5 " +
                    "update prints it (also fingerprint.txt on the " +
                    "iPhone). Paste it here to pair — colons/spaces " +
                    "are fine. If the server certificate ever " +
                    "rotates, paste the new fingerprint here."))
            serverFingerprintField = input(
                "CybermanServer TLS fingerprint (64 hex)",
                InputType.TYPE_CLASS_TEXT,
                prefs.serverTlsFingerprint
            )
            addView(serverFingerprintField)
            addView(primaryButton("Save CybermanServer settings") {
                saveServerSettings()
            })
            addView(secondaryButton("Test CybermanServer") { testServer() })
            serverStatusLabel = infoBlock(
                if (prefs.isServerPaired())
                    "Paired: ${prefs.serverHost}:${prefs.serverPort} " +
                        "(HTTPS + token). Tap 'Test CybermanServer'."
                else "Not paired yet — paste the token + fingerprint " +
                    "from the server-v5 update, then Save."
            )
            addView(serverStatusLabel)
        })

        // ---- Security camera (v2.0) -----------------------------------
        root.addView(card("📹", "Security camera",
            "Motion alerts + live view") {
            addView(bodyText(
                "Turn this phone into a security camera. Armed, it " +
                    "watches for motion and buzzes your watch with a " +
                    "snapshot (max 1 alert/min), saving the photo " +
                    "and/or 12s clip on this phone and to " +
                    "CybermanServer /files/. Command Center on your Mac " +
                    "can also arm it and watch live. From the wrist: " +
                    "'camera arm', 'camera arm front', 'camera off', " +
                    "'camera status'. Off by default; if you leave it " +
                    "armed it re-arms when the bridge restarts. No " +
                    "audio is ever recorded. Android shows the camera " +
                    "dot while it runs, and it drains battery / warms " +
                    "the phone — keep it plugged in while armed."
            ))
            cameraStatusLabel = infoBlock("", mono = true, size = 13.5f)
            addView(cameraStatusLabel)
            addView(primaryButton("Arm rear camera") { armCamera(false) })
            addView(secondaryButton("Arm front camera") { armCamera(true) })
            addView(secondaryButton("Disarm") {
                SecurityCamera.disarm(this@MainActivity)
                toast("Security camera disarmed.")
                refreshStatus()
            })
            addView(bodyText("Motion sensitivity (applies immediately):"))
            // v2.1.7: current value highlighted, synced with the
            // dashboard segmented control via prefs (refreshStatus).
            for (sens in Sensitivity.values()) {
                val b = secondaryButton(
                    "Sensitivity: ${sens.name.lowercase()}") {
                    SecurityCamera.setSensitivity(
                        this@MainActivity, sens)
                    refreshStatus()
                }
                cameraSensBtns[sens] = b
                addView(b)
            }
            updateCameraSensButtons()
            addView(bodyText(
                "Capture on motion (applies immediately). Video " +
                    "only: your watch still gets a thumbnail buzz, " +
                    "but no photo is saved — just a 12s clip (no audio)."))
            for (mode in CaptureMode.OPTIONS) {
                val b = secondaryButton("Capture: ${mode.label}") {
                    SecurityCamera.setCaptureMode(
                        this@MainActivity, mode)
                    toast(DashboardLogic.captureDescription(
                        "Phone camera", mode.wire))
                    refreshStatus()
                }
                cameraCaptureBtns[mode] = b
                addView(b)
            }
            updateCameraCaptureButtons()
        })

        // ---- Talk to Spark --------------------------------------------
        root.addView(card("✦", "Talk to Spark (optional)", "Ask Spark from your wrist") {
            addView(bodyText(
                "Send 'spark <message>' to your bot from your watch and Spark " +
                    "answers on your wrist. Messages travel through ntfy.envs.net, a " +
                    "public relay — your secret relay topic below is the only " +
                    "protection, so treat it like a password, give it to Spark " +
                    "once in chat, and never send passwords through it. " +
                    "Regenerate it if it ever leaks (then give Spark the new one)."
            ))
            relayTopicLabel = infoBlock(relayTopicText(), mono = true, size = 13.5f)
            addView(relayTopicLabel)
            addView(primaryButton("Create relay topic") { showRelayTopic() })
            addView(revealLabelButton(
                "relay topic", { relayRevealed },
                { relayRevealed = it },
                { relayTopicLabel.text = relayTopicText() }))
            addView(secondaryButton("Copy relay topic") { copyRelayTopic() })
            addView(secondaryButton("Regenerate relay topic") { regenerateRelayTopic() })
        })

        // ---- Per-app filter -------------------------------------------
        root.addView(card("☰", "Per-app filter", "Which apps buzz your watch") {
            addView(bodyText(
                "Checked apps forward notifications to your watch. " +
                    "Telegram itself is always skipped (loop prevention)."
            ))
            addAppFilterList(this)
        })

        // ---- Help / commands ------------------------------------------
        root.addView(card("?", "Help — watch commands", "Send these to your bot") {
            addView(infoBlock(
                "menu — numbered menu\n" +
                    "pause / play / skip / prev — music\n" +
                    "vol+ / vol- — volume\n" +
                    "reply <text> — reply to last notification\n" +
                    "dismiss · ring · flashlight on/off · dnd on/off\n" +
                    "lights on/off/50/red/warm/cool/status\n" +
                    "lights movie/night/focus/sunrise/party\n" +
                    "lights off in 30 — timer\n" +
                    "lights on at 1:00 pm — clock timer\n" +
                    "mac status/lock/sleep/wake/screenshot\n" +
                    "mac say <text> · mac open <app>\n" +
                    "mac clipboard · mac clip <text>\n" +
                    "clip <text> — phone clipboard\n" +
                    "clips — clipboard history (number restores)\n" +
                    "clips <word> · clip restore <n> · clips clear\n" +
                    "photo / photo front — phone camera\n" +
                    "camera arm / arm front / off / status — security\n" +
                    "texts · texts <name> — read texts\n" +
                    "text <name> <message> — send text (yes/no first)\n" +
                    "text reply <message> — answer last texter\n" +
                    "battery — phone + Mac charge\n" +
                    "server status · server files — CybermanServer\n" +
                    "spark <message> — ask Spark\n" +
                    "status · help",
                mono = true, size = 13.5f
            ))
        })

        refreshStatus()
        setupDashboard()
    }

    /** v2.1.0: Dashboard (default) / Settings bottom navigation.
     *  The existing settings UI is preserved untouched as the
     *  Settings tab; dashboard polling runs only while visible. */
    private fun setupDashboard() {
        dashboard = Dashboard(this, prefs)
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(dashboard.view)
            addView(settingsScroll)
        }
        settingsScroll.visibility = View.GONE
        fun navBtn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(Color.parseColor("#10161E"), 0)
            stateListAnimator = null
            minHeight = dp(62)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        dashNavBtn = navBtn("▦  Dashboard") { showTab(true) }
        settingsNavBtn = navBtn("⚙  Settings") { showTab(false) }
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#10161E"))
            addView(dashNavBtn)
            addView(settingsNavBtn)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(frame)
            addView(nav)
        }
        setContentView(container)
        showTab(true)
    }

    private fun showTab(dashboardTab: Boolean) {
        showingDashboard = dashboardTab
        dashboard.view.visibility =
            if (dashboardTab) View.VISIBLE else View.GONE
        settingsScroll.visibility =
            if (dashboardTab) View.GONE else View.VISIBLE
        dashNavBtn.setTextColor(if (dashboardTab) accent else textMuted)
        settingsNavBtn.setTextColor(
            if (dashboardTab) textMuted else accent)
        if (dashboardTab) dashboard.start() else {
            dashboard.stop()
            refreshStatus()
        }
    }

    override fun onPause() {
        super.onPause()
        // Leaving the screen re-masks every revealed secret.
        remaskActions.forEach { it() }
        if (::dashboard.isInitialized) dashboard.stop()
    }

    override fun onResume() {
        super.onResume()
        if (::statusLabel.isInitialized) refreshStatus()
        if (::dashboard.isInitialized && showingDashboard) {
            dashboard.start()
        }
    }

    private fun addAppFilterList(root: LinearLayout) {
        val pm = packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            pm.queryIntentActivities(launchIntent, 0)
                .map { it.activityInfo.packageName }
                .distinct()
                .filter { it != packageName && !NoiseFilter.isTelegram(it) }
                .map { pkg ->
                    val label = try {
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    } catch (e: Exception) {
                        pkg
                    }
                    pkg to label
                }
                .sortedBy { it.second.lowercase() }
        } catch (e: Exception) {
            emptyList()
        }
        for ((pkg, label) in apps) {
            val check = styleCheck(CheckBox(this).apply {
                text = label
                isChecked = prefs.isPackageAllowed(pkg)
                setOnCheckedChangeListener { _, checked ->
                    val denied = prefs.deniedPackages.toMutableSet()
                    val allowed = prefs.allowedPackages.toMutableSet()
                    if (checked) {
                        denied.remove(pkg); allowed.add(pkg)
                    } else {
                        allowed.remove(pkg); denied.add(pkg)
                    }
                    prefs.deniedPackages = denied
                    prefs.allowedPackages = allowed
                }
            })
            root.addView(check)
        }
    }

    private fun saveSettings(): Boolean {
        val token = tokenField.text.toString().trim()
        if (token.isBlank()) {
            toast("Paste your bot token first.")
            return false
        }
        return try {
            val tokenChanged = token != prefs.botToken
            prefs.botToken = token
            if (tokenChanged) {
                // A new bot's update IDs restart low; polling with the old
                // offset would silently swallow commands.
                prefs.updateOffset = 0
            }
            toast("Saved.")
            refreshStatus()
            true
        } catch (e: Exception) {
            toast("⚠️ Token NOT saved: ${e.message}")
            false
        }
    }

    /**
     * Secure pairing: show a one-time code, poll the bot until the user
     * sends that exact code from a private chat, then authorize ONLY
     * that chat. The bridge is paused while pairing so two pollers don't
     * fight over getUpdates (Telegram 409), and restarted afterwards if
     * it was on. Existing pairing is kept unless a new one succeeds.
     */
    private fun startPairing() {
        val token = tokenField.text.toString().trim()
        if (token.isBlank()) {
            toast("Paste your bot token first.")
            return
        }
        if (pairingActive) {
            toast("Pairing already in progress — send the code to your bot.")
            return
        }
        if (!saveSettings()) return
        val code = pairing.start()
        pendingPairingCode = code
        pairingRevealed = false
        pairingActive = true
        renderPairingLabel()
        val wasEnabled = prefs.serviceEnabled
        if (wasEnabled) BridgeService.stop(this)
        thread {
            val api = TelegramApi(token)
            val username = api.getMe()
            if (username == null) {
                runOnUiThread {
                    pairingLabel.text = "⚠️ Token didn't work. Double-check it with BotFather."
                }
                finishPairing(wasEnabled)
                return@thread
            }
            var offset = prefs.updateOffset
            while (pairingActive && pairing.isPending()) {
                val updates = api.getUpdates(offset, timeoutSec = 10)
                if (updates == null) {
                    Thread.sleep(2_000)
                    continue
                }
                for (update in updates) {
                    if (update.updateId >= offset) offset = update.updateId + 1
                    val text = update.text ?: continue
                    // Only private chats can pair, and only the sender
                    // themselves (from.id == chat.id in a private chat).
                    if (update.chatType != "private") continue
                    if (update.fromId != 0L && update.fromId != update.chatId) continue
                    if (!PairingManager.looksLikeCode(text)) continue
                    when (pairing.tryPair(text)) {
                        PairingManager.Result.SUCCESS -> {
                            prefs.chatId = update.chatId
                            prefs.updateOffset = offset
                            runOnUiThread {
                                chatIdField.setText(SecretMask.DOTS)
                                pairingLabel.text =
                                    "✅ Paired! Your chat is authorized " +
                                        "for bot @$username."
                                toast("Paired!")
                                refreshStatus()
                            }
                            finishPairing(wasEnabled)
                            return@thread
                        }
                        PairingManager.Result.TOO_MANY_ATTEMPTS -> {
                            runOnUiThread {
                                pairingLabel.text = "⚠️ Too many wrong codes. " +
                                    "Pairing cancelled — tap Pair to try again."
                            }
                            finishPairing(wasEnabled)
                            return@thread
                        }
                        PairingManager.Result.EXPIRED -> {
                            runOnUiThread {
                                pairingLabel.text = "⌛ Pairing code expired. " +
                                    "Tap Pair to get a new one."
                            }
                            finishPairing(wasEnabled)
                            return@thread
                        }
                        else -> runOnUiThread {
                            pairingLabel.text = "Pairing code: " +
                                (if (pairingRevealed) pendingPairingCode
                                 else SecretMask.DOTS) + "\n" +
                                "That code didn't match. Send the exact code " +
                                "above to your bot (Reveal pairing code to see it)."
                        }
                    }
                }
            }
            if (pairingActive) {
                runOnUiThread {
                    pairingLabel.text = "⌛ Pairing code expired. Tap Pair to get a new one."
                }
            }
            finishPairing(wasEnabled)
        }
    }

    private fun renderPairingLabel() {
        if (pendingPairingCode.isEmpty()) return
        pairingLabel.text = "Pairing code: " +
            (if (pairingRevealed) pendingPairingCode else SecretMask.DOTS) +
            "\nSend that exact code to your bot in Telegram within " +
            "5 minutes." +
            if (pairingRevealed) "" else " Tap Reveal pairing code to see it."
    }

    private fun cancelPairing() {
        if (!pairingActive) {
            toast("No pairing in progress.")
            return
        }
        pairing.cancel()
        pairingActive = false
        pendingPairingCode = ""
        pairingRevealed = false
        pairingLabel.text = "Pairing cancelled. Existing pairing (if any) is unchanged."
    }

    private fun finishPairing(restartBridge: Boolean) {
        pairingActive = false
        pendingPairingCode = ""
        pairingRevealed = false
        if (restartBridge && prefs.serviceEnabled) {
            runOnUiThread { BridgeService.start(this) }
        }
    }

    private fun sendTest() {
        if (!saveSettings()) return
        if (prefs.chatId == 0L) {
            toast("Pair your chat first (Step 2).")
            return
        }
        thread {
            val ok = TelegramApi(prefs.botToken).sendMessage(
                prefs.chatId,
                "✅ CybermanWatch test. If this buzzed your watch, you're set!"
            )
            runOnUiThread {
                toast(if (ok) "Test sent — check Telegram / your watch."
                      else "Send failed. Check token, chat ID, and internet.")
            }
        }
    }

    private fun toggleService() {
        if (prefs.serviceEnabled) {
            prefs.serviceEnabled = false
            BridgeService.stop(this)
            toast("Bridge stopped.")
        } else {
            if (!saveSettings()) return
            if (prefs.chatId == 0L) {
                toast("Pair your chat first (Step 2).")
                return
            }
            try {
                BridgeService.start(this)
                prefs.serviceEnabled = true
                toast("Bridge started.")
            } catch (e: Exception) {
                prefs.serviceEnabled = false
                toast("⚠️ Bridge failed to start: ${e.javaClass.simpleName}")
            }
        }
        refreshStatus()
    }

    /** Highlight the current sensitivity in Settings (v2.1.7).
     *  Reads prefs, so a change from the dashboard or Command
     *  Center shows here on the next refresh/tab switch. */
    private fun updateCameraSensButtons() {
        val current = Sensitivity.parse(prefs.cameraSensitivity)
        for ((sens, b) in cameraSensBtns) {
            val selected = sens == current
            b.setTypeface(b.typeface,
                if (selected) Typeface.BOLD else Typeface.NORMAL)
            b.setTextColor(if (selected) onAccent else silver)
            b.background = RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#332CE8D5")),
                rounded(
                    if (selected) accent
                    else Color.parseColor("#1B2632"),
                    14, if (selected) null else cardBorder), null)
        }
    }

    /** Highlight the current capture mode in Settings (v2.1.8),
     *  synced with the dashboard via prefs. */
    private fun updateCameraCaptureButtons() {
        val current = CaptureMode.parse(prefs.cameraCaptureMode)
        for ((mode, b) in cameraCaptureBtns) {
            val selected = mode == current
            b.setTypeface(b.typeface,
                if (selected) Typeface.BOLD else Typeface.NORMAL)
            b.setTextColor(if (selected) onAccent else silver)
            b.background = RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#332CE8D5")),
                rounded(
                    if (selected) accent
                    else Color.parseColor("#1B2632"),
                    14, if (selected) null else cardBorder), null)
        }
    }

    private fun refreshStatus() {
        val listenerOk = BridgeNotificationListener.instance != null
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        toggleButton.text = if (prefs.serviceEnabled) "Stop bridge" else "Start bridge"
        if (::bridgePill.isInitialized) {
            when {
                BridgeService.isRunning -> {
                    bridgePill.text = "● Bridge running"
                    bridgePill.setTextColor(okColor)
                }
                prefs.serviceEnabled -> {
                    bridgePill.text = "● Bridge not running"
                    bridgePill.setTextColor(warnColor)
                }
                else -> {
                    bridgePill.text = "● Bridge stopped"
                    bridgePill.setTextColor(textMuted)
                }
            }
            accessPill.text =
                if (listenerOk) "● Notifications on" else "● Notifications off"
            accessPill.setTextColor(if (listenerOk) okColor else warnColor)
        }
        statusLabel.text = buildString {
            append("Bot configured: ").append(if (prefs.isConfigured()) "yes" else "no").append("\n")
            append("Bridge running: ").append(
                when {
                    BridgeService.isRunning -> "yes"
                    prefs.serviceEnabled -> "NO — enabled but not running; tap Stop, then Start"
                    else -> "no"
                }
            ).append("\n")
            BridgeService.lastPollError?.let {
                append("Telegram: ").append(it).append("\n")
            }
            if (prefs.hasStoredToken() && prefs.botToken.isBlank()) {
                append("⚠️ Stored bot token could not be decrypted — re-enter it above.\n")
            }
            append("Notification access: ").append(if (listenerOk) "on" else "OFF — grant it above").append("\n")
            append("Battery optimization exempt: ").append(if (batteryOk) "yes" else "no — recommended").append("\n")
            append(KeepAlivePolicy.statusLine(
                BridgeService.isWakeLockHeld, batteryOk,
                prefs.lastRestartReason, prefs.lastRestartAtMs,
                System.currentTimeMillis())).append("\n")
            append(KeepAlivePolicy.diagnosticsLine(
                BridgeWatchdog.exactAlarmGranted(this@MainActivity),
                prefs.lastAliveMs, prefs.lastGapMs, prefs.lastGapAtMs,
                prefs.lastExitSummary,
                System.currentTimeMillis())).append("\n")
            append("DND access: ").append(
                if (nm.isNotificationPolicyAccessGranted) "granted" else "not granted (optional)"
            ).append("\n")
            append("SMS + contacts: ").append(
                when {
                    SmsStore.canSend(this@MainActivity) &&
                        SmsStore.canRead(this@MainActivity) &&
                        SmsStore.canContacts(this@MainActivity) -> "granted"
                    SmsStore.canSend(this@MainActivity) ||
                        SmsStore.canRead(this@MainActivity) ||
                        SmsStore.canContacts(this@MainActivity) ->
                        "PARTLY granted — tap Grant SMS + contacts above"
                    else -> "not granted (optional, for texts)"
                }
            ).append("\n")
            append("Command Center API: ")
                .append(PhoneApi.statusText(this@MainActivity))
        }
        if (::cameraStatusLabel.isInitialized) {
            cameraStatusLabel.text = SecurityCamera.status().format()
        }
        updateCameraSensButtons()
        updateCameraCaptureButtons()
        if (::apiStatusLabel.isInitialized) {
            apiStatusLabel.text = buildString {
                append("Phone IP: ")
                    .append(PhoneApi.lanIpv4() ?: "unknown (join Wi-Fi)")
                    .append("\n")
                append("API: ").append(PhoneApi.statusText(this@MainActivity))
                PhoneApi.lastError?.let {
                    if (!PhoneApi.isRunning) append("\nLast error: ").append(it)
                }
            }
        }
        if (::apiFingerprintLabel.isInitialized) {
            // Fingerprint is safe to show/copy (not a secret); the
            // private key stays app-private, encrypted at rest.
            apiFingerprintLabel.text =
                "TLS fingerprint (paste into Command Center Settings):\n" +
                    (PhoneTls.fingerprintDisplay()
                        ?: "unavailable — certificate generation failed")
        }
    }

    private fun saveAiDotLogin(): Boolean {
        val email = aidotEmailField.text.toString().trim()
        val password = aidotPasswordField.text.toString()
        if (email.isBlank() || password.isBlank()) {
            toast("Enter your AiDot email and password first.")
            return false
        }
        return try {
            prefs.aidotEmail = email
            prefs.aidotPassword = password
            aidotStatusLabel.text = "AiDot login saved. Tap 'Find my bulbs' to check it."
            toast("AiDot login saved (encrypted on this phone).")
            true
        } catch (e: Exception) {
            aidotStatusLabel.text = "⚠️ AiDot login NOT saved: ${e.message}"
            toast("⚠️ AiDot login NOT saved.")
            false
        }
    }

    private fun findBulbs() {
        if (!saveAiDotLogin()) return
        aidotStatusLabel.text = "Asking AiDot for your bulbs…"
        thread {
            try {
                val bulbs = AiDotClient(this, prefs).fetchBulbs()
                runOnUiThread {
                    if (bulbs.isEmpty()) {
                        aidotStatusLabel.text =
                            "Login worked, but no light bulbs found on the account."
                    } else {
                        aidotStatusLabel.text = "Found ${bulbs.size} bulb(s): " +
                            bulbs.joinToString(", ") { it.name } +
                            ". Now send 'lights on' to your bot from your watch."
                        showBulbSelection(bulbs)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    aidotStatusLabel.text = "Couldn't get bulbs: " +
                        (e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    private fun showBulbSelection(bulbs: List<AiDotBulb>) {
        aidotBulbList.removeAllViews()
        for (bulb in bulbs) {
            val check = styleCheck(CheckBox(this).apply {
                text = bulb.name + (bulb.modelId?.let { " ($it)" } ?: "")
                isChecked = bulb.id in prefs.aidotSelectedBulbIds
                setOnCheckedChangeListener { _, checked ->
                    val sel = prefs.aidotSelectedBulbIds.toMutableSet()
                    if (checked) sel.add(bulb.id) else sel.remove(bulb.id)
                    prefs.aidotSelectedBulbIds = sel
                }
            })
            aidotBulbList.addView(check)
        }
    }

    private fun testLights(arg: String) {
        if (!saveAiDotLogin()) return
        aidotStatusLabel.text = "Sending lights $arg…"
        thread {
            val result = AiDotController(this).execute(arg)
            runOnUiThread { aidotStatusLabel.text = result }
        }
    }

    private fun saveMacSettings(): Boolean {
        val host = macHostField.text.toString().trim()
        val port = macPortField.text.toString().trim().toIntOrNull() ?: 8765
        val token = macTokenField.text.toString().trim()
        if (host.isBlank() || token.isBlank()) {
            toast("Enter the Mac IP and pairing token first.")
            return false
        }
        val agentFingerprint =
            macAgentFingerprintField.text.toString().trim()
        if (agentFingerprint.isNotEmpty() &&
            !TlsPin.isValid(agentFingerprint)) {
            toast("Mac agent TLS fingerprint must be 64 hex " +
                "characters (colons/spaces OK), or blank for " +
                "legacy HTTP — copy it exactly from the " +
                "CybermanMac agent. Nothing saved.")
            return false
        }
        val fingerprint = macFingerprintField.text.toString().trim()
        if (fingerprint.isNotEmpty() && !TlsPin.isValid(fingerprint)) {
            toast("TLS fingerprint must be 64 hex characters " +
                "(colons/spaces OK) — copy it exactly from " +
                "Command Center.")
            return false
        }
        if (port !in 1..65535) {
            toast("Port must be 1-65535 (agent default is 8765).")
            return false
        }
        return try {
            prefs.macHost = host
            prefs.macPort = port
            prefs.macToken = token
            prefs.macAgentTlsFingerprint = agentFingerprint
            prefs.macTlsFingerprint = fingerprint
            macStatusLabel.text = "Mac settings saved. " +
                MacHttp.agentTransportText(agentFingerprint) +
                " Tap 'Test Mac connection'."
            toast("Mac settings saved (token encrypted on this phone).")
            true
        } catch (e: Exception) {
            macStatusLabel.text = "⚠️ Mac settings NOT saved: ${e.message}"
            toast("⚠️ Mac settings NOT saved.")
            false
        }
    }

    private fun testMac() {
        if (!saveMacSettings()) return
        macStatusLabel.text = "Asking your Mac…"
        thread {
            val result = MacClient(prefs.macHost, prefs.macPort, prefs.macToken,
                prefs.macAgentTlsFingerprint)
                .execute(MacCommandParser.MacAction.Status)
            runOnUiThread {
                macStatusLabel.text = when (result) {
                    is MacResult.Text -> result.message
                    is MacResult.Photo -> "Mac answered with a photo (unexpected)."
                }
            }
        }
    }

    private fun generateApiToken() {
        val token = ApiAuth.generateToken()
        prefs.phoneApiTokenHash = ApiAuth.hashToken(token)
        shownApiToken = token
        apiTokenRevealed = false
        renderApiTokenLabel()
        PhoneApi.refresh(this)
        refreshStatus()
        toast("New API token generated. Old token revoked.")
    }

    private fun renderApiTokenLabel() {
        if (shownApiToken.isBlank()) return
        apiTokenLabel.text = "Token (shown ONCE — copy it into Command " +
            "Center Settings on your Mac now):\n" +
            if (apiTokenRevealed) shownApiToken else SecretMask.DOTS
    }

    private fun copyApiToken() {
        if (shownApiToken.isBlank()) {
            toast("Generate a token first — it's only shown once.")
            return
        }
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText(
                "CybermanWatch Command Center token", shownApiToken)
        )
        toast("Token copied. Paste it into Command Center on your Mac.")
    }

    private fun copyApiFingerprint() {
        val fingerprint = PhoneTls.fingerprintDisplay()
        if (fingerprint == null) {
            toast("TLS fingerprint unavailable — certificate failed.")
            return
        }
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText(
                "CybermanWatch phone API TLS fingerprint", fingerprint)
        )
        toast("Fingerprint copied. Paste it into Command Center " +
            "Settings (Phone TLS fingerprint) on your Mac.")
    }

    private fun saveServerSettings(): Boolean {
        val host = serverHostField.text.toString().trim()
        val port = serverPortField.text.toString().trim()
            .toIntOrNull() ?: 8000
        val token = serverTokenField.text.toString().trim()
        val fingerprint = serverFingerprintField.text.toString().trim()
        val error = CybermanServerClient.validateSettings(
            host, port, fingerprint, token)
        if (error != null) {
            toast(error)
            return false
        }
        return try {
            prefs.serverHost = host
            prefs.serverPort = port
            prefs.serverToken = token
            prefs.serverTlsFingerprint = fingerprint
            serverStatusLabel.text = "Saved: $host:$port (HTTPS + " +
                "token). Tap 'Test CybermanServer', or dictate " +
                "'server status' in Mercury."
            toast("CybermanServer settings saved " +
                "(token encrypted on this phone).")
            true
        } catch (e: Exception) {
            serverStatusLabel.text =
                "⚠️ CybermanServer settings NOT saved: ${e.message}"
            toast("⚠️ CybermanServer settings NOT saved.")
            false
        }
    }

    private fun testServer() {
        if (!saveServerSettings()) return
        serverStatusLabel.text = "Asking CybermanServer…"
        thread {
            val result = CybermanServerClient(prefs.serverHost, prefs.serverPort,
                        prefs.serverTlsFingerprint, prefs.serverToken)
                .statusText()
            runOnUiThread { serverStatusLabel.text = result }
        }
    }

    private fun relayTopicText(): String {
        val topic = prefs.relayTopic
        return if (RelayTopic.isValid(topic))
            "Relay topic: " +
                (if (relayRevealed) topic else SecretMask.DOTS) +
                "\nGive this exact topic to Spark in chat, once. " +
                "Copy works without revealing it."
        else "No relay topic yet. Tap 'Create relay topic'."
    }

    private fun showRelayTopic() {
        if (!RelayTopic.isValid(prefs.relayTopic)) {
            try {
                prefs.relayTopic = RelayTopic.generate()
                prefs.relayLastSeenSec = 0L
            } catch (e: Exception) {
                toast("⚠️ Couldn't save relay topic: ${e.message}")
                return
            }
        }
        relayRevealed = false
        relayTopicLabel.text = relayTopicText()
    }

    private fun copyRelayTopic() {
        showRelayTopic()
        val topic = prefs.relayTopic
        if (!RelayTopic.isValid(topic)) return
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText("CybermanWatch relay topic", topic)
        )
        toast("Relay topic copied. Paste it to Spark in chat.")
    }

    private fun regenerateRelayTopic() {
        try {
            prefs.relayTopic = RelayTopic.generate()
            prefs.relayLastSeenSec = 0L
            relayRevealed = false
            relayTopicLabel.text = relayTopicText()
            toast("New relay topic created. Give Spark the new one — " +
                "the old topic no longer works.")
        } catch (e: Exception) {
            toast("⚠️ Couldn't save relay topic: ${e.message}")
        }
    }

    private fun armCamera(front: Boolean) {
        if (!CameraCapture.hasPermission(this)) {
            toast("Grant camera access first (Step 3 — Permissions).")
            return
        }
        if (!BridgeService.isRunning) {
            toast("Start the bridge first (Step 4) so alerts can buzz your watch.")
            return
        }
        // Session open can take a moment; keep the UI responsive.
        thread(name = "arm-camera", isDaemon = true) {
            val err = SecurityCamera.arm(this, front)
            runOnUiThread {
                toast(
                    if (err == null)
                        "📹 Security camera ARMED (${if (front) "front" else "rear"})."
                    else "📹 Couldn't arm: $err"
                )
                refreshStatus()
            }
        }
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
