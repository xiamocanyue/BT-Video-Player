package com.btplayer.app.engine.source

import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.ResourceAvailability
import com.btplayer.app.core.model.SharePayload
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.SourceRuleSummary
import com.btplayer.app.core.model.StreamRef
import com.btplayer.app.domain.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update

/** In-memory fixtures for the Debug app and Compose previews. */
class FakeSourceServices : SourceCatalogApi, DiscoverApi, SubtitleSearchApi, SourceMagnetRetryApi {
    private val challengeRequest = BrowserRequest(SIGNED, "preview-challenge", "https://signed.example.invalid/verify")
    private val challenge = SourceError.Challenge(challengeRequest)
    private val broken = SourceError.RuleBroken("详情选择器已失效")
    private val signedTrust = SubscriptionTrust.Signed("示例发布者", "DEMO-FP-2026-12-10")
    private val builtIn = SourceSummary(
        rule = SourceRuleSummary(BUILTIN, true, SourceOriginKind.BUILTIN, "1.2", "1.1", 0),
        name = "内置示例",
        capabilities = SourceCapabilities(search = true, daily = true, ranks = RANKS,
            detail = true, magnets = true, onlineStreams = true, actorSearch = true, actorWorks = true),
        currentMirror = "https://catalog.example.invalid",
        health = SourceHealth.OK,
        provenance = SourceProvenance("MIT", "https://rules.example.invalid/demo", "demo-commit"),
    )
    private val signed = SourceSummary(
        rule = SourceRuleSummary(SIGNED, true, SourceOriginKind.SUBSCRIPTION, "2.0", "1.9", 0),
        name = "已签名示例",
        capabilities = SourceCapabilities(search = true, daily = true, ranks = RANKS, detail = true,
            onlineStreams = true, actorSearch = true, actorWorks = true),
        currentMirror = "https://signed.example.invalid",
        health = SourceHealth.CHALLENGE,
        lastError = challenge,
        provenance = SourceProvenance("Apache-2.0", "https://rules.example.invalid/signed", "demo-signed"),
        subscriptionTrust = signedTrust,
    )
    private val unsigned = SourceSummary(
        rule = SourceRuleSummary(UNSIGNED, true, SourceOriginKind.SUBSCRIPTION, "0.9", null, 0),
        name = "未签名搜索示例",
        capabilities = SourceCapabilities(search = true),
        health = SourceHealth.RULE_BROKEN,
        lastError = broken,
        subscriptionTrust = SubscriptionTrust.Unsigned,
    )
    private val catalog = MutableStateFlow(listOf(builtIn, signed, unsigned,
        magnetSource(MAGNET_SITE, "磁力站示例"), magnetSource(SLOW_SITE, "限流磁力站示例")))
    override val sources = catalog.asStateFlow()

    private fun magnetSource(id: String, name: String) = SourceSummary(
        SourceRuleSummary(id, true, SourceOriginKind.BUILTIN, "1.0", null, 0),
        name, SourceCapabilities(magnetSearch = true),
    )

    private val lin = ActorCandidate(BUILTIN, "lin-xiao", "林晓")
    private val otherLin = ActorCandidate(SIGNED, "lin-xiao-2", "林晓")
    private val chen = ActorCandidate(BUILTIN, "chen-yu", "陈雨")
    private val film = DiscoverFeedItem(BUILTIN, "film-001", "林晓的示例电影", "ABC-123",
        cover = CoverRef(BUILTIN, "https://catalog.example.invalid/posters/film-001.jpg"),
        alternateSources = listOf(SharePayload.SourceMedia(SIGNED, "signed-film-001")),
        availability = ResourceAvailability(3, true))
    private val series = DiscoverFeedItem(BUILTIN, "series-001", "示例连续剧",
        cover = CoverRef(BUILTIN, "https://catalog.example.invalid/posters/series-001.jpg"))
    private val emptyFilm = DiscoverFeedItem(BUILTIN, "no-resources", "暂无资源的示例",
        availability = ResourceAvailability(0, false))
    private val moreWorks = series.copy(stableMediaId = "series-extra", title = "更多示例")
    private val single = DiscoverFeedItem(BUILTIN, "single-torrent", "单种子示例", "ABC-456",
        availability = ResourceAvailability(magnetCount = 1),
        uniqueMagnet = sampleMagnet(5, BUILTIN, 7).uri)
    private val sourceUnavailable = DetailResult.NoResources("此作品没有磁力或在线流")

