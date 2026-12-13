package com.joseph.cybermanwatch

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        fun label(text: String, size: Float = 16f, bold: Boolean = false) =
            TextView(this).apply {
                this.text = text
                textSize = size
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 24, 0, 8)
            }

        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        root.addView(label("⌚ CybermanWatch", 24f, bold = true))
        root.addView(label(
            "Forwards your phone notifications to your own private Telegram bot " +
                "(read them on your Apple Watch with Mercury), and lets you " +
                "control music etc. by messaging the bot. Everything goes only " +
                "to your bot — no other servers, no analytics."
        ))

        root.addView(label("Step 1 — Create your bot", 18f, bold = true))
        root.addView(label(
            "In Telegram, message @BotFather, send /newbot, pick a name and a " +
                "username ending in 'bot'. BotFather replies with a token. " +
                "Treat that token like a password — anyone with it controls your bot."
        ))
        tokenField = EditText(this).apply {
            hint = "Bot token (from BotFather)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.botToken)
        }
        root.addView(tokenField)

        root.addView(label("Step 2 — Find your chat ID", 18f, bold = true))
        root.addView(label(
            "Open your new bot in Telegram and send it any message (e.g. 'hi'). " +
                "Then tap Detect below."
        ))
        chatIdField = EditText(this).apply {
            hint = "Chat ID (numbers)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            if (prefs.chatId != 0L) setText(prefs.chatId.toString())
        }
        root.addView(chatIdField)
        root.addView(button("Detect chat ID") { detectChatId() })
        root.addView(button("Save settings") { saveSettings() })
        root.addView(button("Send test message") { sendTest() })

        root.addView(label("Step 3 — Permissions", 18f, bold = true))
        root.addView(button("Grant notification access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        root.addView(button("Disable battery optimization for this app") {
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
        root.addView(button("Grant Do Not Disturb access (optional, for 'dnd' command)") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        })

        root.addView(label("Step 4 — Run it", 18f, bold = true))
        toggleButton = button("") { toggleService() }
        root.addView(toggleButton)
        statusLabel = label("")
        root.addView(statusLabel)

        root.addView(label("AiDot lights (optional)", 18f, bold = true))
        root.addView(label(
            "Control your AiDot bulbs from your watch: send 'lights on', " +
                "'lights off', 'lights 50', 'lights red', 'lights warm' to " +
                "your bot. Enter the same email + password as the AiDot app. " +
                "They are stored encrypted on this phone only and sent only " +
                "to AiDot to fetch your bulb list; the bulbs themselves are " +
                "controlled directly over your home Wi-Fi. Phone and bulbs " +
                "must be on the same Wi-Fi network."
        ))
        aidotEmailField = EditText(this).apply {
            hint = "AiDot email"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setText(prefs.aidotEmail)
        }
        root.addView(aidotEmailField)
        aidotPasswordField = EditText(this).apply {
            hint = "AiDot password"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.aidotPassword)
        }
        root.addView(aidotPasswordField)
        root.addView(button("Save AiDot login") { saveAiDotLogin() })
        root.addView(button("Find my bulbs") { findBulbs() })
        root.addView(button("Test: lights on") { testLights("on") })
        root.addView(button("Test: lights off") { testLights("off") })
        aidotStatusLabel = label(
            if (prefs.aidotEmail.isNotBlank())
                "AiDot login saved. Tap 'Find my bulbs' to check it."
            else "AiDot not set up yet."
        )
        root.addView(aidotStatusLabel)
        root.addView(label(
            "Bulb selection: leave all unchecked to control every bulb " +
                "that's reachable (offline/unplugged ones are skipped). " +
                "Check specific bulbs to control only those."
        ))
        aidotBulbList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(aidotBulbList)

        root.addView(label("Per-app filter", 18f, bold = true))
        root.addView(label(
            "Checked apps forward notifications to your watch. " +
                "Telegram itself is always skipped (loop prevention)."
        ))
        addAppFilterList(root)

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        if (::statusLabel.isInitialized) refreshStatus()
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
            val check = CheckBox(this).apply {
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
            }
            root.addView(check)
        }
    }

    private fun saveSettings(): Boolean {
        val token = tokenField.text.toString().trim()
        val chatId = chatIdField.text.toString().trim().toLongOrNull() ?: 0L
        if (token.isBlank()) {
            toast("Paste your bot token first.")
            return false
        }
        prefs.botToken = token
        prefs.chatId = chatId
        toast("Saved.")
        refreshStatus()
        return true
    }

    private fun detectChatId() {
        val token = tokenField.text.toString().trim()
        if (token.isBlank()) {
            toast("Paste your bot token first.")
            return
        }
        toast("Checking…")
        thread {
            val api = TelegramApi(token)
            val username = api.getMe()
            val chatId = api.detectChatId()
            runOnUiThread {
                when {
                    username == null ->
                        toast("Token didn't work. Double-check it with BotFather.")
                    chatId == null ->
                        toast("Bot @$username is alive, but no message found. " +
                            "Send your bot a message in Telegram, then tap Detect again.")
                    else -> {
                        chatIdField.setText(chatId.toString())
                        prefs.botToken = token
                        prefs.chatId = chatId
                        toast("Found you! Chat ID saved for bot @$username.")
                        refreshStatus()
                    }
                }
            }
        }
    }

    private fun sendTest() {
        if (!saveSettings()) return
        if (prefs.chatId == 0L) {
            toast("Detect or enter your chat ID first.")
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
                toast("Detect or enter your chat ID first.")
                return
            }
            prefs.serviceEnabled = true
            BridgeService.start(this)
            toast("Bridge started.")
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        val listenerOk = BridgeNotificationListener.instance != null
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        toggleButton.text = if (prefs.serviceEnabled) "Stop bridge" else "Start bridge"
        statusLabel.text = buildString {
            append("Bot configured: ").append(if (prefs.isConfigured()) "yes" else "no").append("\n")
            append("Bridge running: ").append(if (prefs.serviceEnabled) "yes" else "no").append("\n")
            append("Notification access: ").append(if (listenerOk) "on" else "OFF — grant it above").append("\n")
            append("Battery optimization exempt: ").append(if (batteryOk) "yes" else "no — recommended").append("\n")
            append("DND access: ").append(
                if (nm.isNotificationPolicyAccessGranted) "granted" else "not granted (optional)"
            )
        }
    }

    private fun saveAiDotLogin(): Boolean {
        val email = aidotEmailField.text.toString().trim()
        val password = aidotPasswordField.text.toString()
        if (email.isBlank() || password.isBlank()) {
            toast("Enter your AiDot email and password first.")
            return false
        }
        prefs.aidotEmail = email
        prefs.aidotPassword = password
        aidotStatusLabel.text = "AiDot login saved. Tap 'Find my bulbs' to check it."
        toast("AiDot login saved (encrypted on this phone).")
        return true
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
            val check = CheckBox(this).apply {
                text = bulb.name + (bulb.modelId?.let { " ($it)" } ?: "")
                isChecked = bulb.id in prefs.aidotSelectedBulbIds
                setOnCheckedChangeListener { _, checked ->
                    val sel = prefs.aidotSelectedBulbIds.toMutableSet()
                    if (checked) sel.add(bulb.id) else sel.remove(bulb.id)
                    prefs.aidotSelectedBulbIds = sel
                }
            }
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

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
