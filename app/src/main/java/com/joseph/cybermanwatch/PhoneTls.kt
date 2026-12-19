package com.joseph.cybermanwatch

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory

/**
 * TLS identity for the phone API (:8770). Command Center trusts it
 * ONLY by the SHA-256 fingerprint Joseph pastes into its Settings —
 * the same pinning model as the Mac camera (:8772) and
 * CybermanServer.
 *
 * v2.4.0 kept the EC private key in the AndroidKeyStore. On the
 * Moto G that key could not complete a TLS server handshake:
 * the server accepted the TCP connection, read the ClientHello,
 * then closed (curl: "unexpected eof while reading", Command
 * Center: EOF) — Conscrypt cannot drive a hardware/keystore-backed
 * EC key through CertificateVerify signing in an SSLServerSocket
 * on that device. v2.4.1 therefore uses a SOFTWARE EC keypair:
 *
 *  - generated once, self-signed certificate (hand-encoded DER,
 *    no new dependencies),
 *  - private key stored in the app-private files dir, AES-GCM
 *    encrypted at rest with a wrapping key in the AndroidKeyStore
 *    (symmetric keystore use works fine; only the TLS signing key
 *    had to leave the keystore), files owner-only,
 *  - reused across restarts/updates so the fingerprint is stable;
 *    regenerated only if missing/expired/corrupt (fingerprint
 *    changes then — re-paste into Command Center, same re-pair
 *    flow as a rotated Mac/server cert).
 *
 * There is no silent fallback: if TLS is on and the identity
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

/**
 * Minimal DER encoder + self-signed EC certificate builder.
 * Pure JVM (no Android APIs) so unit tests can generate a cert
 * and run a real TLS handshake with it — the exact path that
 * failed on hardware in v2.4.0.
 */
object SelfSignedCert {

    // ecdsa-with-SHA256
    private val OID_ECDSA_SHA256 =
        intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_CN = intArrayOf(2, 5, 4, 3)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)
    private val OID_SUBJECT_ALT_NAME = intArrayOf(2, 5, 29, 17)

    private fun length(out: ByteArrayOutputStream, len: Int) {
        if (len < 128) {
            out.write(len)
            return
        }
        var n = len
        val bytes = ArrayList<Int>()
        while (n > 0) {
            bytes.add(0, n and 0xFF)
            n = n shr 8
        }
        out.write(0x80 or bytes.size)
        bytes.forEach { out.write(it) }
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        length(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return tlv(0x30, out.toByteArray())
    }

    private fun setOf(part: ByteArray): ByteArray = tlv(0x31, part)

    private fun integer(value: BigInteger): ByteArray =
        tlv(0x02, value.toByteArray())

    private fun oid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = ArrayList<Int>()
            stack.add(v and 0x7F)
            v = v shr 7
            while (v > 0) {
                stack.add(0x80 or (v and 0x7F))
                v = v shr 7
            }
            stack.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utf8(s: String): ByteArray =
        tlv(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun generalizedTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun bitString(content: ByteArray, unusedBits: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(unusedBits)
        out.write(content)
        return tlv(0x03, out.toByteArray())
    }

    private fun octetString(content: ByteArray): ByteArray =
        tlv(0x04, content)

    private fun explicit(tagNo: Int, content: ByteArray): ByteArray =
        tlv(0xA0 or tagNo, content)

    private fun name(cn: String): ByteArray =
        seq(setOf(seq(oid(OID_CN), utf8(cn))))

    private fun extension(
        oidArcs: IntArray, critical: Boolean, value: ByteArray
    ): ByteArray =
        if (critical) {
            seq(oid(oidArcs), tlv(0x01, byteArrayOf(0xFF.toByte())),
                octetString(value))
        } else {
            seq(oid(oidArcs), octetString(value))
        }

    /**
     * Self-signed X.509 v3 certificate (DER) for [keyPair],
     * SHA256withECDSA, CA:FALSE, keyUsage=digitalSignature,
     * extKeyUsage=serverAuth, SAN DNS:localhost + IP:127.0.0.1.
     * (Pinning is by fingerprint; SAN is belt-and-braces for
     * clients that check it.)
     */
    fun generate(
        keyPair: KeyPair,
        commonName: String,
        serial: BigInteger,
        notBefore: Date,
        notAfter: Date
    ): ByteArray {
        val algId = seq(oid(OID_ECDSA_SHA256))
        val extensions = seq(
            extension(OID_BASIC_CONSTRAINTS, true, seq()),
            extension(
                OID_KEY_USAGE, true,
                bitString(byteArrayOf(0x80.toByte()), 7)),
            extension(
                OID_EXT_KEY_USAGE, false,
                seq(oid(OID_SERVER_AUTH))),
            extension(
                OID_SUBJECT_ALT_NAME, false,
                seq(
                    tlv(0x82, "localhost".toByteArray(Charsets.US_ASCII)),
                    tlv(0x87, byteArrayOf(127, 0, 0, 1)))))
        val tbs = seq(
            explicit(0, integer(BigInteger.valueOf(2))), // v3
            integer(serial),
            algId,
            name(commonName),
            seq(generalizedTime(notBefore), generalizedTime(notAfter)),
            name(commonName),
            keyPair.public.encoded, // SubjectPublicKeyInfo, already DER
            explicit(3, extensions))
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(tbs)
        val signature = signer.sign()
        return seq(tbs, algId, bitString(signature, 0))
    }

    fun parse(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der))
            as X509Certificate

    /** New software EC P-256 keypair (never AndroidKeyStore). */
    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return generator.generateKeyPair()
    }
}

