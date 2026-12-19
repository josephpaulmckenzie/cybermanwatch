package com.joseph.cybermanwatch

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Settings storage. The bot token is encrypted with an AndroidKeyStore
 * AES-GCM key before it touches disk. The token is never logged.
 */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("spark_bridge", Context.MODE_PRIVATE)

    /**
     * Decrypts on read; returns "" when unset OR unreadable. If a stored
     * secret exists but cannot be decrypted (corrupt data, invalidated
     * Keystore key), [lastSecretError] says so — the ciphertext is left
     * untouched on disk rather than silently wiped.
     */
    @Volatile var lastSecretError: String? = null
        private set

    var botToken: String
        get() = readSecret(KEY_TOKEN)
        set(value) {
            check(saveSecret(KEY_TOKEN, value.trim())) {
                "Could not encrypt the bot token; it was NOT saved."
            }
        }

    fun hasStoredToken(): Boolean = !sp.getString(KEY_TOKEN, null).isNullOrEmpty()

    var chatId: Long
        get() = sp.getLong(KEY_CHAT_ID, 0L)
        set(value) = sp.edit().putLong(KEY_CHAT_ID, value).apply()

    var serviceEnabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        // commit(): if the OEM kills us right after Start/Stop, the
        // watchdog must read Joseph's actual last choice from disk.
        set(value) { sp.edit().putBoolean(KEY_ENABLED, value).commit() }

    // --- Bridge keep-alive (v2.0.1) ---

    /** Explicit-stop suppression: watchdog stays quiet until this time. */
    var watchdogSuppressUntilMs: Long
        get() = sp.getLong(KEY_WATCHDOG_SUPPRESS, 0L)
        set(value) { sp.edit().putLong(KEY_WATCHDOG_SUPPRESS, value).commit() }

    var lastRestartReason: String
        get() = sp.getString(KEY_LAST_RESTART_REASON, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_RESTART_REASON, value).apply()

    var lastRestartAtMs: Long
        get() = sp.getLong(KEY_LAST_RESTART_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_RESTART_AT, value).apply()

    // --- v2.0.4 diagnostics ---
    /** Heartbeat: persisted every minute while the bridge runs. */
    var lastAliveMs: Long
        get() = sp.getLong(KEY_LAST_ALIVE, 0L)
        set(value) { sp.edit().putLong(KEY_LAST_ALIVE, value).commit() }

    /** Longest recent dead gap (ms) seen at bridge start. */
    var lastGapMs: Long
        get() = sp.getLong(KEY_LAST_GAP, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_GAP, value).apply()

    var lastGapAtMs: Long
        get() = sp.getLong(KEY_LAST_GAP_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_GAP_AT, value).apply()

    /** ApplicationExitInfo summary of the previous process death. */
    var lastExitSummary: String
        get() = sp.getString(KEY_LAST_EXIT, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_EXIT, value).apply()

    var updateOffset: Long
        get() = sp.getLong(KEY_OFFSET, 0L)
        // commit(), not apply(): the offset is the duplicate-execution
        // guard, so it must reach disk before the command runs.
        set(value) { sp.edit().putLong(KEY_OFFSET, value).commit() }

    /** Packages the user explicitly turned OFF in the filter UI. */
    var deniedPackages: Set<String>
        get() = sp.getStringSet(KEY_DENIED, emptySet()) ?: emptySet()
        set(value) = sp.edit().putStringSet(KEY_DENIED, value).apply()

    /** Packages the user explicitly turned ON (overrides default-deny). */
    var allowedPackages: Set<String>
        get() = sp.getStringSet(KEY_ALLOWED, emptySet()) ?: emptySet()
        set(value) = sp.edit().putStringSet(KEY_ALLOWED, value).apply()

    fun isPackageAllowed(pkg: String): Boolean {
        if (pkg in deniedPackages) return false
        if (pkg in allowedPackages) return true
        return !NoiseFilter.isDefaultDenied(pkg)
    }

    fun isConfigured(): Boolean = botToken.isNotBlank() && chatId != 0L

    // --- AiDot (email + password encrypted like the bot token) ---

    var aidotEmail: String
        get() = readSecret(KEY_AIDOT_EMAIL)
        set(value) {
            // Changing the account invalidates the cached session/bulbs.
            if (value.trim() != aidotEmail) clearAiDotCache()
            check(saveSecret(KEY_AIDOT_EMAIL, value.trim())) {
                "Could not encrypt the AiDot email; it was NOT saved."
            }
        }

    var aidotPassword: String
        get() = readSecret(KEY_AIDOT_PASSWORD)
        set(value) {
            if (value != aidotPassword) clearAiDotCache()
            check(saveSecret(KEY_AIDOT_PASSWORD, value)) {
                "Could not encrypt the AiDot password; it was NOT saved."
            }
        }

    /**
     * Cached AiDot session + bulb list (JSON, encrypted like the token:
     * it contains per-bulb local keys). Lets lights commands skip the
     * cloud login/list fetch and talk straight to the bulb.
     */
    var aidotCacheJson: String
        get() = readSecret(KEY_AIDOT_CACHE)
        set(value) {
            // Cache is re-fetchable, so a failed save just drops the cache
            // (never plaintext, never a false "saved" for credentials).
            if (!saveSecret(KEY_AIDOT_CACHE, value)) clearAiDotCache()
        }

    fun clearAiDotCache() {
        sp.edit().remove(KEY_AIDOT_CACHE).apply()
    }

    /** Bulb ids selected in settings; empty = control all reachable bulbs. */
    var aidotSelectedBulbIds: Set<String>
        get() = sp.getStringSet(KEY_AIDOT_BULBS, emptySet()) ?: emptySet()
        set(value) = sp.edit().putStringSet(KEY_AIDOT_BULBS, value).apply()

    var aidotTerminalId: String
        get() = sp.getString(KEY_AIDOT_TERMINAL, "") ?: ""
        set(value) = sp.edit().putString(KEY_AIDOT_TERMINAL, value).apply()

    // --- CybermanMac (Mac control from the watch; LAN only) ---

    var macHost: String
        get() = sp.getString(KEY_MAC_HOST, "") ?: ""
        set(value) = sp.edit().putString(KEY_MAC_HOST, value.trim()).apply()

    var macPort: Int
        get() = sp.getInt(KEY_MAC_PORT, 8765)
        set(value) = sp.edit().putInt(KEY_MAC_PORT, value).apply()

    /** CybermanMac pairing token, encrypted like the bot token. */
    var macToken: String
        get() = readSecret(KEY_MAC_TOKEN)
        set(value) {
            check(saveSecret(KEY_MAC_TOKEN, value.trim())) {
                "Could not encrypt the Mac pairing token; it was NOT saved."
            }
        }

    /** SHA-256 fingerprint (64 hex) of the CybermanMac agent's TLS
     *  certificate (:8765, v2.4.2), pinned at pairing. Not a secret.
     *  Empty = legacy plain HTTP (warned in Settings); non-empty =
     *  pinned HTTPS only, never downgrade. Distinct from
     *  [macTlsFingerprint] below, which pins Command Center's LAN
     *  camera endpoint (:8772) — the two certificates differ. */
    var macAgentTlsFingerprint: String
        get() = sp.getString(KEY_MAC_AGENT_TLS_FINGERPRINT, "") ?: ""
        set(value) = sp.edit()
            .putString(KEY_MAC_AGENT_TLS_FINGERPRINT,
                TlsPin.normalize(value) ?: value.trim()).apply()

    /** SHA-256 fingerprint (64 hex) of Command Center's LAN TLS
     *  certificate, pinned at pairing. Not a secret. Empty = not
     *  paired for TLS; Mac-camera calls then fail closed. */
    var macTlsFingerprint: String
        get() = sp.getString(KEY_MAC_TLS_FINGERPRINT, "") ?: ""
        set(value) = sp.edit()
            .putString(KEY_MAC_TLS_FINGERPRINT,
                TlsPin.normalize(value) ?: value.trim()).apply()

    fun isMacConfigured(): Boolean = macHost.isNotBlank() && macToken.isNotBlank()

    // --- Spark relay (ntfy.envs.net pipe; topic is the only secret) ---

    /** Relay topic, encrypted at rest: knowing it lets anyone read/post. */
    var relayTopic: String
        get() = readSecret(KEY_RELAY_TOPIC)
        set(value) {
            check(saveSecret(KEY_RELAY_TOPIC, value.trim())) {
                "Could not encrypt the relay topic; it was NOT saved."
            }
        }

    /** ntfy poll cursor (epoch seconds) for relay replies. */
    var relayLastSeenSec: Long
        get() = sp.getLong(KEY_RELAY_SEEN, 0L)
        set(value) = sp.edit().putLong(KEY_RELAY_SEEN, value).apply()

    // --- Lights timer (persisted so it survives bridge restart) ---

    var lightsTimerDeadlineMs: Long
        get() = sp.getLong(KEY_LIGHTS_TIMER_DEADLINE, 0L)
        set(value) { sp.edit().putLong(KEY_LIGHTS_TIMER_DEADLINE, value).commit() }

    var lightsTimerAction: String
        get() = sp.getString(KEY_LIGHTS_TIMER_ACTION, "") ?: ""
        set(value) { sp.edit().putString(KEY_LIGHTS_TIMER_ACTION, value).commit() }

    // --- Battery guardian (v1.6) ---

    var batteryAlertsEnabled: Boolean
        get() = sp.getBoolean(KEY_BATTERY_ALERTS, true)
        set(value) = sp.edit().putBoolean(KEY_BATTERY_ALERTS, value).apply()

    /** Which low-battery thresholds already alerted this discharge cycle. */
    var batteryAlerted20: Boolean
        get() = sp.getBoolean(KEY_BATTERY_ALERTED_20, false)
        set(value) { sp.edit().putBoolean(KEY_BATTERY_ALERTED_20, value).commit() }

    var batteryAlerted10: Boolean
        get() = sp.getBoolean(KEY_BATTERY_ALERTED_10, false)
        set(value) { sp.edit().putBoolean(KEY_BATTERY_ALERTED_10, value).commit() }

    // --- Clipboard Time Machine (v1.8) ---

    /**
     * Clip history JSON, encrypted like the bot token: clipboard
     * contents are exactly the kind of thing that must not sit in
     * plaintext prefs. If encryption fails the save is dropped
     * (history just doesn't persist) — never plaintext.
     */
    var clipHistoryJson: String
        get() = readSecret(KEY_CLIP_HISTORY)
        set(value) {
            if (value.isEmpty()) {
                sp.edit().remove(KEY_CLIP_HISTORY).apply()
            } else if (!saveSecret(KEY_CLIP_HISTORY, value)) {
                android.util.Log.w(
                    "CybermanWatch", "clip history not saved: $lastSecretError")
            }
        }

    // --- Command Center phone API (v1.9, LAN only, default OFF) ---

    var phoneApiEnabled: Boolean
        get() = sp.getBoolean(KEY_PHONE_API_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_PHONE_API_ENABLED, value).apply()

    /**
     * SHA-256 hash of the Command Center API token — the token itself
     * is shown once at generation and never stored. Regenerating
     * replaces the hash, which revokes the old token.
     */
    var phoneApiTokenHash: String
        get() = sp.getString(KEY_PHONE_API_TOKEN_HASH, "") ?: ""
        set(value) { sp.edit().putString(KEY_PHONE_API_TOKEN_HASH, value).commit() }

    /**
     * Rollback only: serve the phone API over plain HTTP instead of
     * pinned TLS. Default OFF (TLS on). Exists so a bad certificate
     * or a Command Center without the fingerprint yet can't lock
     * Joseph out; flipping it is always an explicit user action —
     * the app never downgrades on its own.
     */
    var phoneApiHttpRollback: Boolean
        get() = sp.getBoolean(KEY_PHONE_API_HTTP_ROLLBACK, false)
        set(value) = sp.edit()
            .putBoolean(KEY_PHONE_API_HTTP_ROLLBACK, value).apply()

    // --- CybermanServer (jailbroken iPhone 7, LAN only) ---

    var serverHost: String
        get() = sp.getString(KEY_SERVER_HOST, DEFAULT_SERVER_HOST)
            ?: DEFAULT_SERVER_HOST
        set(value) = sp.edit().putString(KEY_SERVER_HOST, value.trim()).apply()

    var serverPort: Int
        get() = sp.getInt(KEY_SERVER_PORT, 8000)
        set(value) = sp.edit().putInt(KEY_SERVER_PORT, value).apply()

    /** CybermanServer v5 bearer token, encrypted like the Mac token. */
    var serverToken: String
        get() = readSecret(KEY_SERVER_TOKEN)
        set(value) {
            check(saveSecret(KEY_SERVER_TOKEN, value.trim())) {
                "Could not encrypt the CybermanServer token; " +
                    "it was NOT saved."
            }
        }

    /** SHA-256 fingerprint (64 hex) of CybermanServer v5's TLS
     *  certificate, pinned at pairing. Not a secret. Empty = not
     *  paired; server calls then fail closed, nothing is sent. */
    var serverTlsFingerprint: String
        get() = sp.getString(KEY_SERVER_TLS_FINGERPRINT, "") ?: ""
        set(value) = sp.edit()
            .putString(KEY_SERVER_TLS_FINGERPRINT,
                TlsPin.normalize(value) ?: value.trim()).apply()

    fun isServerPaired(): Boolean =
        serverHost.isNotBlank() && serverToken.isNotBlank() &&
            TlsPin.isValid(serverTlsFingerprint)

    // --- Security camera (v2.0, default OFF, explicit arm only) ---

    /**
     * Persisted armed flag: an armed camera re-arms when the bridge
     * restarts. Only ever set by an explicit arm command/button/API
     * call; disarming clears it. commit() so a crash right after
     * arming doesn't lose the state.
     */
    var cameraArmed: Boolean
        get() = sp.getBoolean(KEY_CAMERA_ARMED, false)
        set(value) { sp.edit().putBoolean(KEY_CAMERA_ARMED, value).commit() }

    var cameraFront: Boolean
        get() = sp.getBoolean(KEY_CAMERA_FRONT, false)
        set(value) = sp.edit().putBoolean(KEY_CAMERA_FRONT, value).apply()

    var cameraSensitivity: String
        get() = sp.getString(KEY_CAMERA_SENSITIVITY, "MEDIUM") ?: "MEDIUM"
        set(value) = sp.edit().putString(KEY_CAMERA_SENSITIVITY, value).apply()

    /**
     * Phone camera capture mode wire value (v2.1.8):
     * "photo" | "photo_video" | "video". Default photo_video.
     * The Mac camera's mode lives on the Mac (LAN), not here.
     */
    var cameraCaptureMode: String
        get() = sp.getString(KEY_CAMERA_CAPTURE_MODE, "photo_video")
            ?: "photo_video"
        set(value) = sp.edit()
            .putString(KEY_CAMERA_CAPTURE_MODE, value).apply()

    // --- AES-GCM via AndroidKeyStore (see SecretBox) ---

    /**
     * Encrypts then persists with commit(). Returns true only if both
     * succeeded. On failure the previous stored value is left intact.
     */
    private fun saveSecret(key: String, plain: String): Boolean {
        val encrypted = try {
            SecretBox.encrypt(key(), plain)
        } catch (e: Exception) {
            lastSecretError = "encryption failed (${e.javaClass.simpleName})"
            return false
        }
        val ok = sp.edit().putString(key, encrypted).commit()
        if (ok) lastSecretError = null
        else lastSecretError = "could not persist encrypted secret"
        return ok
    }

    private fun readSecret(key: String): String {
        val stored = sp.getString(key, null)
        if (stored.isNullOrEmpty()) return ""
        return try {
            val plain = SecretBox.decrypt(key(), stored)
            lastSecretError = null
            plain
        } catch (e: Exception) {
            // Corrupt ciphertext or missing/invalidated Keystore key.
            // Report it; do not wipe the stored value.
            lastSecretError = "stored secret could not be decrypted " +
                "(${e.javaClass.simpleName}); re-enter it in settings"
            ""
        }
    }

    private fun key(): SecretKey = synchronized(KEY_LOCK) { keyLocked() }

    private fun keyLocked(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        // Serializes lazy Keystore key generation across threads so two
        // first-run callers can't generate competing keys.
        private val KEY_LOCK = Any()
        private const val KEY_ALIAS = "spark_bridge_token_key"
        private const val KEY_TOKEN = "bot_token_enc"
        private const val KEY_CHAT_ID = "chat_id"
        private const val KEY_ENABLED = "service_enabled"
        private const val KEY_WATCHDOG_SUPPRESS = "watchdog_suppress_until_ms"
        private const val KEY_LAST_RESTART_REASON = "last_restart_reason"
        private const val KEY_LAST_RESTART_AT = "last_restart_at_ms"
        private const val KEY_LAST_ALIVE = "last_alive_ms"
        private const val KEY_LAST_GAP = "last_gap_ms"
        private const val KEY_LAST_GAP_AT = "last_gap_at_ms"
        private const val KEY_LAST_EXIT = "last_exit_summary"
        private const val KEY_OFFSET = "update_offset"
        private const val KEY_DENIED = "denied_packages"
        private const val KEY_ALLOWED = "allowed_packages"
        private const val KEY_AIDOT_EMAIL = "aidot_email_enc"
        private const val KEY_AIDOT_PASSWORD = "aidot_password_enc"
        private const val KEY_AIDOT_BULBS = "aidot_selected_bulbs"
        private const val KEY_AIDOT_TERMINAL = "aidot_terminal_id"
        private const val KEY_AIDOT_CACHE = "aidot_cache_enc"
        private const val KEY_MAC_TLS_FINGERPRINT = "mac_tls_fingerprint"
        private const val KEY_MAC_AGENT_TLS_FINGERPRINT =
            "mac_agent_tls_fingerprint"
        private const val KEY_MAC_HOST = "mac_host"
        private const val KEY_MAC_PORT = "mac_port"
        private const val KEY_MAC_TOKEN = "mac_token_enc"
        private const val KEY_RELAY_TOPIC = "relay_topic_enc"
        private const val KEY_RELAY_SEEN = "relay_last_seen_sec"
        private const val KEY_LIGHTS_TIMER_DEADLINE = "lights_timer_deadline_ms"
        private const val KEY_LIGHTS_TIMER_ACTION = "lights_timer_action"
        private const val KEY_BATTERY_ALERTS = "battery_alerts_enabled"
        private const val KEY_BATTERY_ALERTED_20 = "battery_alerted_20"
        private const val KEY_BATTERY_ALERTED_10 = "battery_alerted_10"
        private const val KEY_CLIP_HISTORY = "clip_history_enc"
        private const val KEY_PHONE_API_ENABLED = "phone_api_enabled"
        private const val KEY_PHONE_API_TOKEN_HASH = "phone_api_token_hash"
        private const val KEY_PHONE_API_HTTP_ROLLBACK =
            "phone_api_http_rollback"
        private const val KEY_SERVER_HOST = "cybermanserver_host"
        private const val KEY_SERVER_PORT = "cybermanserver_port"
        private const val KEY_SERVER_TOKEN = "cybermanserver_token_enc"
        private const val KEY_SERVER_TLS_FINGERPRINT =
            "cybermanserver_tls_fingerprint"
        private const val KEY_CAMERA_ARMED = "security_camera_armed"
        private const val KEY_CAMERA_FRONT = "security_camera_front"
        private const val KEY_CAMERA_SENSITIVITY = "security_camera_sensitivity"
        private const val KEY_CAMERA_CAPTURE_MODE = "security_camera_capture_mode"
        const val DEFAULT_SERVER_HOST = "192.168.254.82"
    }
}
