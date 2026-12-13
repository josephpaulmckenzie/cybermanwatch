package com.joseph.cybermanwatch

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Settings storage. The bot token is encrypted with an AndroidKeyStore
 * AES-GCM key before it touches disk. The token is never logged.
 */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("spark_bridge", Context.MODE_PRIVATE)

    var botToken: String
        get() = decrypt(sp.getString(KEY_TOKEN, null))
        set(value) {
            sp.edit().putString(KEY_TOKEN, encrypt(value.trim())).apply()
        }

    var chatId: Long
        get() = sp.getLong(KEY_CHAT_ID, 0L)
        set(value) = sp.edit().putLong(KEY_CHAT_ID, value).apply()

    var serviceEnabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_ENABLED, value).apply()

    var updateOffset: Long
        get() = sp.getLong(KEY_OFFSET, 0L)
        set(value) = sp.edit().putLong(KEY_OFFSET, value).apply()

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
        get() = decrypt(sp.getString(KEY_AIDOT_EMAIL, null))
        set(value) {
            // Changing the account invalidates the cached session/bulbs.
            if (value.trim() != aidotEmail) clearAiDotCache()
            sp.edit().putString(KEY_AIDOT_EMAIL, encrypt(value.trim())).apply()
        }

    var aidotPassword: String
        get() = decrypt(sp.getString(KEY_AIDOT_PASSWORD, null))
        set(value) {
            if (value != aidotPassword) clearAiDotCache()
            sp.edit().putString(KEY_AIDOT_PASSWORD, encrypt(value)).apply()
        }

    /**
     * Cached AiDot session + bulb list (JSON, encrypted like the token:
     * it contains per-bulb local keys). Lets lights commands skip the
     * cloud login/list fetch and talk straight to the bulb.
     */
    var aidotCacheJson: String
        get() = decrypt(sp.getString(KEY_AIDOT_CACHE, null))
        set(value) { sp.edit().putString(KEY_AIDOT_CACHE, encrypt(value)).apply() }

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

    // --- AES-GCM via AndroidKeyStore ---

    private fun key(): SecretKey {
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

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
        } catch (e: Exception) {
            "" // fail closed rather than storing plaintext
        }
    }

    private fun decrypt(stored: String?): String {
        if (stored.isNullOrEmpty() || !stored.contains(":")) return ""
        return try {
            val (ivB64, ctB64) = stored.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    companion object {
        private const val KEY_ALIAS = "spark_bridge_token_key"
        private const val KEY_TOKEN = "bot_token_enc"
        private const val KEY_CHAT_ID = "chat_id"
        private const val KEY_ENABLED = "service_enabled"
        private const val KEY_OFFSET = "update_offset"
        private const val KEY_DENIED = "denied_packages"
        private const val KEY_ALLOWED = "allowed_packages"
        private const val KEY_AIDOT_EMAIL = "aidot_email_enc"
        private const val KEY_AIDOT_PASSWORD = "aidot_password_enc"
        private const val KEY_AIDOT_BULBS = "aidot_selected_bulbs"
        private const val KEY_AIDOT_TERMINAL = "aidot_terminal_id"
        private const val KEY_AIDOT_CACHE = "aidot_cache_enc"
    }
}
