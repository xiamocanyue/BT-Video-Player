package com.btplayer.app.engine.source

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceHttpResponse
import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.core.network.UnsafeSourceAddress
import com.btplayer.app.core.network.sameOrigin
import com.btplayer.app.domain.*
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal const val WEBSITE = "subtitles.website"
internal const val OPEN_SUBTITLES = "opensubtitles"
private val website = "https://subtitles.website/strapi/api/".toHttpUrl()
private val openApi = "https://api.opensubtitles.com/api/v1/".toHttpUrl()
private val publicHeaders = Headers.headersOf("User-Agent", "BTPlayer v0.1.0", "Accept", "application/json")
// This provider closes idle HTTP/1.1 connections while the user chooses a result.
// Don't reuse the listing socket for a quota-consuming download request or replay that request.
private val websiteSearchHeaders = publicHeaders.newBuilder().add("Connection", "close").build()
private val documentId = Regex("[A-Za-z0-9_-]{1,128}")
internal class SubtitleProblem(val reason: String) : IOException(reason)
private class SourceFailure(val failure: SourceResult.Failure) : IOException()

internal class SubtitleService(
    private val network: NetworkStack,
    private val apiKey: Flow<String>,
    rules: Flow<List<RuleV1>>,
    private val mirrors: SourceMirrors?,
    helper: SubtitleCharsetHelper,
    private val btSubtitleWrites: Mutex,
    private val directory: suspend (PlaybackMediaKey) -> File,
) : SubtitleSearchApi {
    private val engine = RuleEngine(network)
    private val files = SubtitleDownloads(helper)
    private val downloading = Mutex()
    private val enabled = rules.map { list -> list.filter { RuleKind.SUBTITLE in it.kinds } }
    override val providers = combine(apiKey, enabled) { key, active ->
        buildMap {
            put(WEBSITE, "Subtitles.website")
            if (key.isNotBlank()) put(OPEN_SUBTITLES, "OpenSubtitles")
            active.forEach { put(it.sourceId, it.name) }
        }
    }.distinctUntilChanged()

    override suspend fun search(query: SubtitleQuery) = attempt {
        val keyword = query.keyword.trim()
        if (keyword.length !in 1..160) throw SubtitleProblem("请输入 1 至 160 个字符的关键词")
        val startedMs = System.nanoTime() / 1_000_000L
        val results = when (query.sourceId) {
            WEBSITE -> searchWebsite(keyword)
            OPEN_SUBTITLES -> searchOpenSubtitles(keyword)
            else -> searchRule(query.sourceId, keyword)
        }
        val filtered = results.distinctBy { it.candidateId }.filter {
            query.languageCodes.isEmpty() || it.languageCode in query.languageCodes
        }.take(500)
        val elapsedMs = (System.nanoTime() / 1_000_000L) - startedMs
        DiagnosticLog.i("BtSubtitle", "Search source=${query.sourceId} langFilter=${query.languageCodes.size} " +
            "raw=${results.size} filtered=${filtered.size} elapsedMs=$elapsedMs")
        filtered
    }

    override suspend fun downloaded(mediaKey: String) = withContext(Dispatchers.IO) {
        files.list(directory(requireNotNull(PlaybackMediaKey.parse(mediaKey))))
    }

    override suspend fun removeDownload(mediaKey: String, item: DownloadedSubtitle) = withContext(Dispatchers.IO) {
        val key = PlaybackMediaKey.parse(mediaKey) ?: return@withContext false
        downloading.withLock { files.remove(directory(key), item) }
    }

    override suspend fun fetch(candidate: SubtitleCandidate, mediaKey: String) = attempt {
        val key = PlaybackMediaKey.parse(mediaKey) ?: throw SubtitleProblem("无效的视频标识")
        downloading.withLock {
            files.reusable(directory(key), candidate)?.let {
                DiagnosticLog.i("BtSubtitle", "Reuse cached subtitle source=${candidate.sourceId} bytes=${it.length()}")
                return@withLock it
            }
            val startedMs = System.nanoTime() / 1_000_000L
            val response = when (candidate.sourceId) {
                WEBSITE -> downloadWebsite(candidate.candidateId)
                OPEN_SUBTITLES -> downloadOpenSubtitles(candidate.candidateId)
                else -> downloadRule(candidate)
            }
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startedMs
            DiagnosticLog.i("BtSubtitle", "Fetched subtitle source=${candidate.sourceId} status=${response.status} " +
                "bytes=${response.body.size} elapsedMs=$elapsedMs")
            // Do not delay task removal during network I/O or ZIP validation. Once validated,
            // recheck ownership and commit under the same lock as removal of the task directory.
            val pending = files.prepare(candidate, response.body, response.url.pathSegments.last())
            if (key is PlaybackMediaKey.Bt) {
                btSubtitleWrites.withLock { pending.save(directory(key)) }
            } else pending.save(directory(key))
        }
    }

    private suspend fun searchWebsite(keyword: String): List<SubtitleCandidate> {
        val url = website.newBuilder().addPathSegments("search/subtitles").addQueryParameter("title", keyword).build()
        val data = getJson(WEBSITE, url, websiteSearchHeaders).rows("data")
        val results = data.mapNotNull { row ->
            if (row !is JsonObject) return@mapNotNull null
            val id = row.string("id", allowNumber = true)?.takeIf(documentId::matches) ?: return@mapNotNull null
            val title = row.string("release") ?: row.string("film_title") ?: return@mapNotNull null
            SubtitleCandidate(WEBSITE, id, title.take(200), (row["language"] as? JsonObject)?.string("code"),
                row.string("format"), row.string("downloads", allowNumber = true)?.toLongOrNull())
        }
        if (data.isNotEmpty() && results.isEmpty()) throw SubtitleProblem("Subtitles.website 未返回有效的字幕列表")
        return results
    }

    private suspend fun downloadWebsite(id: String): SourceHttpResponse {
        require(documentId.matches(id))
        val url = website.newBuilder().addPathSegments("search/download").addPathSegment(id).build()
        val path = getJson(WEBSITE, url, publicHeaders).string("download_url")
            ?.takeIf { it.startsWith("/uploads/") } ?: throw SubtitleProblem("字幕下载地址无效")
        val file = website.resolve("/strapi" + path) ?: throw UnsafeSourceAddress()
        if (!sameOrigin(file, website) || !file.encodedPath.startsWith("/strapi/uploads/")) throw UnsafeSourceAddress()
        return download(WEBSITE, file, SourceNetworkPolicy(exactOrigin = website), Headers.headersOf("Connection", "close"))
    }

    private suspend fun openHeaders(): Headers {
        val key = apiKey.first().ifBlank { throw SubtitleProblem("请先在「设置 → 字幕管理」中配置 OpenSubtitles API Key") }
        return publicHeaders.newBuilder().add("Api-Key", key).build()
    }

    private suspend fun searchOpenSubtitles(keyword: String): List<SubtitleCandidate> {
        val url = openApi.newBuilder().addPathSegment("subtitles").addQueryParameter("query", keyword).build()
        val data = getJson(OPEN_SUBTITLES, url, openHeaders()).rows("data")
        return buildList {
            var emptyReleases = 0
            for (row in data) {
                val attributes = (row as? JsonObject)?.get("attributes") as? JsonObject ?: continue
                val files = attributes["files"] as? JsonArray ?: continue
                if (files.isEmpty()) emptyReleases++
                for (file in files) {
                    if (file !is JsonObject) continue
                    val id = file.string("file_id", allowNumber = true)?.toLongOrNull()?.takeIf { it > 0 } ?: continue
                    val title = file.string("file_name") ?: attributes.string("release") ?: continue
                    add(SubtitleCandidate(OPEN_SUBTITLES, id.toString(), title.take(200), attributes.string("language"),
                        "srt", attributes.string("download_count", allowNumber = true)?.toLongOrNull()))
                }
            }
            // Only an empty page or explicitly empty file lists mean there are no matches.
            if (isEmpty() && emptyReleases != data.size) throw SubtitleProblem("OpenSubtitles 未返回有效的字幕文件列表")
        }
    }

    private suspend fun downloadOpenSubtitles(id: String): SourceHttpResponse {
        val fileId = id.toLongOrNull()?.takeIf { it > 0 } ?: throw SubtitleProblem("字幕编号无效")
        val json = buildJsonObject { put("file_id", fileId); put("sub_format", "srt") }
        val result = network.post(OPEN_SUBTITLES, openApi.newBuilder().addPathSegment("download").build().toString(),
            SourceNetworkPolicy(exactOrigin = openApi), openHeaders(),
            json.toString().toRequestBody("application/json".toMediaType()))
        val link = result.checked().json().string("link") ?: throw SubtitleProblem("未收到下载链接")
        // Temporary CDN links never inherit API headers or the API session.
        val policy = SourceNetworkPolicy()
        return download(OPEN_SUBTITLES, policy.url(link), policy)
    }

    private suspend fun rule(id: String): RuleV1 {
        val rule = enabled.first().firstOrNull { it.sourceId == id } ?: throw SubtitleProblem("字幕源已停用")
        return mirrors?.effective(rule) ?: rule
    }

    private suspend fun searchRule(id: String, keyword: String): List<SubtitleCandidate> {
        val rule = rule(id)
        val origin = mirrors?.current(rule, mirrors.states.first()) ?: rule.domains.candidates.first()
        val values = mapOf("query" to keyword, "page" to "1")
        val url = engine.endpointUrl(rule, "search", rule.policy(true).url(origin), values)
        val result = engine.requestList(network, rule, "search", url, values).checked()
        return engine.extractList(result.decodeText(), rule, "search", result.url).valueOrThrow().subtitles
    }

    private suspend fun downloadRule(candidate: SubtitleCandidate): SourceHttpResponse {
        val rule = rule(candidate.sourceId)
        val policy = rule.policy(true)
        val url = policy.url(candidate.candidateId)
        if (rule.domains.candidates.none { sameOrigin(url, policy.url(it)) }) throw UnsafeSourceAddress()
        return download(rule.sourceId, url, policy.copy(exactOrigin = url), engine.headers(rule, url))
    }

    private suspend fun getJson(id: String, url: HttpUrl, headers: Headers) =
        network.get(id, url.toString(), SourceNetworkPolicy(exactOrigin = url), headers).checked().json()

    private suspend fun download(
        id: String, url: HttpUrl, policy: SourceNetworkPolicy, headers: Headers = Headers.headersOf(),
    ): SourceHttpResponse = network.get("subtitle-file:" + id, url.toString(), policy, headers,
        limitBytes = MAX_SUBTITLE_DOWNLOAD_BYTES).checked()

    private fun SourceResult<SourceHttpResponse>.checked(): SourceHttpResponse {
        val response = valueOrThrow()
        when {
            response.status == 406 -> throw SubtitleProblem("今日下载配额已用完，请稍后再试")
            response.status in listOf(401, 403) -> throw SubtitleProblem("字幕源拒绝访问，请检查授权或更换字幕源")
            response.status !in 200..299 -> throw SubtitleProblem("字幕源请求失败（HTTP " + response.status + "）")
            response.truncated -> throw SubtitleProblem("内容超过下载大小限制")
        }
        return response
    }

    private suspend fun <T> attempt(block: suspend () -> T): SourceResult<T> = withContext(Dispatchers.IO) {
        try {
            SourceResult.Success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: SourceFailure) {
            DiagnosticLog.w("BtSubtitle", "Subtitle request failed error=${e.failure.error.javaClass.simpleName}")
            e.failure
        } catch (e: SubtitleProblem) {
            DiagnosticLog.w("BtSubtitle", "Subtitle blocked reason=${e.reason}")
            SourceResult.Failure(SourceError.Blocked(e.reason))
        } catch (_: UnsafeSourceAddress) {
            DiagnosticLog.w("BtSubtitle", "Subtitle blocked reason=unsafe-address")
            SourceResult.Failure(SourceError.Blocked("字幕下载地址不符合网络策略"))
        } catch (e: IOException) {
            DiagnosticLog.w("BtSubtitle", "Subtitle io failure ${DiagnosticLog.errorSummary(e)}")
            SourceResult.Failure(SourceError.Blocked("字幕文件无效、过大或无法保存"))
        } catch (e: IllegalArgumentException) {
            DiagnosticLog.w("BtSubtitle", "Subtitle parse failure ${DiagnosticLog.errorSummary(e)}")
            SourceResult.Failure(SourceError.RuleBroken("字幕源返回了无法识别的数据"))
        }
    }
}

private fun <T> SourceResult<T>.valueOrThrow(): T = when (this) {
    is SourceResult.Success -> value
    is SourceResult.Failure -> throw SourceFailure(this)
}

private fun SourceHttpResponse.json() = Json.parseToJsonElement(decodeText()).jsonObject
// Providers send IDs and counts as numbers or strings. Never turn a JSON boolean into a title or an ID.
private fun JsonObject.string(key: String, allowNumber: Boolean = false): String? {
    val value = get(key) as? JsonPrimitive ?: return null
    if (value.isString) return value.content.trim().ifBlank { null }
    return value.content.takeIf { allowNumber && it.all { digit -> digit in '0'..'9' } }
}

private fun JsonObject.rows(key: String) = get(key) as? JsonArray
    ?: throw SubtitleProblem("字幕源返回了无法识别的数据")
