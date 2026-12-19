package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTlsTest {

    @Test
    fun colonFormatMatchesCommandCenterForm() {
        val hex = "bc01da60b9cf2661523e3229a41ccb2dbad5da3e31320d01bccda32dce8b0baa"
        val colon = PhoneTlsLogic.colonFormat(hex)
        assertEquals(
            "BC:01:DA:60:B9:CF:26:61:52:3E:32:29:A4:1C:CB:2D:" +
                "BA:D5:DA:3E:31:32:0D:01:BC:CD:A3:2D:CE:8B:0B:AA",
            colon)
        // Round-trips through the pin normalizer Command Center
        // pairing uses (colons ok, case-insensitive).
        assertEquals(hex, TlsPin.normalize(colon))
    }

    @Test
    fun tlsIsDefaultRollbackIsExplicit() {
        assertTrue(PhoneTlsLogic.useTls(rollbackToHttp = false))
        assertFalse(PhoneTlsLogic.useTls(rollbackToHttp = true))
    }

    @Test
    fun certValidityWindow() {
        val day = 24L * 60 * 60 * 1000
        val notBefore = 1_000_000L
        val notAfter = notBefore + 3650 * day
        assertTrue(PhoneTlsLogic.certUsable(
            notBefore, notAfter, notBefore + day))
        // A day of clock slack at both ends.
        assertTrue(PhoneTlsLogic.certUsable(
            notBefore, notAfter, notBefore - day / 2))
        assertFalse(PhoneTlsLogic.certUsable(
            notBefore, notAfter, notBefore - 2 * day))
        assertFalse(PhoneTlsLogic.certUsable(
            notBefore, notAfter, notAfter))
        assertFalse(PhoneTlsLogic.certUsable(
            notBefore, notAfter, notAfter + day))
    }

    @Test
    fun persistenceReusesUsableCert() {
        // Restart/update with a usable cert: reuse, so the pinned
        // fingerprint stays stable. Missing/expired: regenerate.
        assertTrue(PhoneTlsLogic.shouldReuse(existingUsable = true))
        assertFalse(PhoneTlsLogic.shouldReuse(existingUsable = false))
    }

    @Test
    fun wrongFingerprintRejected() {
        val pinned = "a".repeat(64)
        val presented = "b".repeat(64)
        assertFalse(TlsPin.matches(pinned, presented))
        assertTrue(TlsPin.matches(pinned, pinned.uppercase()))
        assertTrue(TlsPin.matches(
            PhoneTlsLogic.colonFormat(pinned), pinned))
        // One hex digit off is still a mismatch (no fuzzy accept).
        assertFalse(TlsPin.matches(pinned, "a".repeat(63) + "b"))
        assertFalse(TlsPin.matches(pinned, null))
        assertFalse(TlsPin.matches("not-a-fingerprint", pinned))
    }

    @Test
    fun protocolsNeverBelowTls12() {
        val enabled = PhoneTls.enabledProtocols(
            arrayOf("SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"))
        assertEquals(listOf("TLSv1.2", "TLSv1.3"), enabled.toList())
        // Platform reporting nothing usable still floors at 1.2.
        assertEquals(
            listOf("TLSv1.2"),
            PhoneTls.enabledProtocols(arrayOf("TLSv1")).toList())
    }
}
