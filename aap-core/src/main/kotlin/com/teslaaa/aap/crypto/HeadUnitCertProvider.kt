package com.teslaaa.aap.crypto

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Loads Head Unit X.509 certificate + RSA private key (supports both PKCS#8 and PKCS#1 PEM)
 * and builds a TLS 1.2 [SSLContext] for loopback AAP mutual TLS authentication.
 */
object HeadUnitCertProvider {
    private val EMPTY_PASSWORD = charArrayOf()

    fun createClientSslContext(certStream: InputStream, keyStream: InputStream): SSLContext {
        val certPem = certStream.bufferedReader().use { it.readText() }
        val keyPem = keyStream.bufferedReader().use { it.readText() }
        return createSslContext(certPem, keyPem)
    }

    fun createSslContext(certPem: String, keyPem: String): SSLContext {
        val certificate = parseCertificate(certPem)
        val privateKey = parsePrivateKey(keyPem)

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("hu", privateKey, EMPTY_PASSWORD, arrayOf(certificate))
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, EMPTY_PASSWORD)
        }

        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )

        return SSLContext.getInstance("TLSv1.2").apply {
            init(kmf.keyManagers, trustAll, SecureRandom())
        }
    }

    fun parseCertificate(pem: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return pem.byteInputStream().use { cf.generateCertificate(it) as X509Certificate }
    }

    fun parsePrivateKey(pem: String): PrivateKey {
        val kf = KeyFactory.getInstance("RSA")
        return when {
            pem.contains("BEGIN PRIVATE KEY") -> {
                val der = decodePemBody(pem, "PRIVATE KEY")
                kf.generatePrivate(PKCS8EncodedKeySpec(der))
            }

            pem.contains("BEGIN RSA PRIVATE KEY") -> {
                val pkcs1 = decodePemBody(pem, "RSA PRIVATE KEY")
                val pkcs8 = wrapPkcs1InPkcs8(pkcs1)
                kf.generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            }

            else -> throw IllegalArgumentException("Unsupported PEM private key format")
        }
    }

    private fun decodePemBody(pem: String, label: String): ByteArray {
        val body = pem
            .replace("-----BEGIN $label-----", "")
            .replace("-----END $label-----", "")
            .replace("\\s+".toRegex(), "")
        return Base64.getDecoder().decode(body)
    }

    /**
     * Wraps a PKCS#1 RSAPrivateKey DER sequence inside a PKCS#8 PrivateKeyInfo envelope
     * with AlgorithmIdentifier `1.2.840.113549.1.1.1` (rsaEncryption) + NULL.
     */
    private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
        val algId = byteArrayOf(
            0x30, 0x0D, // SEQUENCE (13 bytes)
            0x06, 0x09, // OID (9 bytes): 1.2.840.113549.1.1.1
            0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
            0x05, 0x00, // NULL
        )
        val version = byteArrayOf(0x02, 0x01, 0x00) // INTEGER 0
        val privateKeyOctet = encodeDerTlv(0x04, pkcs1)
        val inner = ByteArrayOutputStream().apply {
            write(version)
            write(algId)
            write(privateKeyOctet)
        }.toByteArray()
        return encodeDerTlv(0x30, inner)
    }

    private fun encodeDerTlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = value.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(value)
        return out.toByteArray()
    }
}