    internal fun previewFeed() = FeedPage(listOf(film.copy(exactCodeMatch = true), series, emptyFilm),
        actors = listOf(lin, otherLin), interpretedCode = film.code)

    internal fun previewMedia() = filmDetail(BUILTIN)

    private fun enabled(id: String) = catalog.value.any { it.rule.sourceId == id && it.rule.enabled }

    override fun feed(kind: FeedKind, page: Int) = when (page) {
        1 -> when (kind) {
            FeedKind.DAILY, FeedKind.RANK_DAY -> firstPage(listOf(film, series))
            FeedKind.RANK_WEEK, FeedKind.RANK_MONTH -> firstPage(listOf(series, film))
        }
        2 -> flowOf(FeedPage(listOf(moreWorks, single).filter { enabled(it.sourceId) }))
        else -> flowOf(FeedPage(emptyList()))
    }

    private fun firstPage(items: List<DiscoverFeedItem>) = flow {
        val available = items.filter { enabled(it.sourceId) }
        emit(FeedPage(available.take(1), complete = false))
        delay(350)
        emit(FeedPage(available, errors = mapOf(SIGNED to challenge).filterKeys(::enabled),
            hasMore = available.isNotEmpty()))
    }

    override fun search(query: String, page: Int) = flow {
        val exact = query.trim().replace("-", "").equals("ABC123", true)
        val actors = if (query.trim() == "林晓") listOf(lin, otherLin).filter { enabled(it.sourceId) } else emptyList()
        val choices = if (query.trim().equals("ABC-456", true)) listOf(single.copy(exactCodeMatch = true))
            else listOf(film.copy(exactCodeMatch = exact), series, emptyFilm)
        val items = choices.filter { enabled(it.sourceId) }
        val code = choices.firstOrNull { it.exactCodeMatch }?.code
        if (page == 1) {
            emit(FeedPage(items.take(1), complete = false, actors = actors, interpretedCode = code))
            delay(350)
            emit(FeedPage(items, mapOf(SIGNED to challenge, UNSIGNED to broken).filterKeys(::enabled),
                actors = actors, interpretedCode = code))
        } else emit(FeedPage(emptyList(), interpretedCode = code))
    }

    override fun actorWorks(sourceId: String, actorKey: String, page: Int) = flowOf(
        if (!enabled(sourceId) || listOf(lin, otherLin, chen).none {
                it.sourceId == sourceId && it.actorKey == actorKey
            }) FeedPage(emptyList())
        else when (page) {
            1 -> FeedPage(listOf(film, series).map { it.copy(sourceId = sourceId, alternateSources = emptyList()) },
                hasMore = true)
            2 -> FeedPage(listOf(moreWorks.copy(sourceId = sourceId)))
            else -> FeedPage(emptyList())
        }
    )

