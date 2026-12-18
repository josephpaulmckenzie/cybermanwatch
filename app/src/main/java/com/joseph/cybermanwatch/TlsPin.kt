package com.joseph.cybermanwatch

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Certificate pinning for Command Center's LAN TLS endpoint
 * (:8772, Command Center PR #3). The Mac presents a self-signed
 * certificate; trust comes ONLY from the SHA-256 fingerprint of
 * the certificate (DER) that Joseph pinned during pairing, never
 * from a CA and never from a trust-all fallback. A mismatch,
 * expired, or malformed certificate fails closed.
 */
object TlsPin {

    /** Normalize a pasted fingerprint: strip colons/spaces/dashes,
     *  lowercase. Returns the 64-hex pin, or null if malformed. */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw.trim().lowercase()
            .replace(":", "").replace(" ", "")
            .replace("-", "").replace("\n", "").replace("\t", "")
        if (cleaned.length != 64) return null
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' })
            return null
        return cleaned
    }

    fun isValid(raw: String?): Boolean = normalize(raw) != null

    /** SHA-256 hex of a certificate's DER encoding — the exact
     *  value Command Center prints (colon-separated uppercase)
     *  and serves as lanTlsFingerprint. */
    fun fingerprintOf(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }

    /** True only when [presentedHex] is a well-formed fingerprint
     *  equal (constant-time) to the normalized [pinnedRaw]. */
    fun matches(pinnedRaw: String?, presentedHex: String?): Boolean {
        val pin = normalize(pinnedRaw) ?: return false
        val presented = normalize(presentedHex) ?: return false
        return MessageDigest.isEqual(
            pin.toByteArray(Charsets.US_ASCII),
            presented.toByteArray(Charsets.US_ASCII))
    }

    /**
     * Socket factory trusting exactly one certificate: the leaf
     * whose SHA-256 fingerprint equals [pinnedRaw] and which is
     * currently valid (not expired / not yet valid). Anything else
     * throws CertificateException during the handshake, before any
     * token is sent. Caller must have validated the pin first.
     */
    fun socketFactory(pinnedRaw: String): SSLSocketFactory {
        val pin = normalize(pinnedRaw)
            ?: throw CertificateException("malformed pinned fingerprint")
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("client certs not accepted")
            }

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("no certificate presented")
                leaf.checkValidity() // expired / not-yet-valid reject
                if (!matches(pin, fingerprintOf(leaf)))
                    throw CertificateException(
                        "certificate fingerprint does not match pin")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustManager), null)
        return context.socketFactory
    }
}
