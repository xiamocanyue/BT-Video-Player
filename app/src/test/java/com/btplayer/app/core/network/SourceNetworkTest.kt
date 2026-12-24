package com.btplayer.app.core.network

import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import com.btplayer.app.engine.bt.PublicMetadataCacheClient
import com.btplayer.app.engine.source.RuleCodec
import com.btplayer.app.engine.source.subtitleCatPolicy
import com.btplayer.app.engine.source.xunleiFiles
import com.btplayer.app.engine.source.xunleiQueries
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

class SourceNetworkTest {
    fun wifiOnlyRequiresAnUnambiguousDefaultTransport() {
        check(usesDefaultWifi(connected = true, wifi = true, cellular = false))
        check(!usesDefaultWifi(connected = false, wifi = true, cellular = false))
        check(!usesDefaultWifi(connected = true, wifi = false, cellular = true))
        check(!usesDefaultWifi(connected = true, wifi = false, cellular = false))
        check(!usesDefaultWifi(connected = true, wifi = true, cellular = true))
    }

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

    fun vpnDnsAcceptsFakeAddressesOnlyForDomainLookupsOnTheTunnel() {
        val answers = listOf("198.18.0.1", "198.19.255.254").map(InetAddress::getByName)
        val resolver = object : Dns {
            override fun lookup(hostname: String) = answers
        }
        val vpn = PublicSourceDns(resolver, boundToVpn = true)
        assertEquals(answers, vpn.lookup("search.example.com"))
        for (ip in answers) {
            check(!isPublicAddress(ip))
            check(allowsSourceAddress("search.example.com", ip, boundToVpn = true))
            check(!allowsSourceAddress("search.example.com", ip, boundToVpn = false))
            assertThrows<UnsafeSourceAddress> { policy.url("https://${ip.hostAddress}/") }
        }
        for (host in listOf("198.18.0.1", "198.19.255.254", "198.18.1", "localhost", "host.local.",
                "host.localhost", "router.lan", "server.internal", "bad..example.com")) {
            assertThrows<UnknownHostException> { vpn.lookup(host) }
        }
        assertThrows<UnknownHostException> { PublicSourceDns(resolver).lookup("search.example.com") }
    }

    fun vpnDnsStillRejectsEveryMixedPrivateAnswer() {
        val fake = InetAddress.getByName("198.18.0.2")
        for (host in listOf("127.0.0.1", "10.0.0.1", "172.16.5.1", "192.168.1.1", "169.254.1.2",
                "100.64.0.1", "0.0.0.0", "198.51.100.1", "::1", "fe80::1", "fd00::1", "::ffff:10.0.0.2")) {
            val privateAddress = InetAddress.getByName(host)
            val dns = PublicSourceDns(object : Dns {
                override fun lookup(hostname: String) = listOf(fake, privateAddress)
            }, boundToVpn = true)
            assertThrows<UnknownHostException> { dns.lookup("search.example.com") }
            check(!allowsSourceAddress("search.example.com", privateAddress, boundToVpn = true))
        }
    }

    fun vpnRouteRequiresAnApprovedHttpsSourceOnEachHop() {
        val config = SourceNetworkSettings()
        val source = SourceNetworkPolicy(allowHttp = true, allowedHosts = setOf("example.com"))
        check(config.canUseSourceVpn(request.url, source))
        check(!config.canUseSourceVpn(request.url, policy))
        check(!config.canUseSourceVpn(request.url, source.copy(allowedHosts = setOf("other.example.com"))))
        val downgrade = redirectedSourceRequest(request, "http://example.com/plain", 0, source)
        check(!config.canUseSourceVpn(downgrade.url, source))
        check(!config.canUseSourceVpn(source.url("https://example.com:8443/"), source))
        check(!config.copy(dohEnabled = true).canUseSourceVpn(request.url, source))
        for (proxy in listOf(SourceProxy.HTTP_CONNECT, SourceProxy.SOCKS5)) {
            check(!config.copy(proxy = proxy).canUseSourceVpn(request.url, source))
        }
    }

    fun imageVpnScopeIncludesRuleHostsButDoesNotTrustExternalRedirects() {
        val dir = listOf(File("app/src/main/assets/rules/builtin"), File("src/main/assets/rules/builtin"))
            .first(File::isDirectory)
        val config = SourceNetworkSettings()
        for (source in listOf("btplayer-javbus.json", "btplayer-jav321.json")) {
            val rule = RuleCodec.decode(dir.resolve(source).readBytes())
            val policy = rule.imagePolicy()
            val image = policy.url(rule.domains.candidates.first() + "pics/example.jpg")
            check(config.canUseSourceVpn(image, policy))
            val first = Request.Builder().url(image).build()
            val same = redirectedSourceRequest(first, "/pics/next.jpg", 0, policy)
            check(config.canUseSourceVpn(same.url, policy))
            // An ordinary public CDN still works but does not inherit the VPN exception.
            val other = redirectedSourceRequest(first, "https://cdn.example.org/picture.jpg", 0, policy)
            check(!config.canUseSourceVpn(other.url, policy))
            check(!config.canUseSourceVpn(image, rule.policy()))
            check(!config.copy(dohEnabled = true).canUseSourceVpn(image, policy))
            check(!config.copy(proxy = SourceProxy.HTTP_CONNECT).canUseSourceVpn(image, policy))
            assertThrows<UnsafeSourceAddress> { redirectedSourceRequest(first, "https://198.18.0.2/", 0, policy) }
        }
    }

