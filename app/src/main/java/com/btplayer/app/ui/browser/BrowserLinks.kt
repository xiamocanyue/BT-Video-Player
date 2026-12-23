package com.btplayer.app.ui.browser

import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.core.storage.HashNormalizer
import com.btplayer.app.ui.home.extractMagnetInputs
import okhttp3.HttpUrl
import java.net.URLEncoder

internal const val MAX_BROWSER_TEXT = 64 * 1024
internal const val MAX_BROWSER_LINKS = 50
internal const val PLACEHOLDER = "{keyword}"
private val policy = SourceNetworkPolicy()
private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val privateSuffixes = setOf("internal", "intranet", "lan", "local", "localhost", "home", "arpa", "onion")

internal enum class SiteCategory(val label: String) {
    GENERAL("综合磁力"),
    CODE("番号资料"),
    ANIME("动漫影视"),
    WEB("通用网页"),
}

internal data class SearchSiteTemplate(
    val name: String = "",
    val path: String = "https://",
    val external: Boolean = false,
    val category: SiteCategory = SiteCategory.GENERAL,
)

internal val DEFAULT_BROWSER_TEMPLATES: List<SearchSiteTemplate> = listOf(
    SearchSiteTemplate("Knaben 聚合", "https://knaben.org/search/{keyword}/0/1/seeders", false, SiteCategory.GENERAL),
    SearchSiteTemplate("BTDig", "https://btdig.com/search?q={keyword}", false, SiteCategory.GENERAL),
    SearchSiteTemplate("TorrentKitty", "https://www.torrentkitty.cam/search/{keyword}/", false, SiteCategory.GENERAL),
    SearchSiteTemplate("The Pirate Bay", "https://thepiratebay.org/search.php?q={keyword}", false, SiteCategory.GENERAL),
    SearchSiteTemplate("U3C3", "https://u3c3.com/?search2=eelja3lfe1a1&search={keyword}", false, SiteCategory.CODE),
    SearchSiteTemplate("Sukebei", "https://sukebei.nyaa.si/?f=0&c=0_0&q={keyword}", false, SiteCategory.CODE),
    SearchSiteTemplate("BT4G", "https://bt4gprx.com/search?q={keyword}", false, SiteCategory.GENERAL),
    SearchSiteTemplate("SolidTorrents", "https://solidtorrents.to/search?q={keyword}", false, SiteCategory.GENERAL),
    SearchSiteTemplate("Bitsearch", "https://bitsearch.to/search?q={keyword}", false, SiteCategory.GENERAL),
    SearchSiteTemplate("1337x", "https://1337x.to/search/{keyword}/1/", false, SiteCategory.GENERAL),
    SearchSiteTemplate("JavDB", "https://javdb.com/search?q={keyword}&f=all", false, SiteCategory.CODE),
    SearchSiteTemplate("JavBus", "https://www.javbus.com/search/{keyword}", false, SiteCategory.CODE),
    SearchSiteTemplate("OneJAV", "https://onejav.com/search/{keyword}", false, SiteCategory.CODE),
    SearchSiteTemplate("Nyaa", "https://nyaa.si/?f=0&c=0_0&q={keyword}", false, SiteCategory.ANIME),
    SearchSiteTemplate("动漫花园", "https://share.dmhy.org/topics/list?keyword={keyword}", false, SiteCategory.ANIME),
    SearchSiteTemplate("蜜柑计划", "https://mikanani.me/Home/Search?searchstr={keyword}", false, SiteCategory.ANIME),
    SearchSiteTemplate("Bing 网页", "https://www.bing.com/search?q={keyword}", false, SiteCategory.WEB),
)

internal class BrowserDestination(val initialUrl: HttpUrl?, val initialKeyword: String)

// Only normalize explicit user input. WebView navigation and templates still require HTTPS.
internal fun browserAddress(text: String): HttpUrl? {
    if (text.length !in 1..4096) return null
    if (text.startsWith("https://", true)) return browserUrl(text)
    if (text.startsWith("http://", true)) {
        val url = browserUrl("https://" + text.substring(7)) ?: return null
        return if (url.port == 80) url.newBuilder().port(443).build() else url
    }
    val host = text.takeWhile { it !in ":/?#" }
    if ('.' !in host || host.substringAfterLast('.').lowercase() in mediaSuffixes) return null
    return browserUrl("https://$text")
}

