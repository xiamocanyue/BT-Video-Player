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

internal class SubtitleProblem(val reason: String) : IOException(reason)
private class SourceFailure(val failure: SourceResult.Failure) : IOException()

internal class SubtitleService(
    private val network: NetworkStack,
    rules: Flow<List<RuleV1>>,
    private val mirrors: SourceMirrors,
    helper: SubtitleCharsetHelper,
    private val btSubtitleWrites: Mutex,
    private val directory: suspend (PlaybackMediaKey) -> File,
) : SubtitleSearchApi {
    private val engine = RuleEngine(network)
    private val files = SubtitleDownloads(helper)
    private val downloading = Mutex()
    private val enabled = rules.map { list -> list.filter { RuleKind.SUBTITLE in it.kinds } }
    override val providers = enabled.map { active ->
        buildMap {
            put(XUNLEI, "迅雷字幕")
            put(SUBTITLE_CAT, "SubtitleCat")
            active.forEach { put(it.sourceId, it.name) }
        }
    }.distinctUntilChanged()

    override suspend fun search(query: SubtitleQuery) = attempt {
        val keyword = query.keyword.trim()
        if (keyword.length !in 1..160) throw SubtitleProblem("请输入 1 至 160 个字符的关键词")
        val startedMs = System.nanoTime() / 1_000_000L
        val results = when (query.sourceId) {
            XUNLEI -> searchXunlei(keyword, query.durationMs)
            SUBTITLE_CAT -> network.searchSubtitleCat(keyword).valueOrThrow()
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
        downloading.withLock { btSubtitleWrites.withLock { files.remove(directory(key), item) } }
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
                XUNLEI -> download(XUNLEI, xunleiFile(candidate.candidateId), xunleiFiles)
                SUBTITLE_CAT -> download(SUBTITLE_CAT, subtitleCatFile(candidate.candidateId), subtitleCatPolicy)
                else -> downloadRule(candidate)
            }
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startedMs
            DiagnosticLog.i("BtSubtitle", "Fetched subtitle source=${candidate.sourceId} status=${response.status} " +
                "bytes=${response.body.size} elapsedMs=$elapsedMs")
            // Do not delay task removal during network I/O or ZIP validation. Once validated,
            // recheck ownership and commit under the same lock as removal of the task directory.
            val pending = files.prepare(candidate, response.body, response.url.pathSegments.last())
            btSubtitleWrites.withLock { pending.save(directory(key)) }
        }
    }

    private suspend fun searchXunlei(keyword: String, durationMs: Long?): List<SubtitleCandidate> {
        val matches = mutableListOf<XunleiMatch>()
        var failure: SourceResult.Failure? = null
        val original = ambiguousSubtitleTitle(keyword)?.let { xunleiQuery(keyword) }
        for (url in listOfNotNull(original) + xunleiQueries(keyword)) {
            val result = attempt {
                val response = network.get(XUNLEI, url.toString(), SourceNetworkPolicy(exactOrigin = url)).checked()
                xunleiMatches(Json.parseToJsonElement(response.decodeText()).jsonObject)
            }
            when (result) {
                is SourceResult.Success -> {
                    matches.addAll(result.value)
                    if (url == original && matches.isNotEmpty()) break
                }
                is SourceResult.Failure -> {
                    failure = result
                    if (result.error is SourceError.RateLimited) break
                }
            }
        }
        if (matches.isEmpty() && failure != null) throw SourceFailure(failure)
        return rankXunleiMatches(matches, durationMs)
    }

    private suspend fun rule(id: String): RuleV1 =
        enabled.first().firstOrNull { it.sourceId == id } ?: throw SubtitleProblem("字幕源已停用")

    private suspend fun searchRule(id: String, keyword: String): List<SubtitleCandidate> {
        val values = mapOf("query" to keyword, "page" to "1")
        // Mirror preferences are keyed by the original rule, before adding a manual origin.
        return mirrors.use(rule(id)) { effective, origin ->
            val url = engine.endpointUrl(effective, "search", origin, values)
            when (val result = engine.requestList(network, effective, "search", url, values)) {
                is SourceResult.Failure -> result
                is SourceResult.Success -> {
                    val page = result.checked()
                    engine.extractList(page.decodeText(), effective, "search", page.url)
                }
            }
        }.valueOrThrow().subtitles
    }

    private suspend fun downloadRule(candidate: SubtitleCandidate): SourceHttpResponse {
        val rule = mirrors.effective(rule(candidate.sourceId))
        val policy = rule.policy(true)
        val url = policy.url(candidate.candidateId)
        if (rule.domains.candidates.none { sameOrigin(url, policy.url(it)) }) throw UnsafeSourceAddress()
        return download(rule.sourceId, url, policy.copy(exactOrigin = url), engine.headers(rule, url))
    }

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