object PhoneTls {
    private const val CERT_FILE = "phone-api-tls-cert.der"
    private const val KEY_FILE = "phone-api-tls-key.enc"
    private const val WRAP_ALIAS = "cybermanwatch-phone-api-tls-wrap"
    // v2.4.0 identity; deleted on init so the broken keystore
    // key cannot linger. Its fingerprint is dead either way.
    private const val LEGACY_ALIAS = "cybermanwatch-phone-api-tls"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ENTRY_ALIAS = "phone-api"

    @Volatile private var filesDir: File? = null
    @Volatile private var cachedFingerprint: String? = null
    @Volatile private var cachedIdentity:
        Pair<PrivateKey, X509Certificate>? = null

    /** Call from any entry point that has a Context. */
    fun init(context: Context) {
        filesDir = context.applicationContext.filesDir
    }

    private fun dir(): File = filesDir
        ?: throw IllegalStateException(
            "phone API TLS not initialized (no context)")

    // --- AES-GCM wrapping of the private key at rest -------------

    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(WRAP_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        return generator.generateKey()
    }

    private fun encryptKey(pkcs8: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val iv = cipher.iv
        val body = cipher.doFinal(pkcs8)
        // Layout: [iv length][iv][ciphertext+tag]
        return byteArrayOf(iv.size.toByte()) + iv + body
    }

    private fun decryptKey(stored: ByteArray): ByteArray {
        val ivLen = stored[0].toInt() and 0xFF
        val iv = stored.copyOfRange(1, 1 + ivLen)
        val body = stored.copyOfRange(1 + ivLen, stored.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }

    private fun writeOwnerOnly(file: File, bytes: ByteArray) {
        file.writeBytes(bytes)
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    private fun deleteLegacyKeystoreIdentity() {
        try {
            val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (ks.containsAlias(LEGACY_ALIAS)) {
                ks.deleteEntry(LEGACY_ALIAS)
            }
        } catch (e: Exception) {
            // Best effort only; the legacy key is never used again.
        }
    }

    /**
     * Load the persisted identity, or generate+persist a new one
     * if missing/expired/corrupt. Throws on failure — callers fail
     * closed, never downgrade to HTTP.
     */
    @Synchronized
    fun identity(): Pair<PrivateKey, X509Certificate> {
        cachedIdentity?.let { return it }
        val certFile = File(dir(), CERT_FILE)
        val keyFile = File(dir(), KEY_FILE)
        if (certFile.isFile && keyFile.isFile) {
            try {
                val cert = SelfSignedCert.parse(certFile.readBytes())
                if (PhoneTlsLogic.shouldReuse(
                        PhoneTlsLogic.certUsable(
                            cert.notBefore.time, cert.notAfter.time,
                            System.currentTimeMillis()))) {
                    val pkcs8 = decryptKey(keyFile.readBytes())
                    val key = KeyFactory.getInstance("EC")
                        .generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                    // Prove key/cert match before trusting the pair:
                    // a mismatched pair is exactly a handshake that
                    // dies after ClientHello.
                    cert.verify(cert.publicKey)
                    val probe = Signature.getInstance("SHA256withECDSA")
                    probe.initSign(key)
                    probe.update(byteArrayOf(1))
                    val sig = probe.sign()
                    val check = Signature.getInstance("SHA256withECDSA")
                    check.initVerify(cert.publicKey)
                    check.update(byteArrayOf(1))
                    check(check.verify(sig)) { "key/cert mismatch" }
                    val identity = key to cert
                    cachedIdentity = identity
                    cachedFingerprint = TlsPin.fingerprintOf(cert)
                    return identity
                }
            } catch (e: Exception) {
                android.util.Log.w(
                    "CybermanWatch",
                    "stored phone API TLS identity unusable, " +
                        "regenerating (fingerprint will change)", e)
            }
        }
        deleteLegacyKeystoreIdentity()
        val keyPair = SelfSignedCert.generateKeyPair()
        val notBefore = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -1)
        }.time
        val notAfter = Calendar.getInstance().apply {
            add(Calendar.YEAR, 10)
        }.time
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val der = SelfSignedCert.generate(
            keyPair, "CybermanWatch Phone API", serial,
            notBefore, notAfter)
        val cert = SelfSignedCert.parse(der)
        cert.verify(cert.publicKey)
        writeOwnerOnly(certFile, der)
        writeOwnerOnly(keyFile, encryptKey(keyPair.private.encoded))
        val identity = keyPair.private to cert
        cachedIdentity = identity
        cachedFingerprint = TlsPin.fingerprintOf(cert)
        return identity
    }

    /** SHA-256 fingerprint (64 lowercase hex), generating the
     *  identity on first call. Null only if generation failed. */
    fun fingerprint(): String? {
        cachedFingerprint?.let { return it }
        return try {
            TlsPin.fingerprintOf(identity().second)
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
        val (key, cert) = identity()
        val password = CharArray(0)
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, password) }
        ks.setKeyEntry(ENTRY_ALIAS, key, password, arrayOf(cert))
        val kmf = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)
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
}
