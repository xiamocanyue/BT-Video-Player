package com.btplayer.app.engine.source

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.core.network.UnsafeSourceAddress
import com.btplayer.app.domain.SourceResult
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.jsoup.Jsoup

/** A stable page template, never the temporary URL returned by the page. */
internal class OnlineSource private constructor(
    val template: String, val host: String, val hosts: Set<String>,
) {
    companion object {
        fun parse(input: String, cdn: String): OnlineSource? {
            val template = input.trim()
            if (template.length !in 1..2048 || cdn.length > 1024 ||
                template.indexOf("{code}") < 0 || template.indexOf("{code}") != template.lastIndexOf("{code}") ||
                "{code}" !in template.substringAfter("://").substringAfter('/', "")) return null
            val policy = SourceNetworkPolicy()
            return try {
                val page = policy.url(template.replace("{code}", "EXAMPLE-001"))
                if (page.fragment != null || page.port != 443 || !validHost(page.host)) return null
                // Do not save signed requests or credentials as a source template.
                if (page.query != null) {
                    val query = template.substringAfter('?')
                    if (!query.endsWith("={code}") ||
                        !query.removeSuffix("={code}").matches(Regex("[A-Za-z0-9_-]+"))) return null
                }
                val hosts = mutableSetOf(page.host)
                for (value in cdn.split(',')) {
                    val name = value.trim().lowercase()
                    if (name.isEmpty()) continue
                    if (!validHost(name) || policy.url("https://$name/").host != name) return null
                    hosts.add(name)
                }
                OnlineSource(template, page.host, hosts)
            } catch (_: UnsafeSourceAddress) {
                null
            }
        }

        private fun validHost(host: String) = host.length <= 253 && '.' in host &&
            host.substringAfterLast('.').any { it in 'a'..'z' } &&
            host.split('.').all { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) }
    }

    override fun toString() = "OnlineSource"

    suspend fun resolve(
        network: NetworkStack, key: PlaybackMediaKey.Online,
        choose: suspend (List<String>) -> Int,
        verify: suspend (OnlineVerification) -> OnlineVerification.VideoPage = { throw IOException("需要网页验证") },
    ): String {
        if (key.host != host) throw IOException("来源已变更")
        val policy = SourceNetworkPolicy(allowedHosts = hosts)
        val url = policy.url(template.replace("{code}", key.code))
        if (url.encodedPath.endsWith(".m3u8", true)) return url.toString()
        val result = network.get("hls:$host", url.toString(), policy, limitBytes = 1024 * 1024)
        val page = (result as? SourceResult.Success)?.value ?: throw IOException("无法请求播放页")
        if (page.isBrowserChallenge() && page.url.host == host && page.url.port == 443) {
            // Start at the stable template, never at a challenge redirect containing session parameters.
            val verified = verify(OnlineVerification(url))
            return withContext(Dispatchers.Default) {
                findPlaylist(verified.url, verified.videos, choose) ?: throw IOException("验证后没有可用的 HLS 清单")
            }
        }
        if (page.status != 200 || page.truncated) throw IOException("无法读取播放页")
        return withContext(Dispatchers.Default) {
            val text = page.decodeText()
            if (text.removePrefix("\uFEFF").startsWith("#EXTM3U")) return@withContext page.url.toString()
            findPlaylist(page.url, text, choose) ?: throw IOException("播放页没有可用的 HLS 清单")
        }
    }

    // A <video> may offer several quality/format alternatives for the same film.
    // Only hand the UI display labels, keeping signed URLs inside this request.
    internal suspend fun findPlaylist(
        base: HttpUrl, html: String, choose: suspend (List<String>) -> Int,
    ): String? {
        val policy = SourceNetworkPolicy(allowedHosts = hosts)
        val options = linkedMapOf<HttpUrl, String>()
        for (video in Jsoup.parse(html).select("video")) {
            val nodes = sequenceOf(video) + video.children().asSequence().filter { it.normalName() == "source" }
            val selected = nodes.firstNotNullOfOrNull { node ->
                val raw = node.attr("src").trim()
                if (raw.isEmpty() || raw.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) {
                    return@firstNotNullOfOrNull null
                }
                val url = base.resolve(raw) ?: return@firstNotNullOfOrNull null
                if (!url.encodedPath.endsWith(".m3u8", true) &&
                    node.attr("type").substringBefore(';').trim().lowercase() !in
                    setOf("application/vnd.apple.mpegurl", "application/x-mpegurl")) {
                    return@firstNotNullOfOrNull null
                }
                try {
                    policy.check(url).newBuilder().fragment(null).build()
                } catch (_: UnsafeSourceAddress) {
                    null
                }
            } ?: continue
            if (selected in options) continue
            val label = video.attr("title").ifBlank { video.attr("aria-label") }.trim()
                .takeIf { it.length in 1..100 && !it.contains("://") && '?' !in it && '=' !in it &&
                    it.none { c -> c.isISOControl() || c.category == CharCategory.FORMAT } }
            val number = options.size + 1
            options[selected] = if (label == null) "视频 $number" else "$number · $label"
        }
        if (options.isEmpty()) return null
        val index = if (options.size == 1) 0 else choose(options.values.toList())
        return options.keys.elementAtOrNull(index)?.toString()
    }
}

// Keep the cover's source routing, without storing query parameters or media credentials.
internal fun onlineCoverValue(cover: CoverRef?): String? {
    if (cover == null || cover.sourceId.isBlank() || cover.sourceId.any(Char::isISOControl)) return null
    val url = try { SourceNetworkPolicy().url(cover.url) } catch (_: UnsafeSourceAddress) { return null }
    if (url.query != null || url.fragment != null || cover.url.length > 2048) return null
    return cover.sourceId + "\n" + cover.url
}

internal fun onlineTarget(key: String?, title: String, cover: String?): PlaybackTarget.Online? {
    val online = PlaybackMediaKey.parse(key ?: return null) as? PlaybackMediaKey.Online ?: return null
    val image = cover?.takeIf { '\n' in it }?.let {
        CoverRef(it.substringBefore('\n'), it.substringAfter('\n')).takeIf { ref -> onlineCoverValue(ref) == it }
    }
    return PlaybackTarget.Online(online, title, image)
}
