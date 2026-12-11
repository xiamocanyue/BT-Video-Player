package com.btplayer.app.core.network

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

internal enum class SourceProxy { DIRECT, HTTP_CONNECT, SOCKS5 }

/**
 * OkHttp resolves and selects a public address before connect(). Tunnel to precisely that address.
 * OkHttp still handles TLS and verifies the original HTTPS hostname after opening the tunnel.
 */
internal class PinnedTunnelSocketFactory(
    private val type: SourceProxy, private val proxyHost: String, private val proxyPort: Int,
) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: throw UnsafeSourceAddress()
            val ip = target.address ?: throw UnsafeSourceAddress()
            if (!isPublicAddress(ip)) throw UnsafeSourceAddress()
            try {
                super.connect(InetSocketAddress(proxyHost.removeSurrounding("[", "]"), proxyPort), timeout)
                val originalTimeout = soTimeout
                soTimeout = if (timeout > 0) timeout else 10_000
                when (type) {
                    SourceProxy.HTTP_CONNECT -> connectHttp(target, this)
                    SourceProxy.SOCKS5 -> connectSocks(target, this)
                    SourceProxy.DIRECT -> error("Expected a tunnel proxy")
                }
                soTimeout = originalTimeout
            } catch (error: IOException) {
                runCatching { close() }
                throw error
            }
        }
    }

    override fun createSocket(host: String, port: Int): Socket =
        connect(InetSocketAddress(host, port))

    override fun createSocket(address: InetAddress, port: Int): Socket =
        connect(InetSocketAddress(address, port))

    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        connect(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        connect(InetSocketAddress(address, port), InetSocketAddress(local, localPort))

    private fun connect(target: InetSocketAddress, bind: InetSocketAddress? = null): Socket =
        createSocket().apply {
            if (bind != null) bind(bind)
            connect(target, 10_000)
        }

    private fun connectHttp(target: InetSocketAddress, socket: Socket) {
        val address = target.address.hostAddress ?: throw UnsafeSourceAddress()
        val authority = (if (':' in address) "[$address]" else address) + ":" + target.port
        val request = "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n"
        socket.getOutputStream().apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
        val input = socket.getInputStream()
        var remaining = 16 * 1024
        fun readLine(): String = buildString {
            while (--remaining >= 0) {
                when (val next = input.read()) {
                    -1 -> throw IOException("Incomplete CONNECT response")
                    10 -> return@buildString
                    13 -> Unit
                    else -> append(next.toChar())
                }
            }
            throw IOException("CONNECT response headers exceed limit")
        }
        val status = readLine().split(' ', limit = 3)
        if (status.size < 2 || status[0] !in setOf("HTTP/1.0", "HTTP/1.1") || status[1] != "200") {
            throw IOException("Proxy refused CONNECT")
        }
        while (readLine().isNotEmpty()) Unit
    }

    private fun connectSocks(target: InetSocketAddress, socket: Socket) {
        val output = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        output.write(byteArrayOf(5, 1, 0))
        output.flush()
        if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0) {
            throw IOException("SOCKS5 proxy must support no authentication")
        }
        val address = target.address.address
        output.write(byteArrayOf(5, 1, 0, if (address.size == 4) 1 else 4))
        output.write(address)
        output.write(target.port shr 8)
        output.write(target.port and 255)
        output.flush()
        if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0 || input.readUnsignedByte() != 0) {
            throw IOException("SOCKS5 proxy refused the connection")
        }
        val addressBytes = when (input.readUnsignedByte()) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte()
            else -> throw IOException("Invalid SOCKS5 reply")
        }
        input.readFully(ByteArray(addressBytes + 2))
    }
}
