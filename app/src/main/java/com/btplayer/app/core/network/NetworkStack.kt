package com.btplayer.app.core.network

import android.net.Network
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.nio.charset.Charset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.dnsoverhttps.DnsOverHttps
import org.jsoup.Jsoup

internal data class SourceNetworkSettings(
    val proxy: SourceProxy = SourceProxy.DIRECT,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val dohEnabled: Boolean = false,
    val dohUrl: String = "",
) {
    override fun toString() = "SourceNetworkSettings(proxy=$proxy, dohEnabled=$dohEnabled)"

    // A redirect must qualify on its own. Arbitrary URLs (including subscription
    // indexes) and user-selected proxy / DoH paths retain strict public DNS.
    fun canUseSourceVpn(url: HttpUrl, policy: SourceNetworkPolicy): Boolean {
        if (proxy != SourceProxy.DIRECT || dohEnabled || !url.isHttps || url.port != 443) return false
        if (policy.exactOrigin != null && !sameOrigin(url, policy.exactOrigin)) return false
        return policy.allowedHosts?.contains(url.host)
            ?: (policy.exactOrigin != null || url.host in policy.vpnImageHosts)
    }
}

internal class SourceHttpResponse(
    val url: HttpUrl,
    val status: Int,
    val headers: Headers,
    val body: ByteArray,
    val truncated: Boolean = false,
    val firstByteMs: Long? = null,
) {
    fun decodeText(): String {
        val headerCharset = headers["Content-Type"]?.toMediaTypeOrNull()?.charset()
        return body.toString(headerCharset ?: htmlCharset() ?: Charsets.UTF_8)
    }

    private fun htmlCharset(): Charset? {
        val preview = String(body, 0, minOf(body.size, 4096), Charsets.ISO_8859_1)
        if (!preview.contains("<meta", ignoreCase = true)) return null
        return Jsoup.parse(preview).select("meta[charset], meta[http-equiv=content-type][content]")
            .firstNotNullOfOrNull { meta ->
                if (meta.hasAttr("charset")) {
                    runCatching { Charset.forName(meta.attr("charset").trim()) }.getOrNull()
                } else meta.attr("content").toMediaTypeOrNull()?.charset()
            }
    }

    override fun toString() = "SourceHttpResponse(status=$status, bytes=${body.size}, truncated=$truncated)"
}

