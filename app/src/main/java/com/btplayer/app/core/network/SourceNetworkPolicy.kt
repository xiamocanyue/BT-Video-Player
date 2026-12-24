package com.btplayer.app.core.network

import com.btplayer.app.core.diagnostics.DiagnosticLog
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

internal class UnsafeSourceAddress : IOException("源地址不符合网络策略")
internal class SourceRedirectLimit : IOException("重定向次数超过上限")

internal data class SourceNetworkPolicy(
    val allowHttp: Boolean = false,
    val allowedHosts: Set<String>? = null,
    val exactOrigin: HttpUrl? = null,
    // A cover may use a public CDN outside the rule. Only declared hosts get the VPN exception.
    val vpnImageHosts: Set<String> = emptySet(),
) {
    fun url(raw: String): HttpUrl {
        if ((!raw.startsWith("https://", true) && !raw.startsWith("http://", true)) ||
            raw.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) throw UnsafeSourceAddress()
        return check(raw.toHttpUrlOrNull() ?: throw UnsafeSourceAddress())
    }

    fun check(url: HttpUrl): HttpUrl {
        if ((!url.isHttps && !allowHttp) || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            (allowedHosts != null && url.host !in allowedHosts) ||
            (exactOrigin != null && !sameOrigin(url, exactOrigin))) throw UnsafeSourceAddress()
        literalAddress(url.host)?.let { if (!isPublicAddress(it)) throw UnsafeSourceAddress() }
        return url
    }

    override fun toString() = "SourceNetworkPolicy(allowHttp=$allowHttp)"
}

private val ipv4Literal = Regex("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}")

private fun literalAddress(host: String): InetAddress? {
    if (':' !in host) {
        if (!ipv4Literal.matches(host)) return null
        val parts = host.split('.').map(String::toInt)
        if (parts.any { it !in 0..255 }) throw UnsafeSourceAddress()
        return InetAddress.getByAddress(parts.map(Int::toByte).toByteArray())
    }
    return try {
        InetAddress.getByName(host)
    } catch (_: UnknownHostException) {
        throw UnsafeSourceAddress()
    }
}

internal class PublicSourceDns(
    private val delegate: Dns,
    private val boundToVpn: Boolean = false,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val literal = try {
            literalAddress(hostname)
        } catch (_: UnsafeSourceAddress) {
            throw UnknownHostException("Invalid source address")
        }
        val addresses = if (literal != null) listOf(literal) else delegate.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { !allowsSourceAddress(hostname, it, boundToVpn) }) {
            val fakeIp = addresses.any(::isFakeIpV4)
            val reason = when {
                addresses.isEmpty() -> "empty"
                fakeIp -> "fake-ip-198.18"
                else -> "non-public"
            }
            DiagnosticLog.w("BtSource", "DNS blocked reason=$reason count=${addresses.size}")
            throw UnknownHostException("Non-public source address")
        }
        return addresses
    }
}

// An RFC 2544 address may represent a DNS name inside a VPN tunnel. Keep these
// addresses non-public for URL literals, proxy tunnels and all other callers.
internal fun allowsSourceAddress(host: String, address: InetAddress, boundToVpn: Boolean): Boolean {
    if (isPublicAddress(address)) return true
    if (!boundToVpn || !isFakeIpV4(address)) return false
    val name = host.lowercase().removeSuffix(".")
    val suffix = name.substringAfterLast('.', "")
    return suffix.isNotEmpty() && suffix.first() in 'a'..'z' && suffix !in localSuffixes &&
        name.split('.').all { label -> labelPattern.matches(label) }
}

private val localSuffixes = setOf("localhost", "local", "localdomain", "lan", "internal", "home", "arpa")
private val labelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

private fun isFakeIpV4(address: InetAddress): Boolean {
    val bytes = address.address
    return bytes.size == 4 && (bytes[0].toInt() and 255) == 198 && (bytes[1].toInt() and 255) in 18..19
}

internal fun isPublicAddress(address: InetAddress): Boolean {
    val bytes = address.address
    if (bytes.size == 4) return isPublicIpv4(bytes, 0)
    if (bytes.size != 16) return false
    if ((0..9).all { bytes[it].toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1) {
        return isPublicIpv4(bytes, 12)
    }
    val first = bytes[0].toInt() and 255
    val second = bytes[1].toInt() and 255
    val third = bytes[2].toInt() and 255
    val fourth = bytes[3].toInt() and 255
    // Globally routed IPv6 unicast only. Exclude the special, documentation and transition ranges.
    return first in 0x20..0x3f &&
        !(first == 0x20 && second == 0x01 && (third <= 0x01 || (third == 0x0d && fourth == 0xb8))) &&
        !(first == 0x20 && second == 0x02) &&
        !(first == 0x3f && second == 0xff && third < 0x10)
}

private fun isPublicIpv4(bytes: ByteArray, offset: Int): Boolean {
    val a = bytes[offset].toInt() and 255
    val b = bytes[offset + 1].toInt() and 255
    val c = bytes[offset + 2].toInt() and 255
    return when (a) {
        0, 10, 127, in 224..255 -> false
        100 -> b !in 64..127
        169 -> b != 254
        172 -> b !in 16..31
        192 -> !(b == 168 || (b == 0 && (c == 0 || c == 2)) || (b == 88 && c == 99))
        198 -> !(b in 18..19 || (b == 51 && c == 100))
        203 -> !(b == 0 && c == 113)
        else -> true
    }
}

internal const val MAX_SOURCE_REDIRECTS = 5
internal val sourceRedirectCodes = setOf(301, 302, 303, 307, 308)

internal fun sameOrigin(first: HttpUrl, second: HttpUrl): Boolean =
    first.scheme == second.scheme && first.host == second.host && first.port == second.port

internal fun redirectedSourceRequest(
    request: Request, location: String, hopsTaken: Int, policy: SourceNetworkPolicy,
    status: Int = 302,
): Request {
    if (hopsTaken >= MAX_SOURCE_REDIRECTS) throw SourceRedirectLimit()
    val target = policy.check(request.url.resolve(location) ?: throw UnsafeSourceAddress())
    return request.newBuilder().url(target).apply {
        if (request.method == "POST") {
            // Never replay a search body to another origin, including a different mirror.
            if (!sameOrigin(request.url, target)) throw UnsafeSourceAddress()
            if (status != 307 && status != 308) {
                get()
                removeHeader("Content-Type")
                removeHeader("Content-Length")
                removeHeader("Transfer-Encoding")
            }
        }
        if (!sameOrigin(request.url, target)) {
            removeHeader("Cookie")
            removeHeader("Authorization")
            removeHeader("Proxy-Authorization")
            removeHeader("Referer")
        }
    }.build()
}

/** Keep diagnostics independent of host, path, request headers, bodies and exception messages. */
internal fun sourceNetworkLogLine(request: Request, status: Int): String {
    val method = if (request.method == "GET" || request.method == "HEAD") request.method else "request"
    return "Source HTTP $method status=$status"
}
