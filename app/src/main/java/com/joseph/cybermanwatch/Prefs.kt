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
        set(value) = sp.edit().putBoolean(KEY_ENABLED, value).apply()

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
