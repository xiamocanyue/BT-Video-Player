package com.btplayer.app.engine.stream

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.domain.SourceResult
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import okhttp3.Headers
import okhttp3.HttpUrl

internal class OnlineHlsTicket(val url: String, private val revoke: () -> Unit) : Closeable {
    override fun close() = revoke()
    override fun toString() = "OnlineHlsTicket"
}

private const val PLAYLIST_LIMIT = 1024 * 1024
private const val SEGMENT_LIMIT = 8 * 1024 * 1024
private const val MAX_SEGMENTS = 20_000
private const val MAX_RESOLVED_CHARS = 4 * 1024 * 1024
private val durationPattern = Regex("""[0-9]{1,5}(?:\.[0-9]{1,9})?""")
private val bandwidthPattern = Regex("""(?:^|,)BANDWIDTH=([0-9]{1,10})(?:,|$)""")
private val segmentName = Regex("""(0|[1-9][0-9]{0,4})\.ts""")

private fun invalid(): Nothing = throw IOException("无法加载此 HLS 点播内容")

/** All origin requests, including redirects, go through NetworkStack. Only the
 * generated playlist and numbered transport streams are exposed to the player. */
internal class OnlineHls private constructor(
    private val network: NetworkStack,
    private val sourceId: String,
    private val policy: SourceNetworkPolicy,
) : Closeable {
    private val lifetime = Job()
    private val segments = mutableListOf<HttpUrl>()
    private lateinit var playlist: ByteArray

    companion object {
        suspend fun open(
            network: NetworkStack, sourceId: String, url: String, allowedHosts: Set<String>,
        ): OnlineHls {
            val policy = SourceNetworkPolicy(allowedHosts = allowedHosts.toSet())
            val session = OnlineHls(network, "hls:$sourceId", policy)
            withContext(Dispatchers.Default) { session.load(policy.url(url), masterAllowed = true) }
            return session
        }
    }

    override fun close() = lifetime.cancel()

    private suspend fun fetch(url: HttpUrl, limit: Int): Pair<HttpUrl, ByteArray> {
        val result = network.get(
            sourceId, url.toString(), policy, Headers.headersOf("Accept", "*/*"), limit,
        )
        val response = (result as? SourceResult.Success)?.value ?: invalid()
        if (response.status != 200 || response.truncated || response.body.isEmpty()) invalid()
        return policy.check(response.url) to response.body
    }

    private suspend fun load(url: HttpUrl, masterAllowed: Boolean) {
        val (base, bytes) = fetch(url, PLAYLIST_LIMIT)
        val lines = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence().iterator()
        if (lines.next() != "#EXTM3U") invalid()
        var variant: HttpUrl? = null
        var bestRate = 0L
        var rate: Long? = null
        var duration: String? = null
        var resolvedChars = 0
        var target = 0
        var ended = false
        val media = StringBuilder()
        for (line in lines) {
            currentCoroutineContext().ensureActive()
            if (line.isEmpty()) continue
            if (line.length > 8192 || line.any { it.isISOControl() || it == '\uFFFD' }) invalid()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    if (ended || !masterAllowed || rate != null || duration != null || segments.isNotEmpty()) invalid()
                    rate = bandwidthPattern.find(line.substringAfter(':'))?.groupValues?.get(1)?.toLongOrNull()
                        ?: invalid()
                }
                line.startsWith("#EXTINF:") -> {
                    if (rate != null || variant != null || duration != null || ended) invalid()
                    duration = line.substringAfter(':').substringBefore(',')
                    if (!durationPattern.matches(duration) || duration.toDouble() <= 0) invalid()
                    target = maxOf(target, kotlin.math.ceil(duration.toDouble()).toInt())
                }
                line == "#EXT-X-ENDLIST" -> ended = true
                line == "#EXT-X-DISCONTINUITY" -> media.append("#EXT-X-DISCONTINUITY\n")
                line == "#EXT-X-INDEPENDENT-SEGMENTS" ||
                    line.startsWith("#EXT-X-VERSION:") || line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ||
                    line.startsWith("#EXT-X-TARGETDURATION:") || line.startsWith("#EXT-X-PLAYLIST-TYPE:") ||
                    line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> Unit
                // Refuse unsupported modes (keys, byte ranges, external renditions,
                // init maps...) instead of handing arbitrary URI attributes to mpv.
                line.startsWith("#EXT") -> invalid()
                line.startsWith('#') -> Unit
                else -> {
                    if (line.any { it.isWhitespace() || it == '\\' }) invalid()
                    val remote = policy.check(base.resolve(line) ?: invalid())
                    // Even short references may repeat a very long base path.
                    resolvedChars += remote.toString().length
                    if (resolvedChars > MAX_RESOLVED_CHARS) invalid()
                    if (rate != null) {
                        if (rate > bestRate) {
                            bestRate = rate
                            variant = remote
                        }
                        rate = null
                    } else {
                        if (duration == null || ended || segments.size >= MAX_SEGMENTS) invalid()
                        media.append("#EXTINF:").append(duration).append(",\n")
                            .append(segments.size).append(".ts\n")
                        segments.add(remote)
                        duration = null
                    }
                }
            }
        }
        if (rate != null || duration != null) invalid()
        if (variant != null) return load(variant, masterAllowed = false)
        if (!ended || segments.isEmpty()) invalid()
        playlist = ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$target\n" +
            media + "#EXT-X-ENDLIST\n").toByteArray()
    }

    suspend fun read(name: String): ByteArray? {
        if (!lifetime.isActive) return null
        if (name == "index.m3u8") return playlist
        val index = segmentName.matchEntire(name)?.groupValues?.get(1)?.toInt() ?: return null
        val url = segments.getOrNull(index) ?: return null
        val job = currentCoroutineContext().job
        val revoke = lifetime.invokeOnCompletion { job.cancel() }
        try {
            val (_, bytes) = fetch(url, SEGMENT_LIMIT)
            // Never return a second manifest, an error page or a partial segment.
            if (bytes.size % 188 != 0 || (bytes.indices step 188).any { bytes[it] != 0x47.toByte() }) invalid()
            return bytes
        } finally {
            revoke.dispose()
        }
    }
}
