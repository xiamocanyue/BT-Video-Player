package com.btplayer.app.engine.source

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.ActorRef
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.MediaRef
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.domain.*
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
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
) : DiscoverApi, SourceMagnetRetryApi {
    private val engine = RuleEngine(network)
    private val challenges = linkedMapOf<String, PendingList>()
    private val searchCache = linkedMapOf<SearchKey, CachedSearch>()
    private val magnetCache = linkedMapOf<Pair<String, List<String>>, CachedMagnets>()
    private val profileCache = linkedMapOf<Pair<String, List<String>>, CachedProfile>()

    private suspend fun cacheSources(rules: List<RuleV1>): List<String> {
        if (rules.isEmpty()) return emptyList()
        val states = mirrors.states.first()
        return rules.map { rule ->
            sha256Hex(RuleCodec.encode(rule).encodeToByteArray()) + "@" + mirrors.current(rule, states)
        }
    }

    override fun search(query: String, page: Int): Flow<FeedPage> {
        val code = if (page >= 1) searchWorkCode(query.trim()) else null
        return if (code == null) searchRelated(query, page)
        else flowOf(FeedPage(emptyList(), interpretedCode = code))
    }

    override fun searchRelated(query: String, page: Int): Flow<FeedPage> = flow {
        val text = query.trim()
        if (text.isEmpty() || page < 1) {
            emit(FeedPage(emptyList()))
            return@flow
        }

        val rules = catalog.availableRules().filter { it.capabilities().let { cap -> cap.search || cap.actorSearch } }
        val key = SearchKey(text, page, cacheSources(rules))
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
        val actors = mutableListOf<ActorCandidate>()
        val errors = linkedMapOf<String, SourceError>()
        var hasMore = false
        val values = mapOf("query" to text, "page" to page.toString())
        forEachSource(rules, { rule -> searchSource(rule, values) }) { rule, results, last ->
            for (result in results) when (result) {
                is SourceResult.Success -> {
                    items += result.value.feed.items
                    actors += result.value.feed.actors
                    hasMore = hasMore || result.value.feed.hasMore
                }
                is SourceResult.Failure -> errors.putIfAbsent(rule.sourceId, result.error)
            }
            val snapshot = FeedPage(mergeDiscoverItems(items), errors.toMap(), hasMore, last, mergeActors(actors))
            if (last) {
                DiagnosticLog.i("BtSource", "Search done page=$page sources=${rules.size} " +
                    "items=${snapshot.items.size} actors=${snapshot.actors.size} errors=${errors.size}")
            }
            if (last && errors.isEmpty() && (items.isNotEmpty() || actors.isNotEmpty())) synchronized(searchCache) {
                searchCache[key] = CachedSearch(now(), snapshot)
                while (searchCache.size > 64) searchCache.remove(searchCache.keys.first())
            }
            emit(snapshot)
        }
    }

    private suspend fun searchSource(rule: RuleV1, values: Map<String, String>): List<SourceResult<RuleListExtraction>> =
        coroutineScope {
            val cap = rule.capabilities()
            val work = if (cap.search) async { queryList(rule, "search", values) } else null
            val actors = if (cap.actorSearch) async { queryList(rule, "actorSearch", values, BrowserPurpose.ACTOR) } else null
            listOfNotNull(work?.await(), actors?.await())
        }

    override fun actorWorks(sourceId: String, actorKey: String, page: Int): Flow<FeedPage> = flow {
        val rule = catalog.availableRules().find { it.sourceId == sourceId && it.capabilities().actorWorks }
        val result = rule?.let { queryList(it, "actorWorks", mapOf("actorKey" to actorKey, "page" to page.toString()), BrowserPurpose.ACTOR) }
        emit(worksPage(sourceId, result))
    }

    override fun collectionWorks(collection: WorkCollection, page: Int): Flow<FeedPage> = flow {
        val rule = catalog.availableRules().find {
            it.sourceId == collection.sourceId && "collectionWorks" in it.endpoints
        }
        val result = if (rule == null || page < 1 || !collectionKeyPattern.matches(collection.key)) null else
            queryList(rule, "collectionWorks", mapOf(
                "collectionKind" to collection.kind.path, "collectionKey" to collection.key, "page" to page.toString(),
            ))
        emit(worksPage(collection.sourceId, result))
    }

    private fun worksPage(sourceId: String, result: SourceResult<RuleListExtraction>?) = when (result) {
        is SourceResult.Success -> result.value.feed.copy(items = mergeDiscoverItems(result.value.feed.items))
        is SourceResult.Failure -> FeedPage(emptyList(), errors = mapOf(sourceId to result.error))
        null -> FeedPage(emptyList())
    }

    override suspend fun detail(sourceId: String, stableMediaId: String): DetailResult {
        val rule = catalog.availableRules().firstOrNull { it.sourceId == sourceId && it.capabilities().detail }
            ?: return DetailResult.NoResources("资料源已停用或没有详情规则")
        val code = if (rule.isProfileFallback) {
            normalizeWorkCode(stableMediaId) ?: return DetailResult.NoResources("需要完整番号")
        } else null
        return when (val result = fetchMediaDetail(rule, stableMediaId, code)) {
            is SourceResult.Success -> DetailResult.Success(result.value)
            is SourceResult.Failure -> DetailResult.Failed(result.error)
        }
    }

    override fun profileFor(code: String): Flow<ProfileResult> = flow {
        val query = normalizeWorkCode(code)
        val rules = if (query == null) emptyList() else catalog.availableRules().filter {
            it.isProfileFallback || it.capabilities().let { capabilities -> capabilities.search && capabilities.detail }
        }
        if (query == null || rules.isEmpty()) {
            emit(ProfileResult.Missing)
            return@flow
        }
        val key = query to cacheSources(rules)
        synchronized(profileCache) { profileCache[key] }?.takeIf { now() - it.at in 0 until 600_000 }?.let {
            emit(it.result)
            return@flow
        }
        var found: MediaDetail? = null
        val sources = linkedSetOf<String>()
        var failed = false
        val (fallbacks, primary) = rules.partition { it.isProfileFallback }

        suspend fun accept(rule: RuleV1, result: SourceResult<MediaDetail?>, endOfGroup: Boolean, moreFallbacks: Boolean) {
            val match = when (result) {
                is SourceResult.Success -> result.value
                is SourceResult.Failure -> { failed = true; null }
            }
            if (match != null) {
                sources += rule.sourceId
                found = found?.let { mergeWorkProfile(it, match) } ?: match
            }
            val last = endOfGroup && (!moreFallbacks || found?.hasFullProfile() == true)
            val snapshot = found?.let { ProfileResult.Found(it, sources.toSet(), last) }
                ?: if (last) ProfileResult.Missing else null
            if (snapshot != null && (match != null || last)) emit(snapshot)
            if (last && snapshot is ProfileResult.Found && !failed) synchronized(profileCache) {
                profileCache[key] = CachedProfile(now(), snapshot)
                while (profileCache.size > 64) profileCache.remove(profileCache.keys.first())
            }
        }

        forEachSource(primary, { rule ->
            withTimeoutOrNull(15_000) { exactWork(rule, query) } ?: SourceResult.Failure(SourceError.Network)
        }) { rule, result, last ->
            accept(rule, result, last, fallbacks.isNotEmpty())
        }
        for ((index, rule) in fallbacks.withIndex()) {
            if (found?.hasFullProfile() == true) break
            accept(rule, fetchMediaDetail(rule, query, query), endOfGroup = true, moreFallbacks = index < fallbacks.lastIndex)
        }
    }

    override fun magnetsFor(detail: MediaDetail): Flow<MagnetPage> =
        magnets(detail.code?.let(::normalizeWorkCode), detail.magnets, detail.sourceId)

    override fun magnetsForCode(code: String): Flow<MagnetPage> = magnets(normalizeWorkCode(code))

    override fun searchMagnets(
        query: String,
        cursors: Map<String, MagnetCursor>?,
        literal: Boolean,
    ): Flow<MagnetPage> =
        magnets(query.trim().takeIf { it.isNotEmpty() }, cursors = cursors, literal = literal)

    override suspend fun retryMagnets(detail: MediaDetail, sourceId: String): SourceResult<List<MagnetCandidate>> {
        val code = detail.code?.let(::normalizeWorkCode)
            ?: return SourceResult.Failure(SourceError.Blocked("当前作品没有可识别番号"))
        val source = catalog.availableSources().find { it.rule.sourceId == sourceId && it.hasMagnetLookup() }
            ?: return SourceResult.Failure(SourceError.Blocked("磁力源已停用"))
        return when (val result = magnetsFrom(source, code, code, MagnetCursor())) {
            is SourceResult.Failure -> result
            is SourceResult.Success -> SourceResult.Success(result.value.items)
        }
    }

    override suspend fun resolveMagnet(candidate: MagnetCandidate): SourceResult<MagnetCandidate> {
        if (candidate.uri.isNotBlank()) return SourceResult.Success(candidate)
        val source = candidate.sourceIds.singleOrNull()
        val rule = catalog.availableRules().find { it.sourceId == source && it.capabilities().magnetSearch }
            ?: return SourceResult.Failure(SourceError.Blocked("磁力源不可用，请重新搜索"))
        val result = withTimeoutOrNull(15_000) {
            try {
                engine.resolveMagnet(network, mirrors.effective(rule), candidate)
            } catch (error: RuleInvalid) {
                SourceResult.Failure(SourceError.RuleBroken(error.message ?: "磁力详情规则无效"))
            } catch (_: IOException) {
                SourceResult.Failure(SourceError.Network)
            }
        } ?: SourceResult.Failure(SourceError.Network)
        catalog.recordLookup(rule, (result as? SourceResult.Failure)?.error)
        return result
    }

    internal suspend fun exactWork(rule: RuleV1, code: String): SourceResult<MediaDetail?> =
        when (val page = queryList(rule, "search", mapOf("query" to code, "page" to "1"), BrowserPurpose.MAGNET)) {
            is SourceResult.Failure -> page
            is SourceResult.Success -> {
                val first = page.value.feed.items.firstOrNull { normalizeWorkCode(it.code.orEmpty()) == code }
                if (first == null) SourceResult.Success(null) else fetchMediaDetail(rule, first.stableMediaId, code)
            }
        }

    internal suspend fun fetchMediaDetail(rule: RuleV1, mediaId: String, code: String? = null): SourceResult<MediaDetail> =
        withTimeoutOrNull(15_000) {
            try {
                mirrors.use(rule) { effective, origin ->
                    val url = engine.endpointUrl(effective, "detail", origin, mapOf("mediaId" to mediaId))
                    when (val detail = engine.fetchDetail(effective, url, mediaId, code)) {
                        is SourceResult.Failure -> detail
                        is SourceResult.Success -> {
                            val extracted = detail.value.code?.let(::normalizeWorkCode)
                            if (code != null && effective.detail?.code != null && extracted != code) {
                                SourceResult.Failure(SourceError.RuleBroken("详情番号缺失或与搜索结果不一致"))
                            } else SourceResult.Success(detail.value.copy(
                                code = code ?: detail.value.code, magnets = sortSourceMagnets(detail.value.magnets),
                            ))
                        }
                    }
                }
            } catch (error: RuleInvalid) {
                SourceResult.Failure(SourceError.RuleBroken(error.message ?: "详情规则无效"))
            } catch (_: IOException) {
                SourceResult.Failure(SourceError.Blocked("详情地址不符合网络策略"))
            }
        } ?: SourceResult.Failure(SourceError.Network)

    private fun magnets(
        query: String?, initial: List<MagnetCandidate> = emptyList(), initialSource: String? = null,
        cursors: Map<String, MagnetCursor>? = null, literal: Boolean = false,
    ): Flow<MagnetPage> = flow {
        if (query == null) {
            emit(MagnetPage(mergeMagnetCandidates(initial)))
            return@flow
        }
        val code = if (literal) null else normalizeWorkCode(query)
        val rules = catalog.availableSources().filter { source ->
            val rule = source.rule
            // JavBus serves magnets separately. Opening its own media page still needs the lookup.
            (rule.sourceId != initialSource || source.javBusMagnets) &&
                (cursors == null || rule.sourceId in cursors) &&
                (rule.capabilities().magnetSearch || code != null && source.hasMagnetLookup())
        }
        val cacheQuery = if (literal) "literal:$query" else query
        val key = if (initialSource == null && cursors == null) cacheQuery to cacheSources(rules.map { it.rule }) else null
        val cached = key?.let { synchronized(magnetCache) { magnetCache[it] } }
        if (cached != null && now() - cached.at in 0 until 600_000) {
            emit(cached.page)
            return@flow
        }
        val original = if (initialSource == null || rules.any { it.rule.sourceId == initialSource }) 0 else 1
        val total = rules.size + original
        val matches = initial.toMutableList()
        val errors = linkedMapOf<String, SourceError>()
        val next = linkedMapOf<String, MagnetCursor>()
        val failed = linkedMapOf<String, MagnetCursor>()
        var completed = original
        emit(MagnetPage(mergeMagnetCandidates(matches), complete = rules.isEmpty(),
            completedSources = completed, totalSources = total))
        fun cursor(rule: RuleV1) = cursors?.get(rule.sourceId) ?: MagnetCursor()
        forEachSource(rules, { magnetsFrom(it, query, code, cursor(it.rule)) }) { source, result, last ->
            val rule = source.rule
            completed++
            when (result) {
                is SourceResult.Success -> {
                    matches += result.value.items
                    result.value.next?.let { next[rule.sourceId] = it }
                }
                is SourceResult.Failure -> {
                    errors[rule.sourceId] = result.error
                    failed[rule.sourceId] = cursor(rule)
                }
            }
            val snapshot = MagnetPage(mergeMagnetCandidates(matches), errors.toMap(), last, completed, total,
                next.toMap(), failed.toMap())
            if (last && errors.isEmpty() && key != null && snapshot.magnets.isNotEmpty()) synchronized(magnetCache) {
                magnetCache[key] = CachedMagnets(now(), snapshot)
                while (magnetCache.size > 64) magnetCache.remove(magnetCache.keys.first())
            }
            emit(snapshot)
        }
    }

    private class SourcePage(val items: List<MagnetCandidate>, val next: MagnetCursor? = null)

    private suspend fun magnetsFrom(
        source: ActiveSource, query: String, code: String?, cursor: MagnetCursor,
    ): SourceResult<SourcePage> {
        val rule = source.rule
        val result = withTimeoutOrNull(15_000) {
            if (source.javBusMagnets) {
                if (code == null || cursor != MagnetCursor()) {
                    return@withTimeoutOrNull SourceResult.Failure(SourceError.Blocked("仅支持完整番号的首屏查询"))
                }
                when (val response = engine.javBusMagnets(network, mirrors, rule, code)) {
                    is SourceResult.Failure -> response
                    is SourceResult.Success -> SourceResult.Success(SourcePage(response.value))
                }
            } else if (rule.capabilities().magnetSearch) {
                val variants = if (code == null) listOf(query) else workCodeQueries(code)
                if (cursor.page < 1 || cursor.variant !in variants.indices) {
                    return@withTimeoutOrNull SourceResult.Failure(SourceError.Blocked("分页参数无效"))
                }
                val indices = if (cursor.page == 1) variants.indices else cursor.variant..cursor.variant
                var more: MagnetCursor? = null
                for (index in indices) {
                    val params = mapOf("query" to variants[index], "page" to cursor.page.toString())
                    when (val page = queryList(rule, "search", params, BrowserPurpose.MAGNET)) {
                        is SourceResult.Failure -> return@withTimeoutOrNull page
                        is SourceResult.Success -> {
                            val matches = page.value.magnets.filter { code == null || it.matchesWorkCode(code) }
                            val next = if (page.value.feed.hasMore && cursor.page < Int.MAX_VALUE &&
                                rule.endpoints["search"]?.supportsPaging() == true)
                                MagnetCursor(cursor.page + 1, index) else null
                            if (matches.isNotEmpty()) return@withTimeoutOrNull SourceResult.Success(SourcePage(matches, next))
                            if (more == null) more = next
                        }
                    }
                }
                SourceResult.Success(SourcePage(emptyList(), more))
            } else {
                when (val result = exactWork(rule, requireNotNull(code))) {
                    is SourceResult.Failure -> result
                    is SourceResult.Success -> SourceResult.Success(SourcePage(result.value?.magnets.orEmpty().filter {
                        it.title == null || it.matchesWorkCode(code)
                    }))
                }
            }
        } ?: SourceResult.Failure(SourceError.Network)
        catalog.recordLookup(rule, (result as? SourceResult.Failure)?.error)
        return result
    }

    private fun ActiveSource.hasMagnetLookup() = javBusMagnets || rule.capabilities().let {
        it.magnetSearch || (it.search && it.detail && it.magnets)
    }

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
                when (val received = engine.requestList(network, effective, endpoint, url, values)) {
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
    private class CachedMagnets(val at: Long, val page: MagnetPage)
    private class CachedProfile(val at: Long, val result: ProfileResult)
    private class PendingList(val request: BrowserRequest, val rule: RuleV1, val endpoint: String)
}

internal suspend fun <S, T> forEachSource(
    rules: List<S>,
    request: suspend (S) -> T,
    result: suspend (S, T, Boolean) -> Unit,
) = coroutineScope {
    val responses = Channel<Pair<S, T>>(Channel.BUFFERED)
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

internal fun mergeActors(actors: List<ActorCandidate>): List<ActorCandidate> {
    val merged = linkedMapOf<String, ActorCandidate>()
    for (actor in actors.distinctBy { it.sourceId to it.actorKey }) {
        val key = Normalizer.normalize(actor.name, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        val first = merged[key]
        merged[key] = if (first == null) actor else first.copy(
            avatar = first.avatar ?: actor.avatar,
            alternateSources = (first.alternateSources + ActorRef(actor.sourceId, actor.actorKey) +
                actor.alternateSources).distinct(),
        )
    }
    return merged.values.toList()
}
