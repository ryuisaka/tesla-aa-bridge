package com.teslaaa.aap.crypto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus

/**
 * In-memory [SSLEngine] wrapper implementing AAP's encapsulated TLS 1.2 channel.
 *
 * Unlike socket-level TLS, AAP sends handshake records inside plaintext `SSL_HANDSHAKE`
 * (0x0003) frames and encrypts each subsequent flagged frame individually.
 */
class AapTlsEngine(
    sslContext: SSLContext,
    private val useClientMode: Boolean = true,
    private val needClientAuth: Boolean = false,
) {
    private val engine: SSLEngine = sslContext.createSSLEngine().apply {
        this.useClientMode = this@AapTlsEngine.useClientMode
        this.enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" }.toTypedArray()
            .ifEmpty { arrayOf("TLSv1.2") }
        if (!this@AapTlsEngine.useClientMode) {
            this.needClientAuth = this@AapTlsEngine.needClientAuth
        }
    }

    private val emptyBuffer: ByteBuffer = ByteBuffer.allocate(0)
    private var appBufferSize: Int = maxOf(engine.session.applicationBufferSize, 32 * 1024)
    private var netBufferSize: Int = maxOf(engine.session.packetBufferSize, 32 * 1024)
    private var pendingNetIn: ByteBuffer = ByteBuffer.allocate(netBufferSize)

    private val wrapLock = Any()
    private val unwrapLock = Any()

    @Volatile
    var isHandshakeComplete: Boolean = false
        private set

    private var handshakeStarted: Boolean = false

    fun beginHandshake(): ByteArray {
        synchronized(wrapLock) {
            if (!handshakeStarted) {
                handshakeStarted = true
                engine.beginHandshake()
            }
            return drainHandshakeOutputs()
        }
    }

    /**
     * Feeds received TLS handshake bytes from an `SSL_HANDSHAKE` frame and returns
     * any outgoing TLS handshake record bytes to send back (empty if waiting for peer or done).
     */
    fun processHandshake(incoming: ByteArray): ByteArray {
        synchronized(unwrapLock) {
            if (!handshakeStarted) {
                handshakeStarted = true
                engine.beginHandshake()
            }
            appendPendingNetIn(incoming)
            val outgoing = ByteArrayOutputStream()
            loop@ while (!isHandshakeComplete) {
                when (engine.handshakeStatus) {
                    HandshakeStatus.NEED_TASK -> runDelegatedTasks()

                    HandshakeStatus.NEED_WRAP -> {
                        val wrapped = wrapOne(emptyBuffer)
                        if (wrapped.isNotEmpty()) {
                            outgoing.write(wrapped)
                        }
                    }

                    HandshakeStatus.NEED_UNWRAP -> {
                        pendingNetIn.flip()
                        if (!pendingNetIn.hasRemaining()) {
                            pendingNetIn.compact()
                            break@loop
                        }
                        var appBuf = ByteBuffer.allocate(appBufferSize)
                        val res = engine.unwrap(pendingNetIn, appBuf)
                        pendingNetIn.compact()

                        when (res.status) {
                            SSLEngineResult.Status.OK -> Unit
                            SSLEngineResult.Status.BUFFER_UNDERFLOW -> break@loop
                            SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                                appBufferSize = maxOf(engine.session.applicationBufferSize, appBufferSize * 2)
                                appBuf = ByteBuffer.allocate(appBufferSize)
                                // Re-run loop iteration with grown buffer.
                            }
                            SSLEngineResult.Status.CLOSED -> {
                                throw IllegalStateException("TLS engine closed during handshake")
                            }
                        }
                    }

                    HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> {
                        isHandshakeComplete = true
                        break@loop
                    }

                    else -> break@loop
                }

                if (engine.handshakeStatus == HandshakeStatus.FINISHED ||
                    engine.handshakeStatus == HandshakeStatus.NOT_HANDSHAKING
                ) {
                    isHandshakeComplete = true
                }
            }
            return outgoing.toByteArray()
        }
    }

    fun encrypt(plaintext: ByteArray): ByteArray {
        synchronized(wrapLock) {
            check(isHandshakeComplete) { "TLS handshake must finish before encrypt()" }
            val src = ByteBuffer.wrap(plaintext)
            val out = ByteArrayOutputStream(plaintext.size + 128)
            while (src.hasRemaining()) {
                val record = wrapOne(src)
                out.write(record)
            }
            return out.toByteArray()
        }
    }

    fun decrypt(ciphertext: ByteArray): ByteArray {
        synchronized(unwrapLock) {
            check(isHandshakeComplete) { "TLS handshake must finish before decrypt()" }
            appendPendingNetIn(ciphertext)
            val out = ByteArrayOutputStream(ciphertext.size)
            while (true) {
                pendingNetIn.flip()
                if (!pendingNetIn.hasRemaining()) {
                    pendingNetIn.compact()
                    break
                }
                val dst = ByteBuffer.allocate(appBufferSize)
                val res = engine.unwrap(pendingNetIn, dst)
                pendingNetIn.compact()

                when (res.status) {
                    SSLEngineResult.Status.OK -> {
                        dst.flip()
                        if (dst.hasRemaining()) {
                            val chunk = ByteArray(dst.remaining())
                            dst.get(chunk)
                            out.write(chunk)
                        }
                    }

                    SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                        appBufferSize = maxOf(engine.session.applicationBufferSize, appBufferSize * 2)
                    }

                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> break

                    SSLEngineResult.Status.CLOSED -> {
                        throw IllegalStateException("TLS engine closed during decrypt()")
                    }
                }
            }
            return out.toByteArray()
        }
    }

    private fun drainHandshakeOutputs(): ByteArray {
        val outgoing = ByteArrayOutputStream()
        while (!isHandshakeComplete) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> runDelegatedTasks()
                HandshakeStatus.NEED_WRAP -> outgoing.write(wrapOne(emptyBuffer))
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> {
                    isHandshakeComplete = true
                    break
                }
                else -> break
            }
        }
        return outgoing.toByteArray()
    }

    private fun wrapOne(src: ByteBuffer): ByteArray {
        var dst = ByteBuffer.allocate(netBufferSize)
        while (true) {
            val res = engine.wrap(src, dst)
            when (res.status) {
                SSLEngineResult.Status.OK -> {
                    if (res.handshakeStatus == HandshakeStatus.NEED_TASK) {
                        runDelegatedTasks()
                    }
                    if (res.handshakeStatus == HandshakeStatus.FINISHED) {
                        isHandshakeComplete = true
                    }
                    dst.flip()
                    val bytes = ByteArray(dst.remaining())
                    dst.get(bytes)
                    return bytes
                }

                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    netBufferSize = maxOf(engine.session.packetBufferSize, netBufferSize * 2)
                    dst = ByteBuffer.allocate(netBufferSize)
                }

                SSLEngineResult.Status.CLOSED -> {
                    throw IllegalStateException("TLS engine closed during wrap()")
                }

                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    return ByteArray(0)
                }
            }
        }
    }

    private fun appendPendingNetIn(data: ByteArray) {
        if (data.isEmpty()) return
        if (pendingNetIn.remaining() < data.size) {
            val newCap = maxOf(pendingNetIn.position() + data.size, pendingNetIn.capacity() * 2)
            val grown = ByteBuffer.allocate(newCap)
            pendingNetIn.flip()
            grown.put(pendingNetIn)
            pendingNetIn = grown
        }
        pendingNetIn.put(data)
    }

    private fun runDelegatedTasks() {
        var task = engine.delegatedTask
        while (task != null) {
            task.run()
            task = engine.delegatedTask
        }
    }
}
