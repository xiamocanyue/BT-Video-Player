package com.btplayer.app.engine.source

import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.core.network.UnsafeSourceAddress
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.domain.XUNLEI
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.math.abs

private val endpoint = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle".toHttpUrl()
internal val xunleiFiles = SourceNetworkPolicy(exactOrigin = "https://subtitle.v.geilijiasu.com/".toHttpUrl())
private val filePath = Regex("/[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{40}\\.(srt|ass|ssa|vtt|zip)", RegexOption.IGNORE_CASE)

internal fun xunleiQueries(keyword: String): List<HttpUrl> {
    val code = normalizeWorkCode(keyword)
    val names = if (code == null) listOf(keyword) else listOf(code, code.replace("-", "")).distinct()
    return names.map { endpoint.newBuilder().addQueryParameter("name", it).build() }
}

internal fun xunleiFile(raw: String): HttpUrl {
    val url = xunleiFiles.url(raw)
    if (url.query != null || url.fragment != null || !filePath.matches(url.encodedPath)) throw UnsafeSourceAddress()
    return url
}

internal class XunleiMatch(val candidate: SubtitleCandidate, val durationMs: Long?)

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }
    ?.content?.trim()?.takeIf { it.isNotEmpty() }

private val simplified = Regex("""(?<![a-z])(?:chs|zhs|zh[-_.]?(?:cn|hans))(?![a-z])|简|簡""")
private val traditional = Regex("""(?<![a-z])(?:cht|zht|zh[-_.]?(?:tw|hk|hant))(?![a-z])|繁""")
private val chinese = Regex("""(?<![a-z])(?:zh|chi|zho|chn)(?![a-z])|中文|中英|双语|雙語""")

private fun language(tags: List<String>, name: String): String? {
    val text = (tags + name).joinToString(" ").lowercase()
    return when {
        simplified.containsMatchIn(text) -> "zh-CN"
        traditional.containsMatchIn(text) -> "zh-TW"
        chinese.containsMatchIn(text) -> "zh"
        else -> when (val tag = tags.firstOrNull()?.lowercase()) {
            "英语", "英文", "英語" -> "en"
            "日语", "日文", "日語" -> "ja"
            "韩语", "韩文" -> "ko"
            else -> tag?.take(16)
        }
    }
}

internal fun xunleiMatches(json: JsonObject): List<XunleiMatch> {
    if ((json["code"] as? JsonPrimitive)?.intOrNull != 0) throw SubtitleProblem("迅雷字幕查询失败")
    val data = json["data"] as? JsonArray ?: throw SubtitleProblem("迅雷未返回有效的字幕列表")
    val matches = data.mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        val link = row["url"].text() ?: return@mapNotNull null
        val url = try { xunleiFile(link) } catch (_: UnsafeSourceAddress) { return@mapNotNull null }
        val title = (row["name"].text() ?: row["simple_name"].text())?.take(200) ?: return@mapNotNull null
        val tags = (row["languages"] as? JsonArray).orEmpty().mapNotNull { it.text() }
        val duration = (row["duration"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        val format = url.encodedPath.substringAfterLast('.').lowercase()
        XunleiMatch(SubtitleCandidate(XUNLEI, url.toString(), title, language(tags, title), format), duration)
    }
    if (data.isNotEmpty() && matches.isEmpty()) throw SubtitleProblem("迅雷未返回可用的字幕文件")
    return matches
}

internal fun rankXunleiMatches(items: List<XunleiMatch>, durationMs: Long?): List<SubtitleCandidate> =
    items.sortedWith(compareBy<XunleiMatch> { it.candidate.languageCode?.startsWith("zh") != true }
        .thenBy { match ->
            if (durationMs != null && durationMs > 0 && match.durationMs != null) abs(durationMs - match.durationMs)
            else Long.MAX_VALUE
        })
        .map { it.candidate }
        .distinctBy { it.candidateId.lowercase() }
