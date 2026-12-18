package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.cert.CertificateException

/** TlsPin: fingerprint normalization/validation + pin matching.
 *  Fake fingerprints only. */
class TlsPinTest {

    private val pin = "0123456789abcdef".repeat(4) // 64 hex

    @Test fun normalizeAcceptsColonUppercaseAndSpaces() {
        val colon = pin.uppercase().chunked(2).joinToString(":")
        assertEquals(pin, TlsPin.normalize(colon))
        assertEquals(pin, TlsPin.normalize("  $pin\n"))
        assertEquals(pin, TlsPin.normalize(
            pin.chunked(8).joinToString(" ")))
        assertEquals(pin, TlsPin.normalize(pin.uppercase()))
    }

    @Test fun normalizeRejectsMalformed() {
        assertNull(TlsPin.normalize(null))
        assertNull(TlsPin.normalize(""))
        assertNull(TlsPin.normalize(pin.dropLast(2)))       // short
        assertNull(TlsPin.normalize(pin + "ab"))            // long
        assertNull(TlsPin.normalize("g".repeat(64)))        // non-hex
        assertNull(TlsPin.normalize("not a fingerprint"))
        assertFalse(TlsPin.isValid("zz"))
        assertTrue(TlsPin.isValid(pin))
    }

    @Test fun matchesAcceptsExactPinInAnyFormat() {
        assertTrue(TlsPin.matches(pin, pin))
        assertTrue(TlsPin.matches(
            pin.uppercase().chunked(2).joinToString(":"), pin))
    }

    @Test fun matchesRejectsMismatchAndMalformed() {
        assertFalse(TlsPin.matches(pin, "f".repeat(64)))
        assertFalse(TlsPin.matches(pin, pin.dropLast(2) + "ff"))
        assertFalse(TlsPin.matches("", pin))
        assertFalse(TlsPin.matches(pin, ""))
        assertFalse(TlsPin.matches(null, pin))
        assertFalse(TlsPin.matches("garbage", pin))
    }

    @Test fun socketFactoryRejectsMalformedPin() {
        try {
            TlsPin.socketFactory("not-hex")
            fail("malformed pin must throw")
        } catch (e: CertificateException) {
            // expected: fail closed, no trust-all fallback
        }
    }

    @Test fun macCameraFailsClosedWithoutPin() {
        val noPin = MacCameraLanClient.status(
            "192.168.254.79", "tok", "")
        assertEquals(false, noPin["ok"])
        assertTrue(noPin["error"].toString()
            .contains("fingerprint not paired"))
        val badPin = MacCameraLanClient.status(
            "192.168.254.79", "tok", "xyz")
        assertEquals(false, badPin["ok"])
        assertTrue(badPin["error"].toString()
            .contains("fingerprint not paired"))
    }

    @Test fun macCameraUrlIsHttpsOnly() {
        val url = MacCameraLanClient.requestUrl(
            "192.168.254.79", "/api/lan/maccamera/status")
        assertTrue(url, url.startsWith("https://"))
        assertTrue(url, url.contains(":8772/"))
    }
}
