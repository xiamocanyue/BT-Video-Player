package com.btplayer.app.engine.source

import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceHttpResponse
import com.btplayer.app.domain.MagnetCandidate
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.jsoup.Jsoup

// A subscription may replace the builtin with the same ID. Never add requests to its rule.
internal fun usesJavBusMagnets(id: String, origin: SourceOriginKind) =
    origin == SourceOriginKind.BUILTIN && id == "btplayer/javbus"

private val groupId = Regex("""\bvar\s+gid\s*=\s*([0-9]{1,20})\s*;""")
private val category = Regex("""\bvar\s+uc\s*=\s*([01])\s*;""")
private val imagePath = Regex("""\bvar\s+img\s*=\s*['"](/pics/cover/[a-zA-Z0-9_-]{1,96}\.jpg)['"]\s*;""")

/** Only exact-code magnet searches perform these requests. Profile lookup remains independent. */
internal suspend fun RuleEngine.javBusMagnets(
    network: NetworkStack, mirrors: SourceMirrors, source: RuleV1, code: String,
): SourceResult<List<MagnetCandidate>> = withContext(Dispatchers.Default) {
    try {
        mirrors.use(source) { rule, origin ->
            if (!origin.isHttps || RuleAccessMode.OKHTTP !in rule.access.html || normalizeWorkCode(code) != code) {
                return@use SourceResult.Failure(SourceError.Blocked("需要 HTTPS 镜像和完整番号"))
            }
            val policy = rule.policy(sameSource = true).copy(exactOrigin = origin)
            val detail = origin.newBuilder().addPathSegment(code).build()
            suspend fun get(url: HttpUrl, referer: HttpUrl): SourceResult<SourceHttpResponse> {
                val headers = headers(rule, url).newBuilder().set("Referer", referer.toString()).build()
                val result = network.get(rule.sourceId, url.toString(), policy, headers)
                if (result is SourceResult.Failure) return result
                val response = (result as SourceResult.Success).value
                return when {
                    response.isBrowserChallenge() -> SourceResult.Failure(SourceError.Blocked("磁力页需要网站验证"))
                    response.status == 404 && url == detail -> result
                    response.status !in 200..299 -> SourceResult.Failure(SourceError.Network)
                    response.truncated -> SourceResult.Failure(SourceError.RuleBroken("磁力页内容不完整"))
                    else -> result
                }
            }

            val page = when (val result = get(detail, origin)) {
                is SourceResult.Failure -> return@use result
                is SourceResult.Success -> result.value
            }
            if (page.status == 404) return@use SourceResult.Success(emptyList())
            val doc = Jsoup.parse(page.decodeText())
            val actual = doc.selectFirst(".info p span[style*=color]")?.text()
                ?: return@use SourceResult.Failure(SourceError.RuleBroken("详情页缺少番号"))
            if (normalizeWorkCode(actual) != code) return@use SourceResult.Success(emptyList())

            // Read only literal values. Neither executable script nor a remote URL controls the endpoint.
            val script = doc.select("script:not([src])").asSequence().map { it.data() }
                .firstOrNull { groupId.containsMatchIn(it) }
            fun parameter(pattern: Regex) = script?.let { pattern.find(it)?.groupValues?.get(1) }
                ?: throw RuleInvalid("详情页缺少磁力参数")
            val url = origin.newBuilder().addPathSegments("ajax/uncledatoolsbyajax.php")
                .addQueryParameter("gid", parameter(groupId))
                .addQueryParameter("lang", "zh")
                .addQueryParameter("img", parameter(imagePath))
                .addQueryParameter("uc", parameter(category))
                .addQueryParameter("floor", kotlin.random.Random.nextInt(1, 1001).toString())
                .build()
            when (val result = get(url, detail)) {
                is SourceResult.Failure -> result
                is SourceResult.Success -> SourceResult.Success(javBusRows(result.value.decodeText(), rule.sourceId, code))
            }
        }
    } catch (error: RuleInvalid) {
        SourceResult.Failure(SourceError.RuleBroken(error.message ?: "磁力参数无效"))
    } catch (_: IOException) {
        SourceResult.Failure(SourceError.Network)
    }
}

private fun javBusRows(fragment: String, sourceId: String, code: String): List<MagnetCandidate> {
    // The response contains bare rows. Without a table context the HTML parser drops the cells.
    val rows = Jsoup.parse("<table><tbody>$fragment</tbody></table>").select("table > tbody > tr")
    return rows.take(500).mapNotNull { row ->
        val cells = row.children()
        val link = cells.firstOrNull()?.selectFirst("a[href^=magnet:?]") ?: return@mapNotNull null
        val title = link.text()
        if (title.length !in 1..1024 || code !in extractWorkCodes(title)) return@mapNotNull null
        val uri = shortMagnet(link.attr("href")) ?: return@mapNotNull null
        val hash = magnetHash(uri) ?: return@mapNotNull null
        val date = cells.getOrNull(2)?.text()
        val day = magnetEpochDay(date) // The site uses 0000-00-00 for missing dates.
        MagnetCandidate(
            uri = uri, infoHash = hash, sourceIds = setOf(sourceId), title = title, code = code,
            sizeBytes = parseMagnetSize(cells.getOrNull(1)?.text()), date = date.takeIf { day != null }, epochDay = day,
        )
    }
}