internal fun sourceRequestHeaders(headers: Headers = Headers.Builder().build()): Headers =
    headers.newBuilder().apply {
        if (headers["User-Agent"] == null) add("User-Agent",
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
        if (headers["Accept"] == null) add("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
        if (headers["Accept-Language"] == null) add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
    }.build()

internal fun interface SourceImageClient {
    suspend fun get(sourceId: String, url: String, policy: SourceNetworkPolicy, headers: Headers): SourceResult<SourceHttpResponse>
}

internal class NetworkStack private constructor(
    private val settings: Flow<SourceNetworkSettings>,
    private val testClient: OkHttpClient?,
    private val diagnostics: (String) -> Unit,
    private val activeVpn: () -> Network?,
) {
    constructor(
        settings: Flow<SourceNetworkSettings>,
        activeVpn: () -> Network? = { null },
        diagnostics: (String) -> Unit = {},
    ) : this(settings, null, diagnostics, activeVpn)

    companion object {
        @androidx.annotation.VisibleForTesting
        internal fun forTesting(settings: Flow<SourceNetworkSettings>, client: OkHttpClient) =
            NetworkStack(settings, client, {}, { null })
    }
    private val root = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
    private val sessions = ConcurrentHashMap<String, SourceSession>()
    private val started = System.nanoTime()
    private var current: Pair<SourceNetworkSettings, OkHttpClient>? = null
    private var vpnClient: Pair<Network, OkHttpClient>? = null

    private val loopbackClient = root.newBuilder()
        .connectionPool(ConnectionPool())
        .addInterceptor { chain ->
            val url = chain.request().url
            if (url.host !in setOf("127.0.0.1", "::1") || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                throw UnsafeSourceAddress()
            }
            chain.proceed(chain.request())
        }
        .build()

    /** Trusted local playback clients use a separate path with no proxy, DoH, cookies or redirects. */
    fun loopbackClient(): OkHttpClient = loopbackClient

    fun imageClient(): SourceImageClient = SourceImageClient { sourceId, url, policy, headers ->
        get(sourceId, url, policy, headers, limitBytes = 6 * 1024 * 1024)
    }

    suspend fun get(
        sourceId: String,
        url: String,
        policy: SourceNetworkPolicy = SourceNetworkPolicy(),
        headers: Headers = Headers.Builder().build(),
        limitBytes: Int = 2 * 1024 * 1024,
    ) = request(sourceId, url, policy, headers, limitBytes, null)

    suspend fun post(
        sourceId: String,
        url: String,
        policy: SourceNetworkPolicy,
        headers: Headers,
        body: RequestBody,
    ) = request(sourceId, url, policy, headers, 2 * 1024 * 1024, body)

    private suspend fun request(
        sourceId: String, url: String, policy: SourceNetworkPolicy, headers: Headers,
        limitBytes: Int, body: RequestBody?,
    ): SourceResult<SourceHttpResponse> {
        require(limitBytes in 1..8 * 1024 * 1024)
        val session = sessions.computeIfAbsent(sourceId) { SourceSession() }
        return session.permits.withPermit {
            val waiting = session.retryAt.get() - elapsedMillis()
            if (waiting > 0) return@withPermit SourceResult.Failure(SourceError.RateLimited(waiting))
            try {
                val origin = policy.url(url)
                var request = Request.Builder().url(origin).headers(sourceRequestHeaders(headers))
                    .removeHeader("Host").removeHeader("Proxy-Authorization")
                    .apply { if (body != null) post(body) }.build()
                val config = settings.first()
                var sentCrossOrigin = false
                var hops = 0
                while (true) {
                    val blockedFor = session.retryAt.get() - elapsedMillis()
                    if (blockedFor > 0) return@withPermit SourceResult.Failure(SourceError.RateLimited(blockedFor))
                    val vpn = if (config.canUseSourceVpn(request.url, policy)) activeVpn() else null
                    val noCookies = testClient ?: clientFor(config, vpn)
                    val client = if (sentCrossOrigin) noCookies else session.client(noCookies)
                    val requestedAt = elapsedMillis()
                    val response = execute(client, request, limitBytes)
                    diagnostics(sourceRequestDiagnostic(request, response.status, elapsedMillis() - requestedAt, origin))
                    if (response.status == 429) {
                        val interval = retryAfterMillis(response.headers["Retry-After"], System.currentTimeMillis())
                        val now = elapsedMillis()
                        val deadline = now + interval.coerceAtMost(Long.MAX_VALUE - now)
                        session.retryAt.accumulateAndGet(deadline, ::maxOf)
                        return@withPermit SourceResult.Failure(SourceError.RateLimited(interval))
                    }
                    val location = response.headers["Location"]
                    if (response.status !in sourceRedirectCodes || location == null) {
                        return@withPermit SourceResult.Success(response)
                    }
                    val next = redirectedSourceRequest(request, location, hops++, policy, response.status)
                    sentCrossOrigin = sentCrossOrigin || !sameOrigin(request.url, next.url)
                    request = next
                }
                @Suppress("UNREACHABLE_CODE")
                error("Request loop completed unexpectedly")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: UnsafeSourceAddress) {
                SourceResult.Failure(SourceError.Blocked("源地址不符合网络策略"))
            } catch (_: SourceRedirectLimit) {
                SourceResult.Failure(SourceError.Blocked("重定向次数超过上限"))
            } catch (_: IOException) {
                SourceResult.Failure(SourceError.Network)
            } catch (_: IllegalArgumentException) {
                SourceResult.Failure(SourceError.Blocked("网络设置或请求参数无效"))
            }
        }
    }

    @Synchronized
    private fun clientFor(config: SourceNetworkSettings, vpn: Network?): OkHttpClient {
        if (vpn == null) {
            current?.let { if (it.first == config) return it.second }
        } else {
            vpnClient?.let { if (it.first == vpn) return it.second }
        }
        val builder = root.newBuilder().publicRoute(vpn, activeVpn = vpn)
        if (vpn != null) {
            val client = builder.build()
            vpnClient?.second?.connectionPool?.evictAll()
            vpnClient = vpn to client
            return client
        }
        if (config.proxy != SourceProxy.DIRECT) {
            require(config.proxyHost.isNotBlank() && config.proxyPort in 1..65535)
            builder.socketFactory(PinnedTunnelSocketFactory(config.proxy, config.proxyHost, config.proxyPort))
        }
        if (config.dohEnabled) {
            val endpoint = SourceNetworkPolicy().url(config.dohUrl)
            val bootstrap = builder.build().newBuilder().dispatcher(Dispatcher()).addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                try {
                    if (response.body?.source()?.request(65_537) == true) throw IOException("DNS answer exceeds limit")
                    response
                } catch (error: IOException) {
                    response.close()
                    throw error
                }
            }.build()
            val doh = DnsOverHttps.Builder().client(bootstrap).url(endpoint)
                .systemDns(PublicSourceDns(Dns.SYSTEM)).post(true).build()
            builder.dns(PublicSourceDns(doh))
        }
        val client = builder.build()
        current?.second?.connectionPool?.evictAll()
        current = config to client
        return client
    }

    private fun elapsedMillis(): Long = (System.nanoTime() - started) / 1_000_000L

    private suspend fun execute(client: OkHttpClient, request: Request, limitBytes: Int): SourceHttpResponse =
        suspendCancellableCoroutine { continuation ->
            val startedAt = System.nanoTime()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val firstByteMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                    val buffered = try {
                        response.use {
                            val source = it.body?.source()?.takeUnless { _ -> it.code in sourceRedirectCodes || it.code == 429 }
                            val limit = limitBytes.toLong()
                            val truncated = source?.request(limit) == true
                            val body = source?.readByteArray(minOf(source.buffer.size, limit)) ?: ByteArray(0)
                            SourceHttpResponse(it.request.url, it.code, it.headers, body, truncated, firstByteMs)
                        }
                    } catch (failure: IOException) {
                        continuation.resumeWith(Result.failure(failure))
                        return
                    }
                    continuation.resume(buffered)
                }
            })
        }
}