    override suspend fun detail(sourceId: String, stableMediaId: String): DetailResult = when {
        sourceId == UNSIGNED -> DetailResult.Failed(broken)
        sourceId == SIGNED && stableMediaId !in setOf(film.stableMediaId, series.stableMediaId, moreWorks.stableMediaId) ->
            DetailResult.Failed(SourceError.Challenge(challengeRequest.copy(purpose = BrowserPurpose.DETAIL)))
        sourceId == SIGNED -> when (val result = detail(BUILTIN, stableMediaId)) {
            is DetailResult.Success -> DetailResult.Success(result.media.copy(sourceId = SIGNED, actors = listOf(otherLin),
                actorNames = listOf(otherLin.name), magnets = result.media.magnets.map { it.copy(sourceIds = setOf(SIGNED)) }))
            else -> result
        }
        sourceId != BUILTIN -> sourceUnavailable
        stableMediaId == film.stableMediaId -> DetailResult.Success(filmDetail(sourceId))
        stableMediaId == single.stableMediaId -> DetailResult.Success(MediaDetail(
            sourceId, stableMediaId, single.title, single.code, magnets = listOf(sampleMagnet(5, sourceId, 7)),
        ))
        stableMediaId == series.stableMediaId || stableMediaId == moreWorks.stableMediaId -> DetailResult.Success(MediaDetail(
            sourceId, stableMediaId, if (stableMediaId == series.stableMediaId) series.title else moreWorks.title, coverRef = series.cover,
            streams = listOf(seriesLine("直连线路", "direct", false), seriesLine("浏览器线路", "browser", true)),
        ))
        else -> sourceUnavailable
    }

    private fun filmDetail(sourceId: String) = MediaDetail(
        sourceId, film.stableMediaId, film.title, film.code, film.cover, "2026-12-10",
        actorNames = listOf(lin.name, chen.name),
        magnets = listOf(sampleMagnet(1, sourceId, 18), sampleMagnet(2, sourceId, 6)),
        streams = listOf(StreamLine("主线路", listOf(
            StreamEpisode(film.stableMediaId, StreamCandidate("正片", StreamRef("film.001.main"))),
        ))),
        actors = listOf(lin, chen),
    )

    private fun sampleMagnet(index: Int, sourceId: String, seeders: Int): MagnetCandidate {
        val hash = index.toString().repeat(40)
        val date = "2026-12-0$index"
        return MagnetCandidate(
            "magnet:?xt=urn:btih:$hash&dn=ABC-123", index * 768L * 1024 * 1024,
            date, if (index == 1) listOf("中字", "高清") else listOf("高清"),
            hash, setOf(sourceId), seeders, "示例 · 版本 $index", epochDay = magnetEpochDay(date),
        )
    }

    override suspend fun retryMagnets(detail: MediaDetail, sourceId: String): SourceResult<List<MagnetCandidate>> {
        delay(600)
        return if (sourceId == SLOW_SITE && enabled(sourceId) && detail.code == "ABC-123")
            SourceResult.Success(listOf(sampleMagnet(4, sourceId, 9)))
        else SourceResult.Failure(SourceError.Blocked("此示例源无可重试的结果"))
    }

    override fun magnetsFor(detail: MediaDetail) = flow {
        val lookup = detail.code == "ABC-123"
        val addMagnets = lookup && enabled(MAGNET_SITE)
        val rateLimited = lookup && enabled(SLOW_SITE)
        val total = 1 + listOf(addMagnets, rateLimited).count { it }
        emit(MagnetPage(detail.magnets, complete = total == 1, completedSources = 1, totalSources = total))
        var combined = detail.magnets
        if (addMagnets) {
            delay(600)
            val duplicate = sampleMagnet(1, MAGNET_SITE, 27)
            combined = combined.map {
                if (it.infoHash == duplicate.infoHash) it.copy(sourceIds = it.sourceIds + duplicate.sourceIds,
                    seeders = maxOf(it.seeders ?: 0, duplicate.seeders ?: 0)) else it
            } + sampleMagnet(3, MAGNET_SITE, 11)
            emit(MagnetPage(combined, complete = !rateLimited, completedSources = 2, totalSources = total))
        }
        if (rateLimited) {
            delay(600)
            emit(MagnetPage(combined, mapOf(SLOW_SITE to SourceError.RateLimited(2_000)),
                completedSources = total, totalSources = total))
        }
    }

    private fun seriesLine(title: String, ref: String, sniff: Boolean) = StreamLine(title, (1..3).map { number ->
        StreamEpisode("series-001-ep-$number", StreamCandidate("第 ${number} 集",
            StreamRef("series.001.$ref.$number"), sniff), number = number)
    })

