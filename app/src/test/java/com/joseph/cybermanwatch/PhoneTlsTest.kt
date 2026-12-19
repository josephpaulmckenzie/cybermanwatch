package com.joseph.cybermanwatch

import java.math.BigInteger
import java.security.KeyStore
import java.util.Calendar
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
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
    fun softwareIdentityCertParsesAndVerifies() {
        // v2.4.1: software EC keypair + hand-encoded self-signed
        // cert (the AndroidKeyStore key could not sign the TLS
        // handshake on the Moto G).
        val keyPair = SelfSignedCert.generateKeyPair()
        val notBefore = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -1)
        }.time
        val notAfter = Calendar.getInstance().apply {
            add(Calendar.YEAR, 10)
        }.time
        val der = SelfSignedCert.generate(
            keyPair, "CybermanWatch Phone API",
            BigInteger.valueOf(42), notBefore, notAfter)
        val cert = SelfSignedCert.parse(der)
        cert.verify(cert.publicKey)
        cert.checkValidity()
        assertEquals("EC", cert.publicKey.algorithm)
        assertTrue(cert.subjectX500Principal.name
            .contains("CybermanWatch Phone API"))
        // Fingerprint is stable for the same cert bytes.
        assertEquals(
            TlsPin.fingerprintOf(cert),
            TlsPin.fingerprintOf(SelfSignedCert.parse(der)))
    }

    @Test
    fun softwareIdentityCompletesTlsHandshake() {
        // Regression for the v2.4.0 real-device failure: server
        // closed after ClientHello (curl unexpected EOF) because
        // the AndroidKeyStore EC key could not sign the handshake.
        // The software identity must complete a TLS handshake and
        // exchange bytes, presenting the pinned fingerprint.
        // (SSLEngine in-memory: no sockets, so this runs anywhere.)
        val keyPair = SelfSignedCert.generateKeyPair()
        val der = SelfSignedCert.generate(
            keyPair, "CybermanWatch Phone API",
            BigInteger.valueOf(7),
            Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, -1) }.time,
            Calendar.getInstance().apply {
                add(Calendar.YEAR, 10) }.time)
        val cert = SelfSignedCert.parse(der)
        val password = CharArray(0)
        val ks = KeyStore.getInstance("PKCS12")
            .apply { load(null, password) }
        ks.setKeyEntry("phone-api", keyPair.private, password,
            arrayOf(cert))
        val kmf = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)
        val serverContext = SSLContext.getInstance("TLS")
        serverContext.init(kmf.keyManagers, null, null)
        var presentedFingerprint: String? = null
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<java.security.cert.X509Certificate>,
                authType: String) { }
            override fun checkServerTrusted(
                chain: Array<java.security.cert.X509Certificate>,
                authType: String) {
                presentedFingerprint = TlsPin.fingerprintOf(chain[0])
            }
            override fun getAcceptedIssuers():
                Array<java.security.cert.X509Certificate> = emptyArray()
        })
        val clientContext = SSLContext.getInstance("TLS")
        clientContext.init(null, trustAll, null)
        val server = serverContext.createSSLEngine()
        server.useClientMode = false
        server.enabledProtocols =
            PhoneTls.enabledProtocols(server.supportedProtocols)
        val client = clientContext.createSSLEngine("127.0.0.1", 8770)
        client.useClientMode = true
        client.enabledProtocols =
            PhoneTls.enabledProtocols(client.supportedProtocols)
        val empty = java.nio.ByteBuffer.allocate(0)
        var clientToServer = java.nio.ByteBuffer.allocate(65536)
        var serverToClient = java.nio.ByteBuffer.allocate(65536)
        val clientApp = java.nio.ByteBuffer.allocate(65536)
        val serverApp = java.nio.ByteBuffer.allocate(65536)
        client.beginHandshake()
        server.beginHandshake()
        var guard = 0
        while ((client.handshakeStatus !=
                javax.net.ssl.SSLEngineResult.HandshakeStatus
                    .FINISHED &&
                client.handshakeStatus !=
                javax.net.ssl.SSLEngineResult.HandshakeStatus
                    .NOT_HANDSHAKING) ||
            (server.handshakeStatus !=
                javax.net.ssl.SSLEngineResult.HandshakeStatus
                    .FINISHED &&
                server.handshakeStatus !=
                javax.net.ssl.SSLEngineResult.HandshakeStatus
                    .NOT_HANDSHAKING)) {
            check(++guard < 200) { "handshake did not converge" }
            // Client -> server
            clientToServer.clear()
            val cWrap = client.wrap(empty, clientToServer)
            if (cWrap.bytesProduced() > 0) {
                clientToServer.flip()
                server.unwrap(clientToServer, serverApp)
            }
            // Server -> client
            serverToClient.clear()
            val sWrap = server.wrap(empty, serverToClient)
            if (sWrap.bytesProduced() > 0) {
                serverToClient.flip()
                client.unwrap(serverToClient, clientApp)
            }
            for (engine in listOf(client, server)) {
                var task = engine.delegatedTask
                while (task != null) {
                    task.run()
                    task = engine.delegatedTask
                }
            }
        }
        assertTrue(
            client.session.protocol == "TLSv1.2" ||
                client.session.protocol == "TLSv1.3")
        assertEquals(
            TlsPin.fingerprintOf(cert), presentedFingerprint)
        // Application data both ways over the established session.
        val ping = java.nio.ByteBuffer.wrap("ping".toByteArray())
        clientToServer.clear()
        client.wrap(ping, clientToServer)
        clientToServer.flip()
        serverApp.clear()
        server.unwrap(clientToServer, serverApp)
        serverApp.flip()
        val got = ByteArray(serverApp.remaining())
        serverApp.get(got)
        assertEquals("ping", String(got))
        val pong = java.nio.ByteBuffer.wrap("pong".toByteArray())
        serverToClient.clear()
        server.wrap(pong, serverToClient)
        serverToClient.flip()
        clientApp.clear()
        client.unwrap(serverToClient, clientApp)
        clientApp.flip()
        val back = ByteArray(clientApp.remaining())
        clientApp.get(back)
        assertEquals("pong", String(back))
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