private val mediaSuffixes = setOf("mkv", "mp4", "avi", "mov", "webm", "srt", "ass", "torrent")

internal fun browserDestination(raw: String, site: SearchSiteTemplate? = null): BrowserDestination? {
    val text = raw.trim()
    browserAddress(text)?.let { return BrowserDestination(it, "") }
    if ("://" in text || text.startsWith("http:", true) || text.startsWith("https:", true)) return null
    val host = text.takeWhile { it !in ":/?#" }
    if ('.' in host && host.none(Char::isWhitespace) &&
        ('@' in host || host.substringAfterLast('.').lowercase() in privateSuffixes)
    ) return null
    val url = site?.let { browserTemplateOrOrigin(it.path, text) }
    return BrowserDestination(url, text)
}

internal fun isPublicDhtHost(host: String): Boolean = host == "bt4gprx.com" || host == "btdig.com"

internal fun browserTemplateOrOrigin(template: String, query: String): HttpUrl? {
    val trimmed = query.trim()
    if (trimmed.isNotEmpty()) return browserTemplate(template, trimmed)
    val example = browserTemplate(template, "example") ?: return null
    return example.newBuilder().encodedPath("/").query(null).fragment(null).build()
}

/** WebView and OkHttp accept different numeric IP forms. Only allow canonical HTTPS domain names. */
internal fun browserUrl(raw: String): HttpUrl? {
    if (raw.length !in 1..4096 || raw.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return null
    if (!raw.startsWith("https://", true)) return null
    val authority = raw.substring(8).takeWhile { it !in "/?#" }
    if (authority.isEmpty() || authority.any { it in "@%[]" }) return null
    val url = runCatching { policy.url(raw) }.getOrNull() ?: return null
    val labels = url.host.split('.')
    if (url.host.length > 253 || labels.size < 2 || labels.any { !domainLabel.matches(it) }) return null
    val suffix = labels.last()
    if (suffix.first() !in 'a'..'z' || suffix in privateSuffixes || suffix.length < 2) return null
    return url
}

// Both URLs have passed browserUrl. A tap authorizes its destination, not another site's redirect.
internal fun allowPageNavigation(from: HttpUrl?, target: HttpUrl, gesture: Boolean, redirect: Boolean): Boolean {
    if (gesture && !redirect) return true
    if (from == null) return false
    if (from.host == target.host) return true
    val site = from.topPrivateDomain() ?: return false
    return site == target.topPrivateDomain()
}

internal fun browserTemplate(template: String, query: String): HttpUrl? {
    if (template.length > 2048 || !template.startsWith("https://", true) ||
        template.indexOf(PLACEHOLDER) != template.lastIndexOf(PLACEHOLDER) || query.length !in 1..512) return null
    val split = template.indexOfAny(charArrayOf('/', '?'), startIndex = 8)
    if (split < 0 || template.indexOf(PLACEHOLDER) <= split || '#' in template) return null
    val value = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
    val example = browserUrl(template.replace(PLACEHOLDER, "example")) ?: return null
    val target = browserUrl(template.replace(PLACEHOLDER, value)) ?: return null
    if (target.host != example.host || target.port != example.port ||
        (value == "." || value == "..") && template.indexOf(PLACEHOLDER) < template.substringBefore('?').length
    ) return null
    return target
}

internal class BrowserLink(
    val link: String,
    val title: String,
    val isTorrent: Boolean = false,
    val sizeHint: String? = null,
)

private val genericLinkTitle = Regex(
    """(?:下载|种子|磁力|点击下载|磁力链接|种子文件|下载种子|种子下载|磁力下载|download|torrent|magnet|download torrent|magnet link)[\s↓]*""",
    RegexOption.IGNORE_CASE,
)
private val pageSize = Regex(
    """(?<![a-z0-9.,])(\d{1,6}(?:[.,]\d{1,3})?)\s*([kmgt]i?b)(?![a-z0-9]|\s*[/／])""",
    RegexOption.IGNORE_CASE,
)
private val unsafeLabel = Regex("""(?i)://|magnet:|[?&]\w+=|[\u202a-\u202e\u2066-\u2069]""")

private fun String.pageText(): String = trim().takeUnless(unsafeLabel::containsMatchIn)
    ?.filterNot { it.isISOControl() }.orEmpty()

private val magnetPath = Regex("""/magnet/([0-9a-f]{40})/?$""", RegexOption.IGNORE_CASE)
private val bareInfoHash = Regex("[0-9a-fA-F]{40}")
private val infoHashLabel = Regex("""(?:info[ _-]?hash|btih|种子哈希值?)\s*[:：=]?""", RegexOption.IGNORE_CASE)

private fun String.isHashField(): Boolean {
    if (infoHashLabel.matches(this)) return true
    if (!bareInfoHash.matches(takeLast(40))) return false
    val prefix = dropLast(40).trim()
    return prefix.isEmpty() || infoHashLabel.matches(prefix)
}

// Interpret web paths as magnets only in scan results. Tapping a detail link still opens its page.
internal fun sniffedBrowserLink(raw: String, label: String, context: String, allowBareHash: Boolean): BrowserLink? {
    if (bareInfoHash.matches(raw)) {
        val labelled = infoHashLabel.matches(label.trim())
        if (!labelled && (label.isNotBlank() || !allowBareHash)) return null
        return browserLink("magnet:?xt=urn:btih:$raw", context = context)
    }
    if (raw.startsWith("https://", true) && raw.contains("/magnet/", true)) {
        val url = browserUrl(raw) ?: return null
        val hash = magnetPath.find(url.encodedPath)?.groupValues?.get(1)
        if (hash != null) return browserLink("magnet:?xt=urn:btih:$hash", label, context)
    }
    return browserLink(raw, label, context)
}

private fun String.usefulTitle(): String? = take(120).trim().takeIf {
    it.length >= 2 && it.any(Char::isLetter) && !genericLinkTitle.matches(it) && !pageSize.matches(it) &&
        !it.isHashField()
}

internal fun browserLink(raw: String, label: String = "", context: String = ""): BrowserLink? {
    if (raw.length !in 1..4096 || raw.any { it.isISOControl() }) return null
    val labels = (label.take(120) + "\n" + context.take(240)).lineSequence()
        .map { it.pageText() }.filter { it.isNotBlank() }.toList()
    val title = labels.firstNotNullOfOrNull { it.usefulTitle() }.orEmpty()
    val size = labels.flatMap { pageSize.findAll(it).map { match -> match.value } }.distinct().singleOrNull()
    if (raw.startsWith("magnet:?", true)) {
        val magnet = runCatching { HashNormalizer.parseMagnet(raw) }.getOrNull() ?: return null
        val name = magnet.displayName?.take(120)?.pageText().orEmpty()
        // Browser pages can supply arbitrary trackers, web seeds and peer addresses. Only import hashes.
        return BrowserLink(magnet.shortMagnet, name.ifBlank { title.ifBlank { "磁力链接" } }, sizeHint = size)
    }
    val url = browserUrl(raw) ?: return null
    val file = url.pathSegments.last()
    if (!file.endsWith(".torrent", true)) return null
    return BrowserLink(url.toString(), title.ifBlank { file.take(120).pageText().ifBlank { "种子文件" } }, true, size)
}

internal fun sharedBrowserLinks(input: String): List<BrowserLink> {
    if (input.length > MAX_BROWSER_TEXT) return emptyList()
    if (input.startsWith("https://", true)) browserLink(input)?.let { return listOf(it) }
    return extractMagnetInputs(input).asSequence().mapNotNull { browserLink(it.uri, it.temporaryTitle.orEmpty()) }
        .distinctBy { it.link }.take(MAX_BROWSER_LINKS).toList()
}