    override suspend fun continueWithBrowserHtml(request: BrowserRequest, html: String): SourceResult<BrowserContinuation> =
        SourceResult.Success(when (request.purpose) {
            BrowserPurpose.FEED, BrowserPurpose.ACTOR -> BrowserContinuation.Feed(FeedPage(listOf(film, series)))
            BrowserPurpose.DETAIL -> BrowserContinuation.Detail(detail(BUILTIN, film.stableMediaId))
            BrowserPurpose.MAGNET -> BrowserContinuation.Magnets(MagnetPage(listOf(sampleMagnet(3, MAGNET_SITE, 11))))
        })

    override suspend fun previewSubscription(url: String) = SourceResult.Success(preview(url, url.contains("unsigned")))
    override suspend fun confirmSubscription(preview: SubscriptionPreview): SourceResult<Unit> {
        preview.rules.forEach { rule ->
            updateSource(rule.sourceId) {
                if (it.rule.activeRevision == rule.revision) it else it.copy(rule = it.rule.copy(
                    activeRevision = rule.revision, previousRevision = it.rule.activeRevision,
                ), subscriptionTrust = preview.trust)
            }
        }
        return SourceResult.Success(Unit)
    }
    override suspend fun checkUpdates() = listOf(
        UpdateResult.NoUpdate(BUILTIN),
        UpdateResult.Failed(SIGNED, challenge),
        UpdateResult.ManualConfirmationRequired(UNSIGNED, preview("https://unsigned.example.invalid/index.json", true)),
    )

    private fun preview(url: String, unsigned: Boolean) = SubscriptionPreview(
        url, if (unsigned) SubscriptionTrust.Unsigned else signedTrust,
        listOf(if (unsigned) SubscriptionRule(UNSIGNED, "未签名搜索示例", "1.0")
            else SubscriptionRule(SIGNED, "已签名示例", "2.1")),
    )

    override suspend fun rollback(sourceId: String) = updateSource(sourceId) {
        val previous = it.rule.previousRevision ?: return@updateSource it
        it.copy(rule = it.rule.copy(activeRevision = previous, previousRevision = null))
    }

    override suspend fun setEnabled(sourceId: String, enabled: Boolean) =
        updateSource(sourceId) { it.copy(rule = it.rule.copy(enabled = enabled)) }

    override suspend fun overrideOrigin(sourceId: String, origin: String?) =
        updateSource(sourceId) { it.copy(currentMirror = origin) }

    private fun updateSource(sourceId: String, update: (SourceSummary) -> SourceSummary): SourceResult<Unit> {
        if (catalog.value.none { it.rule.sourceId == sourceId }) return SourceResult.Failure(SourceError.Blocked("找不到示例源"))
        catalog.update { sources -> sources.map { if (it.rule.sourceId == sourceId) update(it) else it } }
        return SourceResult.Success(Unit)
    }

    override suspend fun probeMirrors(sourceId: String) = SourceResult.Success(
        listOf(MirrorProbe("https://fast.example.invalid", MirrorProbeStatus.OK, 180),
            MirrorProbe("https://verify.example.invalid", MirrorProbeStatus.CHALLENGE, 410),
            MirrorProbe("https://wrong.example.invalid", MirrorProbeStatus.SIGNATURE_MISMATCH, 620),
            MirrorProbe("https://down.example.invalid", MirrorProbeStatus.ERROR))
    )

    override suspend fun search(query: SubtitleQuery) = SourceResult.Success(
        listOf(SubtitleCandidate(BUILTIN, "subtitle-1", "示例中文字幕", "zh", "srt", 32))
    )
    override suspend fun fetch(candidate: SubtitleCandidate, mediaKey: String) =
        SourceResult.Failure(SourceError.Blocked("示例字幕不可下载"))

    private companion object {
        const val BUILTIN = "demo/builtin"
        const val SIGNED = "demo/signed"
        const val UNSIGNED = "demo/unsigned"
        const val MAGNET_SITE = "demo/magnet"
        const val SLOW_SITE = "demo/limited"
        val RANKS = setOf(FeedKind.RANK_DAY, FeedKind.RANK_WEEK, FeedKind.RANK_MONTH)
    }
}
