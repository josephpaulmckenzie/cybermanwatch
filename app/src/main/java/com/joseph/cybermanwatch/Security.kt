package com.joseph.cybermanwatch

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secure one-time chat pairing (1.3.2).
 *
 * The app generates a short-lived random code; the user sends that exact
 * code to their bot from the chat they want to authorize. Only an exact
 * match inside the TTL pairs that chat. This replaces the old
 * "most recent messager wins" detection, which would happily authorize
 * a stranger who messaged the bot first.
 *
 * State is in-memory only: an app restart while pairing is pending
 * simply forgets the challenge (nothing becomes trusted). The code is
 * never logged and never persisted.
 */
class PairingManager(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom(),
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS
) {
    enum class Result { SUCCESS, INVALID, EXPIRED, NO_PENDING, TOO_MANY_ATTEMPTS }

    private var pendingCode: String? = null
    private var expiresAtMs: Long = 0
    private var attempts: Int = 0

    /** Starts (or restarts) pairing and returns the code to show the user. */
    @Synchronized
    fun start(): String {
        val code = buildString(CODE_LENGTH) {
            repeat(CODE_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
        pendingCode = code
        expiresAtMs = clockMs() + ttlMs
        attempts = 0
        return code
    }

    @Synchronized
    fun isPending(): Boolean {
        if (pendingCode == null) return false
        if (clockMs() > expiresAtMs) {
            clearLocked()
            return false
        }
        return true
    }

    @Synchronized
    fun cancel() = clearLocked()

    /**
     * Checks a candidate message text against the pending challenge.
     * A correct code is consumed (single-use). Wrong codes count toward
     * [maxAttempts]; hitting the cap invalidates the challenge.
     */
    @Synchronized
    fun tryPair(candidateText: String): Result {
        val code = pendingCode ?: return Result.NO_PENDING
        if (clockMs() > expiresAtMs) {
            clearLocked()
            return Result.EXPIRED
        }
        val candidate = normalize(candidateText)
        val matches = MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            code.toByteArray(Charsets.UTF_8)
        )
        if (matches) {
            clearLocked()
            return Result.SUCCESS
        }
        attempts++
        if (attempts >= maxAttempts) {
            clearLocked()
            return Result.TOO_MANY_ATTEMPTS
        }
        return Result.INVALID
    }

    private fun clearLocked() {
        pendingCode = null
        expiresAtMs = 0
        attempts = 0
    }

    companion object {
        const val CODE_LENGTH = 8
        const val DEFAULT_TTL_MS = 5 * 60 * 1000L
        const val DEFAULT_MAX_ATTEMPTS = 5
        // Unambiguous alphabet (no 0/O, 1/I/L) for reading off a phone screen.
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

        /** True if [text] looks like a pairing-code attempt worth checking. */
        fun looksLikeCode(text: String): Boolean {
            val n = normalize(text)
            return n.length == CODE_LENGTH && n.all { it in ALPHABET }
        }

        fun normalize(text: String): String =
            text.trim().uppercase().replace("-", "").replace(" ", "")
    }
}

/**
 * AES-GCM secret box. Pure JVM logic (key supplied by caller) so it is
 * unit-testable with a software key; on device the key comes from
 * AndroidKeyStore. Format is "base64(iv):base64(ciphertext)" — identical
 * to what Prefs stored before 1.3.2, so existing credentials still read.
 *
 * Failures THROW. Callers must not claim a secret was saved unless
 * encrypt + persistence both succeeded, and must never fall back to
 * storing plaintext.
 */
object SecretBox {
    class SecretException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    fun encrypt(key: SecretKey, plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv ?: throw SecretException("cipher produced no IV")
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(iv) + ":" +
                Base64.getEncoder().encodeToString(ct)
        } catch (e: SecretException) {
            throw e
        } catch (e: Exception) {
            throw SecretException("encryption failed", e)
        }
    }

    /** Returns "" only for null/empty input; corrupt data throws. */
    fun decrypt(key: SecretKey, stored: String?): String {
        if (stored.isNullOrEmpty()) return ""
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) throw SecretException("stored secret is malformed")
        return try {
            val iv = Base64.getDecoder().decode(parts[0])
            val ct = Base64.getDecoder().decode(parts[1])
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            // Covers corrupted ciphertext, wrong/missing/invalidated key,
            // and GCM tag mismatch. Never return partial plaintext.
            throw SecretException("decryption failed", e)
        }
    }
}

/** Pure polling decisions, extracted for tests. */
object PollPolicy {
    /** Commands older than this are stale and must not execute on resume. */
    const val MAX_COMMAND_AGE_SEC = 5 * 60L

    /** True if this update was already consumed (duplicate/redelivery). */
    fun isDuplicate(updateId: Long, offset: Long): Boolean = updateId < offset

    /**
     * True if a message is too old to execute. dateSec == 0 means the
     * sender gave no date (shouldn't happen for messages); treat as fresh
     * rather than dropping a live command.
     */
    fun isStale(dateSec: Long, nowSec: Long): Boolean =
        dateSec > 0 && nowSec - dateSec > MAX_COMMAND_AGE_SEC

    /** Exponential backoff: 2s doubling to a 60s cap; retry_after wins. */
    fun nextBackoffMs(currentMs: Long, retryAfterSec: Long? = null): Long {
        if (retryAfterSec != null && retryAfterSec > 0) {
            return minOf(retryAfterSec * 1000, 300_000)
        }
        return minOf(currentMs * 2, 60_000)
    }

    /**
     * Authorized-chat gate for messages AND callbacks. In a private chat
     * the sender id equals the chat id; enforcing both stops a group chat
     * id (if ever configured) from letting every member control the phone.
     * fromId == 0 means unknown sender (e.g. some callback shapes) — the
     * chat check still applies.
     */
    fun isAuthorized(chatId: Long, fromId: Long, authorizedChatId: Long): Boolean {
        if (authorizedChatId == 0L) return false
        if (chatId != authorizedChatId) return false
        if (fromId != 0L && fromId != authorizedChatId) return false
        return true
    }
}

/** Pure reply-target expiry policy. */
object ReplyPolicy {
    const val MAX_AGE_MS = 30 * 60 * 1000L
    fun isExpired(postedAtMs: Long, nowMs: Long): Boolean =
        postedAtMs <= 0 || nowMs - postedAtMs > MAX_AGE_MS
}

/**
 * Secret display masking (v2.0.5). Screenshots are allowed again
 * (Joseph's call), so every secret renders as fixed dots by default
 * and is only revealed on an explicit tap, auto-remasking after
 * [REVEAL_MS] or when the screen pauses. Fixed dot count so the mask
 * doesn't leak the secret's length.
 */
object SecretMask {
    const val REVEAL_MS = 15_000L
    const val DOTS = "••••••••••••"

    /** Masked form of a secret; empty stays empty (nothing to hide). */
    fun mask(secret: String): String = if (secret.isEmpty()) "" else DOTS

    /** "Label: ••••" line, or [emptyText] when there is no secret. */
    fun labeled(label: String, secret: String, emptyText: String): String =
        if (secret.isEmpty()) emptyText else "$label: $DOTS"
}
