package com.joseph.cybermanwatch

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.security.auth.x500.X500Principal

/**
 * TLS identity for the phone API (:8770). The app generates a
 * self-signed EC certificate once and keeps the private key in the
 * AndroidKeyStore (app-private, never leaves the phone, survives
 * restarts and app updates). Command Center trusts it ONLY by the
 * SHA-256 fingerprint Joseph pastes into its Settings — the same
 * pinning model as the Mac camera (:8772) and CybermanServer.
 *
 * There is no silent fallback: if TLS is on and the certificate
 * cannot be created/loaded, the API fails closed with an error.
 * Plain HTTP happens only when Joseph explicitly flips the
 * rollback toggle in Settings.
 */
object PhoneTlsLogic {

    /** "ab12…" -> "AB:12:…" (the form Command Center prints). */
    fun colonFormat(hex: String): String =
        hex.lowercase().chunked(2).joinToString(":") { it.uppercase() }

    /** Certificate usable at [nowMs] (with a day of clock slack). */
    fun certUsable(notBeforeMs: Long, notAfterMs: Long, nowMs: Long): Boolean {
        val slack = 24L * 60 * 60 * 1000
        return nowMs >= notBeforeMs - slack && nowMs <= notAfterMs - slack
    }

    /**
     * Persistence rule: an existing usable certificate is always
     * reused (fingerprint stays stable across restarts/updates);
     * only a missing or expired one is regenerated.
     */
    fun shouldReuse(existingUsable: Boolean): Boolean = existingUsable

    /** Transport decision: TLS unless the explicit rollback is on. */
    fun useTls(rollbackToHttp: Boolean): Boolean = !rollbackToHttp
}

object PhoneTls {
    private const val ALIAS = "cybermanwatch-phone-api-tls"
    private const val KEYSTORE = "AndroidKeyStore"

    @Volatile private var cachedFingerprint: String? = null

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun existingCert(ks: KeyStore): X509Certificate? =
        try {
            ks.getCertificate(ALIAS) as? X509Certificate
        } catch (e: Exception) {
            null
        }

    /**
     * Ensure the certificate exists (generate on first use, reuse
     * thereafter) and return it. Throws on failure — callers fail
     * closed, never downgrade to HTTP.
     */
    @Synchronized
    fun ensureCertificate(): X509Certificate {
        val ks = keyStore()
        val existing = existingCert(ks)
        if (existing != null && PhoneTlsLogic.shouldReuse(
                PhoneTlsLogic.certUsable(
                    existing.notBefore.time, existing.notAfter.time,
                    System.currentTimeMillis()))) {
            cachedFingerprint = TlsPin.fingerprintOf(existing)
            return existing
        }
        if (existing != null) {
            // Expired/unusable: replace it. The fingerprint changes;
            // Joseph re-pastes it into Command Center (same re-pair
            // flow as a rotated Mac/server cert).
            try { ks.deleteEntry(ALIAS) } catch (e: Exception) { }
        }
        val notBefore = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -1)
        }.time
        val notAfter = Calendar.getInstance().apply {
            add(Calendar.YEAR, 10)
        }.time
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setCertificateSubject(
                X500Principal("CN=CybermanWatch Phone API"))
            .setCertificateSerialNumber(BigInteger.valueOf(1))
            .setCertificateNotBefore(notBefore)
            .setCertificateNotAfter(notAfter)
            .build()
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
        generator.initialize(spec)
        generator.generateKeyPair()
        val cert = existingCert(keyStore())
            ?: throw IllegalStateException(
                "TLS certificate generation produced no certificate")
        cachedFingerprint = TlsPin.fingerprintOf(cert)
        return cert
    }

    /** SHA-256 fingerprint (64 lowercase hex), generating the cert
     *  on first call. Null only if generation failed. */
    fun fingerprint(): String? {
        cachedFingerprint?.let { return it }
        return try {
            TlsPin.fingerprintOf(ensureCertificate())
        } catch (e: Exception) {
            android.util.Log.w(
                "CybermanWatch", "phone API TLS fingerprint failed", e)
            null
        }
    }

    /** Colon-separated uppercase fingerprint for display/copy. */
    fun fingerprintDisplay(): String? =
        fingerprint()?.let { PhoneTlsLogic.colonFormat(it) }

    /**
     * Server socket factory presenting the pinned certificate.
     * TLS 1.2+ only (Command Center's client requires >= 1.2).
     */
    fun serverSocketFactory(): SSLServerSocketFactory {
        ensureCertificate()
        val ks = keyStore()
        val kmf = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        val context = SSLContext.getInstance("TLS")
        context.init(kmf.keyManagers, null, null)
        return context.serverSocketFactory
    }

    /** Protocols to enable on the SSL server socket, filtered to
     *  what the platform supports. Never below TLS 1.2. */
    fun enabledProtocols(supported: Array<String>): Array<String> =
        supported.filter { it == "TLSv1.2" || it == "TLSv1.3" }
            .toTypedArray()
            .ifEmpty { arrayOf("TLSv1.2") }

    @Suppress("unused")
    private fun unused(d: Date) = d
}
