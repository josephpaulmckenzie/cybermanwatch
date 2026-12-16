package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecurityTest {

    // --- Pairing ---

    private fun manager(now: LongArray): PairingManager =
        PairingManager(clockMs = { now[0] }, random = SecureRandom(byteArrayOf(1, 2, 3)))

    @Test
    fun pairingCorrectCodeSucceedsOnce() {
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        assertEquals(PairingManager.CODE_LENGTH, code.length)
        assertTrue(PairingManager.looksLikeCode(code))
        assertEquals(PairingManager.Result.SUCCESS, pm.tryPair(code.lowercase()))
        // Single-use: the same code can never pair again.
        assertEquals(PairingManager.Result.NO_PENDING, pm.tryPair(code))
        assertFalse(pm.isPending())
    }

    @Test
    fun pairingWrongCodeRejectedThenRightCodeWorks() {
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        val wrong = if (code.startsWith("A")) "B" + code.drop(1) else "A" + code.drop(1)
        assertEquals(PairingManager.Result.INVALID, pm.tryPair(wrong))
        assertTrue(pm.isPending())
        assertEquals(PairingManager.Result.SUCCESS, pm.tryPair(code))
    }

    @Test
    fun pairingExpires() {
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        now[0] += PairingManager.DEFAULT_TTL_MS + 1
        assertFalse(pm.isPending())
        assertEquals(PairingManager.Result.NO_PENDING, pm.tryPair(code))
    }

    @Test
    fun pairingExpiredResultWhenCheckedBeforeIsPending() {
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        now[0] += PairingManager.DEFAULT_TTL_MS + 1
        assertEquals(PairingManager.Result.EXPIRED, pm.tryPair(code))
    }

    @Test
    fun pairingTooManyAttemptsInvalidates() {
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        val wrong = if (code.startsWith("A")) "B" + code.drop(1) else "A" + code.drop(1)
        repeat(PairingManager.DEFAULT_MAX_ATTEMPTS - 1) {
            assertEquals(PairingManager.Result.INVALID, pm.tryPair(wrong))
        }
        assertEquals(PairingManager.Result.TOO_MANY_ATTEMPTS, pm.tryPair(wrong))
        // Even the right code is dead now.
        assertEquals(PairingManager.Result.NO_PENDING, pm.tryPair(code))
    }

    @Test
    fun pairingCompetingChatsOnlyCodeHolderWins() {
        // Two chats race: stranger guesses wrong, owner sends the code.
        // (Chat identity is enforced by the caller pairing only the chat
        // whose message matched; here the manager must not consume the
        // challenge on the stranger's wrong guess.)
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        assertEquals(PairingManager.Result.INVALID, pm.tryPair("ZZZZZZZZ"))
        assertEquals(PairingManager.Result.SUCCESS, pm.tryPair(code))
        // Stranger replaying the owner's code afterwards gets nothing.
        assertEquals(PairingManager.Result.NO_PENDING, pm.tryPair(code))
    }

    @Test
    fun pairingCancellation() {
        val now = longArrayOf(1_000)
        val pm = manager(now)
        val code = pm.start()
        pm.cancel()
        assertFalse(pm.isPending())
        assertEquals(PairingManager.Result.NO_PENDING, pm.tryPair(code))
    }

    @Test
    fun pairingRestartWhilePendingTrustsNothing() {
        val now = longArrayOf(1_000)
        val code = manager(now).start()
        // Simulated app restart: a fresh manager has no pending challenge,
        // so the old code cannot pair anyone.
        val afterRestart = manager(now)
        assertFalse(afterRestart.isPending())
        assertEquals(PairingManager.Result.NO_PENDING, afterRestart.tryPair(code))
    }

    @Test
    fun pairingCodesAreRandomAndUnambiguous() {
        val pm = PairingManager()
        val codes = (1..50).map { pm.start() }.toSet()
        assertTrue(codes.size > 45)
        for (c in codes) {
            assertTrue(c.none { it in "01OIL" })
            assertTrue(PairingManager.looksLikeCode(c))
        }
        assertFalse(PairingManager.looksLikeCode("hi"))
        assertFalse(PairingManager.looksLikeCode("menu"))
    }

    // --- SecretBox (software key; device uses AndroidKeyStore) ---

    private fun softwareKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun secretRoundTrip() {
        val key = softwareKey()
        val stored = SecretBox.encrypt(key, "123456:fake-token-value")
        assertNotEquals("123456:fake-token-value", stored)
        assertEquals("123456:fake-token-value", SecretBox.decrypt(key, stored))
        // Fresh IV per encryption.
        assertNotEquals(stored, SecretBox.encrypt(key, "123456:fake-token-value"))
        assertEquals("", SecretBox.encrypt(key, ""))
        assertEquals("", SecretBox.decrypt(key, ""))
        assertEquals("", SecretBox.decrypt(key, null))
    }

    @Test
    fun secretCorruptedCiphertextThrows() {
        val key = softwareKey()
        val stored = SecretBox.encrypt(key, "hunter2-fake")
        val (iv, ct) = stored.split(":", limit = 2)
        val flipped = (if (ct[0] == 'A') 'B' else 'A') + ct.drop(1)
        try {
            SecretBox.decrypt(key, "$iv:$flipped")
            fail("corrupted ciphertext must throw, not return plaintext")
        } catch (expected: SecretBox.SecretException) { }
        try {
            SecretBox.decrypt(key, "not-a-secret")
            fail("malformed stored value must throw")
        } catch (expected: SecretBox.SecretException) { }
        try {
            SecretBox.decrypt(key, "!!!:@@@")
            fail("invalid base64 must throw")
        } catch (expected: SecretBox.SecretException) { }
    }

    @Test
    fun secretWrongOrMissingKeyThrows() {
        val stored = SecretBox.encrypt(softwareKey(), "fake-password")
        try {
            SecretBox.decrypt(softwareKey(), stored)
            fail("decrypting with a different (e.g. regenerated) key must throw")
        } catch (expected: SecretBox.SecretException) { }
    }

    // --- Poll policy ---

    @Test
    fun duplicateUpdatesNeverReexecute() {
        assertTrue(PollPolicy.isDuplicate(10, 11))
        assertTrue(PollPolicy.isDuplicate(10, 100))
        assertFalse(PollPolicy.isDuplicate(11, 11))
        assertFalse(PollPolicy.isDuplicate(12, 11))
    }

    @Test
    fun staleCommandsSkipped() {
        val now = 1_700_000_000L
        assertFalse(PollPolicy.isStale(now - 60, now))
        assertTrue(PollPolicy.isStale(now - PollPolicy.MAX_COMMAND_AGE_SEC - 1, now))
        assertTrue(PollPolicy.isStale(now - 86_400, now)) // queued ~24h
        assertFalse(PollPolicy.isStale(0, now)) // unknown date: don't drop live cmd
    }

    @Test
    fun backoffScheduleAndRetryAfter() {
        assertEquals(4_000, PollPolicy.nextBackoffMs(2_000))
        assertEquals(60_000, PollPolicy.nextBackoffMs(40_000))
        assertEquals(60_000, PollPolicy.nextBackoffMs(60_000))
        assertEquals(30_000, PollPolicy.nextBackoffMs(2_000, retryAfterSec = 30))
        assertEquals(300_000, PollPolicy.nextBackoffMs(2_000, retryAfterSec = 99_999))
    }

    @Test
    fun authorizedChatGateMessagesAndCallbacks() {
        val me = 424242L
        assertTrue(PollPolicy.isAuthorized(me, me, me))
        assertTrue(PollPolicy.isAuthorized(me, 0, me)) // unknown sender shape
        assertFalse(PollPolicy.isAuthorized(999, 999, me)) // stranger chat
        assertFalse(PollPolicy.isAuthorized(me, 999, me)) // group member != owner
        assertFalse(PollPolicy.isAuthorized(0, 0, me)) // inline-mode callback
        assertFalse(PollPolicy.isAuthorized(me, me, 0)) // nothing paired yet
    }

    // --- Reply expiry ---

    @Test
    fun replyTargetExpiry() {
        val now = 10_000_000L
        assertFalse(ReplyPolicy.isExpired(now - 60_000, now))
        assertTrue(ReplyPolicy.isExpired(now - ReplyPolicy.MAX_AGE_MS - 1, now))
        assertTrue(ReplyPolicy.isExpired(0, now))
    }

    // --- Deduper unmark (send-failure recovery) ---

    @Test
    fun deduperUnmarkAllowsResend() {
        val d = Deduper(windowMs = 60_000)
        assertTrue(d.shouldSend("k", 1_000))
        assertFalse(d.shouldSend("k", 2_000))
        d.unmark("k")
        assertTrue(d.shouldSend("k", 3_000))
    }

    @Test
    fun telegramClientsExcludedFromForwarding() {
        assertTrue(NoiseFilter.isTelegram("org.telegram.messenger"))
        assertTrue(NoiseFilter.isTelegram("org.thunderdog.challegram"))
        assertFalse(NoiseFilter.isTelegram("com.example.chat"))
    }

    // --- Secret masking (v2.0.5: screenshots allowed, secrets dotted) ---

    @Test
    fun secretMaskNeverLeaksValueOrLength() {
        val secret = "123456:AAE-secret-bot-token-value"
        val masked = SecretMask.mask(secret)
        assertFalse(masked.contains(secret))
        assertFalse(masked.contains("AAE"))
        // Fixed dot count: short and long secrets mask identically.
        assertEquals(SecretMask.mask("x"), SecretMask.mask(secret))
        assertTrue(masked.all { it == '•' })
    }

    @Test
    fun secretMaskEmptyStaysEmpty() {
        assertEquals("", SecretMask.mask(""))
        assertEquals("none yet", SecretMask.labeled("Token", "", "none yet"))
        assertEquals("Token: " + SecretMask.DOTS,
            SecretMask.labeled("Token", "abc", "none yet"))
    }

    @Test
    fun secretRevealAutoRemasksQuickly() {
        assertTrue(SecretMask.REVEAL_MS in 1..30_000)
    }
}