/** Resolve and connect on the same network. A bound Wi-Fi or cellular network is not a VPN.
 * Keep connection pools separate so a route cannot reuse sockets from another network. */
internal fun OkHttpClient.Builder.publicRoute(
    network: Network?,
    activeVpn: Network?,
    systemDns: Dns = Dns.SYSTEM,
): OkHttpClient.Builder {
    val boundToVpn = network != null && network == activeVpn
    val resolver = if (network == null) systemDns else object : Dns {
        override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
    }
    if (network != null) socketFactory(network.socketFactory)
    return connectionPool(ConnectionPool())
        .dns(PublicSourceDns(resolver, boundToVpn))
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            val peer = chain.connection()?.route()?.socketAddress?.address ?: throw UnsafeSourceAddress()
            if (!allowsSourceAddress(url.host, peer, boundToVpn && url.isHttps && url.port == 443)) {
                throw UnsafeSourceAddress()
            }
            chain.proceed(chain.request())
        }
}

private class SourceSession {
    val permits = Semaphore(2)
    val retryAt = AtomicLong()
    private val cookies = SourceCookieJar()
    private var cached: Pair<OkHttpClient, OkHttpClient>? = null

    @Synchronized
    fun client(base: OkHttpClient): OkHttpClient {
        cached?.let { if (it.first === base) return it.second }
        return base.newBuilder().cookieJar(cookies).build().also { cached = base to it }
    }
}

internal class SourceCookieJar : CookieJar {
    private val stored = linkedMapOf<Triple<String, String, String>, Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) {
            val key = Triple(cookie.name, cookie.domain, cookie.path)
            stored.remove(key)
            if (cookie.expiresAt > System.currentTimeMillis() && cookie.matches(url)) stored[key] = cookie
        }
        while (stored.size > 256) stored.remove(stored.keys.first())
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        stored.entries.removeAll { it.value.expiresAt <= now }
        return stored.values.filter { it.matches(url) }.sortedByDescending { it.path.length }
    }
}

internal fun retryAfterMillis(value: String?, nowMillis: Long): Long {
    val raw = value?.trim().orEmpty()
    val maxMillis = TimeUnit.MINUTES.toMillis(15)
    if (raw.isNotEmpty() && raw.all { it in '0'..'9' }) {
        val seconds = raw.toLongOrNull() ?: Long.MAX_VALUE
        return seconds.coerceAtMost(maxMillis / 1000) * 1000
    }
    return runCatching {
        (ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMillis)
            .coerceIn(0, maxMillis)
    }.getOrDefault(30_000L)
}


internal fun sourceRequestDiagnostic(request: Request, status: Int, elapsedMs: Long, mirror: HttpUrl): String {
    fun maskedOrigin(url: HttpUrl): String {
        val address = "${url.scheme}:${url.host}:${url.port}"
        return MessageDigest.getInstance("SHA-256").digest(address.encodeToByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
    }
    return "status=$status elapsedMs=$elapsedMs address=${maskedOrigin(request.url)} mirror=${maskedOrigin(mirror)}"
}
