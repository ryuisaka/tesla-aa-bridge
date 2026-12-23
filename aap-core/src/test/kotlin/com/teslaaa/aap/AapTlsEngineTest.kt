package com.teslaaa.aap

import com.teslaaa.aap.crypto.AapTlsEngine
import com.teslaaa.aap.crypto.HeadUnitCertProvider
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class AapTlsEngineTest {
    @Test
    fun `completes mutual TLS 1_2 handshake with PKCS8 key and round-trips large payload`() {
        val certPem = javaClass.getResourceAsStream("/hu_cert.pem")!!.bufferedReader().use { it.readText() }
        val keyPem = javaClass.getResourceAsStream("/hu_key.pem")!!.bufferedReader().use { it.readText() }
        verifyMutualTls(certPem, keyPem)
    }

    @Test
    fun `supports PKCS1 RSA private key PEM format`() {
        val certPem = javaClass.getResourceAsStream("/hu_cert.pem")!!.bufferedReader().use { it.readText() }
        val keyPem = javaClass.getResourceAsStream("/hu_key_pkcs1.pem")!!.bufferedReader().use { it.readText() }
        verifyMutualTls(certPem, keyPem)
    }

    private fun verifyMutualTls(certPem: String, keyPem: String) {
        val clientCtx = HeadUnitCertProvider.createSslContext(certPem, keyPem)
        val serverCtx = HeadUnitCertProvider.createSslContext(certPem, keyPem)

        val client = AapTlsEngine(clientCtx, useClientMode = true)
        val server = AapTlsEngine(serverCtx, useClientMode = false, needClientAuth = true)

        var c2s = client.beginHandshake()
        var iterations = 0
        while ((!client.isHandshakeComplete || !server.isHandshakeComplete) && iterations++ < 20) {
            val s2c = if (c2s.isNotEmpty()) server.processHandshake(c2s) else ByteArray(0)
            c2s = if (s2c.isNotEmpty()) client.processHandshake(s2c) else ByteArray(0)
        }

        assertTrue(client.isHandshakeComplete, "Client TLS handshake did not finish")
        assertTrue(server.isHandshakeComplete, "Server TLS handshake did not finish")

        val payload = Random(7).nextBytes(20_000)
        val encrypted = server.encrypt(payload)
        val decrypted = client.decrypt(encrypted)
        assertArrayEquals(payload, decrypted)

        val reply = "ACK_OK".toByteArray()
        assertArrayEquals(reply, server.decrypt(client.encrypt(reply)))
    }
}
