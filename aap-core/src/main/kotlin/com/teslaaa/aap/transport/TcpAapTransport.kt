package com.teslaaa.aap.transport

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

interface AapTransport : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
    val isConnected: Boolean
}

class TcpAapTransport private constructor(
    private val socket: Socket,
) : AapTransport {
    override val inputStream: InputStream = BufferedInputStream(socket.getInputStream(), 64 * 1024)
    override val outputStream: OutputStream = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

    override val isConnected: Boolean
        get() = socket.isConnected && !socket.isClosed

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 5277

        fun connect(
            host: String = DEFAULT_HOST,
            port: Int = DEFAULT_PORT,
            connectTimeoutMs: Int = 3_000,
        ): TcpAapTransport {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.receiveBufferSize = 256 * 1024
            socket.sendBufferSize = 64 * 1024
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            return TcpAapTransport(socket)
        }
    }
}
