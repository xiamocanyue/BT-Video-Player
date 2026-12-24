package com.btplayer.app.engine.source

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceHttpResponse
import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.core.network.UnsafeSourceAddress
import com.btplayer.app.core.network.sameOrigin
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SubtitleCandidate
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

internal const val SUBTITLE_CAT = "subtitlecat"
private val origin = "https://www.subtitlecat.com/".toHttpUrl()
internal val subtitleCatPolicy = SourceNetworkPolicy(exactOrigin = origin)
private val languageTag = Regex("[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8}){0,2}")
private val folder = Regex("[0-9]{1,10}")

internal fun subtitleCatSearchUrl(keyword: String): HttpUrl =
    origin.newBuilder().addPathSegment("index.php").addQueryParameter("search", keyword).build()

// Only follow links from the results table and existing per-language downloads.
// Never infer a filename from a translation button or follow the page's <base> tag.
private fun HttpUrl.subtitlePath(extension: String): Boolean {
    if (!sameOrigin(this, origin) || username.isNotEmpty() || password.isNotEmpty() ||
        query != null || fragment != null || pathSegments.size != 3 || pathSegments[0] != "subs" ||
        !folder.matches(pathSegments[1])) return false
    val name = pathSegments[2]
    return name.length in 1..512 && name.endsWith(extension, ignoreCase = true) &&
        name.none { it.isISOControl() || it == '/' || it == '\\' }
}

internal fun subtitleCatFile(raw: String): HttpUrl =
    subtitleCatPolicy.url(raw).takeIf { it.subtitlePath(".srt") || it.subtitlePath(".zip") }
        ?: throw UnsafeSourceAddress()

internal fun isSubtitleCatPage(url: HttpUrl): Boolean = sameOrigin(url, origin) &&
    url.username.isEmpty() && url.password.isEmpty()

internal fun subtitleCatSelection(raw: String): SubtitleCandidate? {
    if (raw.length !in 1..4096) return null
    val url = try { subtitleCatFile(raw) } catch (_: UnsafeSourceAddress) { return null }
    val file = url.pathSegments.last()
    val title = file.substringBeforeLast('.').trim().takeIf { it.isNotEmpty() } ?: return null
    return SubtitleCandidate(SUBTITLE_CAT, url.toString(), title.take(200), format = file.substringAfterLast('.').lowercase())
}

// A page may advertise results even if no link survives validation. Use the raw href
// only for diagnostics. Never promote rejected links to requests or expose them in errors.
private fun Element.linkPath() = attr("href").substringBefore('?').substringBefore('#').trim()

private fun rejectedLinks(kind: String) =
    SourceResult.Failure(SourceError.RuleBroken("未返回可用的字幕${kind}链接"))

private fun details(page: SourceHttpResponse): SourceResult<List<Pair<HttpUrl, String>>> {
    val links = Jsoup.parse(page.decodeText()).select("table.sub-table td a[href]")
    val results = links.asSequence()
        .mapNotNull { link ->
            val title = link.text().trim().take(200).ifEmpty { return@mapNotNull null }
            val url = page.url.resolve(link.attr("href")) ?: return@mapNotNull null
            if (url.subtitlePath(".html")) url to title else null
        }.distinctBy { it.first }.take(2).toList()
    if (results.isEmpty()) {
        val advertised = links.any {
            val path = it.linkPath()
            (path.startsWith("subs/") || "/subs/" in path) && path.endsWith(".html", ignoreCase = true)
        }
        if (advertised) return rejectedLinks("详情")
    }
    return SourceResult.Success(results)
}

private fun files(page: SourceHttpResponse, title: String): SourceResult<List<SubtitleCandidate>> {
    val links = Jsoup.parse(page.decodeText()).select("a[id^=download_][href]")
    val results = links.mapNotNull { link ->
        val tag = link.id().removePrefix("download_").replace('_', '-')
        if (!languageTag.matches(tag)) return@mapNotNull null
        val url = page.url.resolve(link.attr("href")) ?: return@mapNotNull null
        if (!url.subtitlePath(".srt")) return@mapNotNull null
        SubtitleCandidate(SUBTITLE_CAT, url.toString(), title, tag, "srt")
    }
    // Translation buttons and placeholder links do not advertise an existing SRT.
    if (results.isEmpty() && links.any { it.linkPath().endsWith(".srt", ignoreCase = true) }) {
        return rejectedLinks("下载")
    }
    return SourceResult.Success(results)
}

private suspend fun NetworkStack.subtitleCatPage(url: HttpUrl) =
    get(SUBTITLE_CAT, url.toString(), subtitleCatPolicy, limitBytes = 1024 * 1024)

private val SourceHttpResponse.isChallenge: Boolean
    get() = headers["cf-mitigated"].equals("challenge", ignoreCase = true)

private fun SourceHttpResponse.pageFailure(): SourceResult.Failure? {
    val problem = when {
        isChallenge -> "网站需要验证，可点「浏览器搜 SubtitleCat」手动查找"
        status !in 200..299 -> "字幕源请求失败（HTTP $status）"
        truncated -> "字幕源返回的页面过大，搜索未完成"
        else -> return null
    }
    return SourceResult.Failure(SourceError.Blocked(problem))
}

internal suspend fun NetworkStack.searchSubtitleCat(keyword: String): SourceResult<List<SubtitleCandidate>> {
    val hits = mutableListOf<SubtitleCandidate>()
    val outcome = withTimeoutOrNull(6_000L) {
        val page = when (val result = subtitleCatPage(subtitleCatSearchUrl(keyword))) {
            is SourceResult.Success -> result.value
            is SourceResult.Failure -> return@withTimeoutOrNull result
        }
        page.pageFailure()?.let { return@withTimeoutOrNull it }
        val pages = when (val result = details(page)) {
            is SourceResult.Success -> result.value
            is SourceResult.Failure -> return@withTimeoutOrNull result
        }
        var missing: SourceResult.Failure? = null
        for ((url, title) in pages) {
            val detail = when (val result = subtitleCatPage(url)) {
                is SourceResult.Success -> result.value
                is SourceResult.Failure -> return@withTimeoutOrNull result
            }
            val failure = detail.pageFailure()
            when {
                failure == null -> when (val result = files(detail, title)) {
                    is SourceResult.Success -> hits.addAll(result.value)
                    is SourceResult.Failure -> missing = result
                }
                // A stale link is local to this result. Never continue past a site challenge.
                !detail.isChallenge && (detail.status == 404 || detail.status == 410) -> missing = failure
                else -> return@withTimeoutOrNull failure
            }
        }
        missing ?: SourceResult.Success(Unit)
    } ?: SourceResult.Failure(SourceError.Network)
    if (hits.isEmpty() && outcome is SourceResult.Failure) return outcome
    return SourceResult.Success(hits.distinctBy { it.candidateId }
        .sortedByDescending { it.languageCode?.startsWith("zh", true) == true })
}