    fun exactSubtitleOriginsRequireMatchingHttpsHostAndPort() {
        val config = SourceNetworkSettings()
        val query = xunleiQueries("example").first()
        for (fixed in listOf(subtitleCatPolicy, xunleiFiles, SourceNetworkPolicy(exactOrigin = query))) {
            val url = checkNotNull(fixed.exactOrigin)
            check(config.canUseSourceVpn(url, fixed))
            check(!config.canUseSourceVpn(url.newBuilder().host("other.example.com").build(), fixed))
            check(!config.canUseSourceVpn(url.newBuilder().port(8443).build(), fixed))
            check(!config.canUseSourceVpn(url, fixed.copy(allowedHosts = setOf("other.example.com"))))
            check(!config.copy(dohEnabled = true).canUseSourceVpn(url, fixed))
            check(!config.copy(proxy = SourceProxy.SOCKS5).canUseSourceVpn(url, fixed))
        }
    }

    fun publicCacheOnlyResolvesFixedEndpointsForPublicV1() = runBlocking {
        val hosts = CopyOnWriteArrayList<String>()
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                hosts.add(hostname)
                return emptyList() // stop before any socket is opened
            }
        }
        val client = OkHttpClient.Builder().dns(resolver).build()
        try {
            val cache = PublicMetadataCacheClient(client)
            val aliases = listOf(TorrentHashAlias(HashKind.V1, ByteArray(20)))
            check(cache.fetch(TorrentPrivacy.PRIVATE, aliases) == null)
            check(cache.fetch(TorrentPrivacy.UNKNOWN, aliases) == null)
            check(cache.fetch(TorrentPrivacy.PUBLIC, listOf(TorrentHashAlias(HashKind.V2, ByteArray(32)))) == null)
            check(hosts.isEmpty())
            check(cache.fetch(TorrentPrivacy.PUBLIC, aliases) == null)
            assertEquals(setOf("itorrents.org", "btcache.me", "torrage.info"), hosts.toSet())
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    fun unboundClientRejectsSyntheticDnsEvenWithCustomResolver() {
        val fake = InetAddress.getByName("198.18.0.9")
        val synthetic = object : Dns {
            override fun lookup(hostname: String) = listOf(fake)
        }
        val base = OkHttpClient()
        val direct = base.newBuilder().publicRoute(null, null, synthetic).build()
        check(base.connectionPool !== direct.connectionPool)
        assertThrows<UnknownHostException> { direct.dns.lookup("media.example.org") }
        assertThrows<UnknownHostException> { direct.dns.lookup("198.18.0.9") }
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

    fun sourceRequestDiagnosticsKeepStatusAndHideAddresses() {
        val log = sourceRequestDiagnostic(request, 503, 275, request.url)
        check("status=503" in log && "elapsedMs=275" in log && "mirror=" in log)
        check(listOf("private-value", "example.com", "signature", "Authorization").none { it in log })
        val changed = request.newBuilder().url("https://example.com/other?token=changed").build()
        assertEquals(log, sourceRequestDiagnostic(changed, 503, 275, changed.url))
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

    fun retryAfterIsCappedAtFifteenMinutes() {
        val end = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochSecond(3600).atOffset(ZoneOffset.UTC))
        assertEquals(900_000L, retryAfterMillis(end, 0))
        assertEquals(900_000L, retryAfterMillis("901", 0))
        assertEquals(900_000L, retryAfterMillis("999999999999999999999", 0))
        assertEquals(30_000L, retryAfterMillis("-1", 0))
    }

    fun sourceGetAppliesDefaultHeadersAndAllowsUserAgentOverride() = runBlocking {
        val headers = CopyOnWriteArrayList<List<String?>>()
        withSourceHttpFixture({ exchange ->
            headers.add(listOf("User-Agent", "Accept", "Accept-Language").map(exchange.requestHeaders::get))
            exchange.send(200)
        }) { network, origin, _, policy ->
            check(network.get("test/source", origin, policy) is SourceResult.Success)
            check(network.get("test/source", origin, policy,
                Headers.Builder().add("User-Agent", "Rule UA").build()) is SourceResult.Success)
            val first = headers[0]
            check(first[0].orEmpty().contains("Android") && first[0].orEmpty().contains("Chrome/") &&
                first[0].orEmpty().contains("Mobile"))
            check(first[1].orEmpty().contains("text/html") && first[1].orEmpty().contains("application/json"))
            check(first[2].orEmpty().isNotBlank())
            assertEquals(listOf("Rule UA", first[1], first[2]), headers[1])
        }
    }

    fun sourceGetRateLimitsOnlyTheSourceThatReceived429() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        withSourceHttpFixture({ exchange ->
            val path = exchange.requestURI.path
            requests += path
            if (path == "/busy") {
                exchange.responseHeaders.set("Retry-After", "1200")
                exchange.send(429)
            } else exchange.send(200)
        }) { network, origin, _, policy ->
            assertEquals(SourceResult.Failure(SourceError.RateLimited(900_000)),
                network.get("test/limited", "$origin/busy", policy))
            val blocked = network.get("test/limited", "$origin/other", policy) as SourceResult.Failure
            check(((blocked.error as SourceError.RateLimited).retryAfterMs ?: 0) in 1..900_000)
            check(network.get("test/unlimited", "$origin/other", policy) is SourceResult.Success)
            assertEquals(listOf("/busy", "/other"), requests.toList())
        }
    }

    fun sourceGetKeepsCookiesOnSameOriginAndDropsThemAfterCrossing() = runBlocking {
        val cookies = CopyOnWriteArrayList<Pair<String, String?>>()
        withSourceHttpFixture({ exchange ->
            val path = exchange.requestURI.path
            cookies += path to exchange.requestHeaders.get("Cookie")
            val host = checkNotNull(exchange.requestHeaders.get("Host"))
            val target = when (path) {
                "/start" -> {
                    exchange.responseHeaders.set("Set-Cookie", "sid=fixture-cookie; Path=/")
                    "/same"
                }
                "/same" -> "http://${host.replace("fixture.example", "mirror.example")}/cross"
                "/cross" -> "http://${host.replace("mirror.example", "fixture.example")}/end"
                else -> null
            }
            if (target == null) exchange.send(200) else {
                exchange.responseHeaders.set("Location", target)
                exchange.send(302)
            }
        }) { network, origin, _, policy ->
            check(network.get("test/source", "$origin/start", policy) is SourceResult.Success)
            assertEquals(listOf("/start" to null, "/same" to "sid=fixture-cookie", "/cross" to null, "/end" to null),
                cookies.toList())
        }
    }

    fun sourceGetRejectsTheSixthRedirect() = runBlocking {
        val requests = CopyOnWriteArrayList<Int>()
        withSourceHttpFixture({ exchange ->
            val hop = exchange.requestURI.path.substringAfterLast('/').toInt()
            requests += hop
            exchange.responseHeaders.set("Location", "/hop/${hop + 1}")
            exchange.send(302)
        }) { network, origin, _, policy ->
            val result = network.get("test/source", "$origin/hop/0", policy)
            check(result is SourceResult.Failure && result.error is SourceError.Blocked)
            assertEquals((0..5).toList(), requests.toList())
        }
    }

    fun sourceGetMarksResponsesAtOrAboveByteLimit() = runBlocking {
        withSourceHttpFixture({ exchange ->
            exchange.send(200, exchange.requestURI.path.substringAfterLast('/').encodeToByteArray())
        }) { network, origin, _, policy ->
            fun response(result: SourceResult<SourceHttpResponse>) = (result as SourceResult.Success).value
            val small = response(network.get("test/source", "$origin/123", policy, limitBytes = 4))
            val exact = response(network.get("test/source", "$origin/1234", policy, limitBytes = 4))
            val over = response(network.get("test/source", "$origin/12345", policy, limitBytes = 4))
            check(!small.truncated && exact.truncated && over.truncated)
            assertEquals("123", small.body.decodeToString())
            assertEquals("1234", exact.body.decodeToString())
            assertEquals("1234", over.body.decodeToString())
        }
    }

    fun responseDecodesContentTypeBeforeHtmlMetaThenUtf8() {
        val gbk = charset("GBK")
        val text = "<meta charset=GBK><title>测试</title>"
        fun response(input: ByteArray, contentType: String) =
            SourceHttpResponse(request.url, 200, Headers.Builder().add("Content-Type", contentType).build(), input)
        assertEquals(text, response(text.toByteArray(gbk), "text/html").decodeText())
        val httpEquiv = "<meta http-equiv='Content-Type' content='text/html; charset=GBK'><title>测试</title>"
        assertEquals(httpEquiv, response(httpEquiv.toByteArray(gbk), "text/html; charset=unknown-charset").decodeText())
        assertEquals(text, response(text.encodeToByteArray(), "text/html; charset=UTF-8").decodeText())
        assertEquals("测试", response("测试".encodeToByteArray(), "text/html").decodeText())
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
