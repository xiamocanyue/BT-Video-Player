package com.btplayer.app.engine.source

import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.MediaRef
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.domain.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class DiscoverService(
    private val catalog: SourceCatalog,
    private val network: NetworkStack,
    private val mirrors: SourceMirrors,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : DiscoverApi {
    private val engine = RuleEngine(network)
    private val challenges = linkedMapOf<String, PendingList>()
    private val searchCache = linkedMapOf<SearchKey, CachedSearch>()

    override fun search(query: String, page: Int): Flow<FeedPage> = flow {
        val text = query.trim()
        if (text.isEmpty() || page < 1) {
            emit(FeedPage(emptyList()))
            return@flow
        }
        val code = normalizeWorkCode(text)
        if (code != null) {
            emit(FeedPage(emptyList(), interpretedCode = code))
            return@flow
        }
        val rules = catalog.availableRules().filter { it.capabilities().search }
        val key = SearchKey(text, page, rules.map { sha256Hex(RuleCodec.encode(it).encodeToByteArray()) })
        val cached = synchronized(searchCache) { searchCache[key] }
        if (cached != null && now() - cached.at in 0 until 120_000) {
            emit(cached.page)
            return@flow
        }
        if (rules.isEmpty()) {
            emit(FeedPage(emptyList()))
            return@flow
        }
        val items = mutableListOf<DiscoverFeedItem>()
        val errors = linkedMapOf<String, SourceError>()
        var hasMore = false
        forEachSource(rules, { rule -> queryList(rule, "search", mapOf("query" to text, "page" to page.toString())) }) { rule, result, last ->
            when (result) {
                is SourceResult.Success -> {
                    items += result.value.feed.items
                    hasMore = hasMore || result.value.feed.hasMore
                }
                is SourceResult.Failure -> errors[rule.sourceId] = result.error
            }
            val snapshot = FeedPage(mergeDiscoverItems(items), errors.toMap(), hasMore, last)
            if (last && errors.isEmpty()) synchronized(searchCache) {
                searchCache[key] = CachedSearch(now(), snapshot)
                while (searchCache.size > 64) searchCache.remove(searchCache.keys.first())
            }
            emit(snapshot)
        }
    }

    override fun actorWorks(sourceId: String, actorKey: String, page: Int): Flow<FeedPage> = flow {
        val rule = catalog.availableRules().find { it.sourceId == sourceId && it.capabilities().actorWorks }
        val result = rule?.let { queryList(it, "actorWorks", mapOf("actorKey" to actorKey, "page" to page.toString()), BrowserPurpose.ACTOR) }
        emit(when (result) {
            is SourceResult.Success -> result.value.feed.copy(items = mergeDiscoverItems(result.value.feed.items))
            is SourceResult.Failure -> FeedPage(emptyList(), errors = mapOf(sourceId to result.error))
            null -> FeedPage(emptyList())
        })
    }

    override suspend fun detail(sourceId: String, stableMediaId: String): DetailResult =
        DetailResult.Failed(SourceError.Blocked("作品资料服务尚未接入"))

    override fun magnetsFor(detail: MediaDetail): Flow<MagnetPage> = flowOf(MagnetPage(detail.magnets))

    override suspend fun continueWithBrowserHtml(request: BrowserRequest, html: String): SourceResult<BrowserContinuation> {
        val pending = synchronized(challenges) { challenges[request.requestId] }
            ?: return SourceResult.Failure(SourceError.Blocked("浏览器请求已过期"))
        if (pending.request != request || catalog.availableRules().none {
                it.sourceId == pending.rule.sourceId && it.revision == pending.rule.revision
            }) return SourceResult.Failure(SourceError.Blocked("源规则已变化"))
        val result = withContext(Dispatchers.Default) {
            engine.extractList(html, pending.rule, pending.endpoint, request.url.toHttpUrl())
        }
        return when (result) {
            is SourceResult.Success -> {
                synchronized(challenges) { challenges.remove(request.requestId) }
                if (request.purpose == BrowserPurpose.MAGNET) {
                    SourceResult.Success(BrowserContinuation.Magnets(MagnetPage(result.value.magnets)))
                } else SourceResult.Success(BrowserContinuation.Feed(result.value.feed))
            }
            is SourceResult.Failure -> result
        }
    }

    internal suspend fun queryList(
        rule: RuleV1,
        endpoint: String,
        values: Map<String, String>,
        purpose: BrowserPurpose = BrowserPurpose.FEED,
    ): SourceResult<RuleListExtraction> = withTimeoutOrNull(15_000) {
        try {
            mirrors.use(rule) { effective, origin ->
                if (RuleAccessMode.OKHTTP !in effective.access.html) {
                    return@use SourceResult.Failure(SourceError.Blocked("该端点未启用 HTTP 请求"))
                }
                val url = engine.endpointUrl(effective, endpoint, origin, values)
                when (val received = network.get(effective.sourceId, url.toString(),
                    effective.policy(sameSource = true), engine.headers(effective, url))) {
                    is SourceResult.Failure -> received
                    is SourceResult.Success -> {
                        val response = received.value
                        when {
                            response.isBrowserChallenge() -> challenge(effective, endpoint, response.url, purpose)
                            response.status !in 200..299 -> SourceResult.Failure(SourceError.Network)
                            response.truncated -> SourceResult.Failure(SourceError.RuleBroken("源响应超过大小上限，结果不完整"))
                            else -> withContext(Dispatchers.Default) {
                                engine.extractList(response.decodeText(), effective, endpoint, response.url)
                            }
                        }
                    }
                }
            }
        } catch (error: RuleInvalid) {
            SourceResult.Failure(SourceError.RuleBroken(error.message ?: "源规则无效"))
        } catch (_: IOException) {
            SourceResult.Failure(SourceError.Blocked("源请求不符合网络策略"))
        }
    } ?: SourceResult.Failure(SourceError.Network)

    private fun challenge(rule: RuleV1, endpoint: String, url: HttpUrl, purpose: BrowserPurpose): SourceResult.Failure {
        val request = BrowserRequest(rule.sourceId, UUID.randomUUID().toString(), url.toString(),
            engine.headers(rule, url)["User-Agent"], purpose)
        synchronized(challenges) {
            challenges[request.requestId] = PendingList(request, rule, endpoint)
            while (challenges.size > 32) challenges.remove(challenges.keys.first())
        }
        return SourceResult.Failure(SourceError.Challenge(request))
    }

    private data class SearchKey(val query: String, val page: Int, val rules: List<String>)
    private class CachedSearch(val at: Long, val page: FeedPage)
    private class PendingList(val request: BrowserRequest, val rule: RuleV1, val endpoint: String)
}

internal suspend fun <T> forEachSource(
    rules: List<RuleV1>,
    request: suspend (RuleV1) -> T,
    result: suspend (RuleV1, T, Boolean) -> Unit,
) = coroutineScope {
    val responses = Channel<Pair<RuleV1, T>>(Channel.BUFFERED)
    for (rule in rules) launch { responses.send(rule to request(rule)) }
    repeat(rules.size) { index ->
        val (rule, value) = responses.receive()
        result(rule, value, index == rules.lastIndex)
    }
}

internal fun mergeDiscoverItems(items: List<DiscoverFeedItem>): List<DiscoverFeedItem> {
    val merged = linkedMapOf<Any, DiscoverFeedItem>()
    for (item in items.distinctBy { it.sourceId to it.stableMediaId }) {
        val key = normalizeWorkCode(item.code.orEmpty()) ?: (item.sourceId to item.stableMediaId)
        val previous = merged[key]
        merged[key] = if (previous == null) item else previous.copy(
            alternateSources = (previous.alternateSources + MediaRef(item.sourceId, item.stableMediaId) +
                item.alternateSources).distinct(),
        )
    }
    return merged.values.toList()
}
