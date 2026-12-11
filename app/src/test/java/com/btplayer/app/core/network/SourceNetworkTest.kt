package com.btplayer.app.core.network

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.Request

class SourceNetworkTest {
    private val policy = SourceNetworkPolicy()
    private val request = Request.Builder().url("https://example.com/a?signature=private-value")
        .header("Cookie", "sid=private-value").header("Authorization", "Bearer private-value")
        .header("Proxy-Authorization", "Basic private-value").get().build()

    fun sourceIpv4RejectsNonPublicRanges() {
        for (address in listOf("0.0.0.0", "10.0.1.2", "127.0.0.2", "169.254.169.254", "172.31.0.1",
            "192.168.1.1", "100.127.2.3", "198.18.0.1", "224.0.0.1", "240.0.0.1", "203.0.113.1")) {
            check(!isPublicAddress(InetAddress.getByName(address)))
        }
        check(isPublicAddress(InetAddress.getByName("1.1.1.1")))
    }

    fun sourceIpv6RejectsSpecialAndMappedPrivateAddresses() {
        for (address in listOf("::", "::1", "fc00::1", "fe80::1", "ff02::1", "2001:db8::1", "2002::1", "64:ff9b::7f00:1")) {
            check(!isPublicAddress(InetAddress.getByName(address)))
        }
        val mapped = ByteArray(16).apply { this[10] = -1; this[11] = -1; this[12] = 127; this[15] = 1 }
        check(!isPublicAddress(Inet6Address.getByAddress(null, mapped, -1)))
        check(isPublicAddress(InetAddress.getByName("2606:4700:4700::1111")))
    }

    fun sourceDnsRejectsMixedOrReboundAnswers() {
        val dns = PublicSourceDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("127.0.0.1"))
        })
        assertThrows<UnknownHostException> { dns.lookup("example.com") }
        assertEquals(listOf(InetAddress.getByName("1.1.1.1")), dns.lookup("1.1.1.1"))
    }

    fun sourceUrlRequiresHttpsUnlessExplicitlyAllowed() {
        listOf("http://example.com", "file:///tmp/a", "content://example.com/a", "data:text/plain,test",
            "https://user:pass@example.com", "https://[::ffff:127.0.0.1]/").forEach {
            assertThrows<UnsafeSourceAddress> { policy.url(it) }
        }
        assertEquals("http", SourceNetworkPolicy(allowHttp = true).url("http://1.1.1.1").scheme)
        assertThrows<UnsafeSourceAddress> { SourceNetworkPolicy(allowHttp = true).url("http://127.0.0.1") }
    }

    fun sourceRedirectScrubsCrossOriginHeaders() {
        val same = redirectedSourceRequest(request, "/next", 0, policy)
        assertEquals(request.header("Cookie"), same.header("Cookie"))
        val cross = redirectedSourceRequest(request, "https://another.example/next", 0, policy)
        listOf("Cookie", "Authorization", "Proxy-Authorization", "Referer").forEach {
            assertEquals(null, cross.header(it))
        }
    }

    fun sourceRedirectCapsHopsAndRejectsPrivateDestinations() {
        var next = request
        repeat(5) { hop -> next = redirectedSourceRequest(next, "/next/$hop", hop, policy) }
        assertThrows<SourceRedirectLimit> { redirectedSourceRequest(next, "/six", 5, policy) }
        assertThrows<UnsafeSourceAddress> { redirectedSourceRequest(request, "https://127.0.0.1/", 0, policy) }
        assertThrows<UnsafeSourceAddress> { redirectedSourceRequest(request, "https://another.example/", 0,
            SourceNetworkPolicy(allowedHosts = setOf("example.com"))) }
    }

    fun sourceDiagnosticsOmitSensitiveRequestData() {
        val logged = sourceNetworkLogLine(request, 302)
        assertEquals("Source HTTP GET status=302", logged)
        check("private-value" !in logged && "example.com" !in logged && "signature" !in logged)
    }

    fun sourceCookiesAndRetryIntervalsAreBounded() {
        val first = SourceCookieJar()
        val second = SourceCookieJar()
        first.saveFromResponse(request.url, listOf(Cookie.Builder().name("sid").value("private")
            .hostOnlyDomain(request.url.host).secure().build()))
        assertEquals(1, first.loadForRequest(request.url).size)
        check(second.loadForRequest(request.url).isEmpty())
        assertEquals(4000L, retryAfterMillis("4", 0))
        assertEquals(5000L, retryAfterMillis("Thu, 1 Jan 1970 00:00:06 GMT", 1000))
    }

    fun httpConnectUsesTheCheckedNumericAddress() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val line = CompletableFuture<String>()
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 2000
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { peer ->
                        peer.soTimeout = 2000
                        line.complete(peer.getInputStream().bufferedReader().readLine())
                        peer.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    }
                }.onFailure(line::completeExceptionally)
            }
            PinnedTunnelSocketFactory(SourceProxy.HTTP_CONNECT, "127.0.0.1", server.localPort)
                .createSocket().use { socket ->
                    assertThrows<UnsafeSourceAddress> { socket.connect(InetSocketAddress(loopback, 443), 2000) }
                    socket.connect(InetSocketAddress(InetAddress.getByName("1.1.1.1"), 443), 2000)
                }
            assertEquals("CONNECT 1.1.1.1:443 HTTP/1.1", line.get(2, TimeUnit.SECONDS))
            worker.join(2000)
        }
    }
}
