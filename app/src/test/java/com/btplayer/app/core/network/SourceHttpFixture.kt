package com.btplayer.app.core.network

import java.io.BufferedReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.flowOf
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.OkHttpClient

/** Uses the real HTTP client and cookie machinery against a loopback-only fixture. */
internal suspend fun withSourceHttpFixture(
    respond: (FixtureExchange) -> Unit,
    configureClient: OkHttpClient.Builder.(port: Int) -> Unit = {},
    run: suspend (NetworkStack, String, String, SourceNetworkPolicy) -> Unit,
) {
    val loopback = InetAddress.getByName("127.0.0.1")
    val server = ServerSocket(0, 4, loopback)
    val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname in setOf("fixture.example", "mirror.example")) listOf(loopback)
                else throw UnknownHostException("Unexpected fixture host")
        })
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .apply { configureClient(server.localPort) }
        .build()
    val failure = AtomicReference<Throwable?>()
    val worker = thread(isDaemon = true, name = "source-http-fixture") {
        try {
            while (!server.isClosed) {
                server.accept().use { peer ->
                    peer.soTimeout = 2000
                    val input = peer.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val request = checkNotNull(input.readLine()).split(' ')
                    check(request.size == 3 && request[0] == "GET")
                    val headers = Headers.Builder()
                    while (true) {
                        val line = checkNotNull(input.readLine())
                        if (line.isEmpty()) break
                        headers.add(line)
                    }
                    respond(FixtureExchange(URI(request[1]), headers.build(), input, peer.getOutputStream()))
                }
            }
        } catch (error: SocketException) {
            if (!server.isClosed) failure.set(error)
        } catch (error: Exception) {
            failure.set(error)
        }
    }
    try {
        run(NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client),
            "http://fixture.example:${server.localPort}",
            "http://mirror.example:${server.localPort}",
            SourceNetworkPolicy(allowHttp = true))
    } finally {
        server.close()
        worker.join(2500)
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }
    failure.get()?.let { throw AssertionError("Source HTTP fixture failed", it) }
}

internal class FixtureExchange(
    val requestURI: URI,
    val requestHeaders: Headers,
    private val input: BufferedReader,
    private val output: OutputStream,
) {
    val responseHeaders = Headers.Builder()

    /** Keep the exchange open until the client closes it. A read timeout must fail the test. */
    fun awaitDisconnect() {
        try {
            check(input.read() == -1) { "Unexpected data after GET" }
        } catch (_: SocketException) {
            // A peer reset is also a disconnect.
        }
    }

    fun send(status: Int, body: ByteArray = byteArrayOf(), contentLength: Int = body.size) {
        responseHeaders.set("Content-Length", contentLength.toString())
        responseHeaders.set("Connection", "close")
        val headers = responseHeaders.build()
        val head = buildString {
            append("HTTP/1.1 $status Fixture\r\n")
            for ((name, value) in headers) append("$name: $value\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }
}
