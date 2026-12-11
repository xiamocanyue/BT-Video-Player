package com.btplayer.app.engine.source

import com.btplayer.app.domain.BrowserRequest
import com.btplayer.app.domain.DetailResult
import com.btplayer.app.domain.DiscoverApi
import com.btplayer.app.domain.FeedKind
import com.btplayer.app.domain.FeedPage
import com.btplayer.app.domain.MagnetPage
import com.btplayer.app.domain.MediaDetail
import com.btplayer.app.domain.SourceCatalogApi
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SourceSummary
import com.btplayer.app.domain.SubscriptionPreview
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.domain.SubtitleQuery
import com.btplayer.app.domain.SubtitleSearchApi
import com.btplayer.app.domain.UpdateResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf

internal object NoOpSourceServices : SourceCatalogApi, DiscoverApi, SubtitleSearchApi {
    private val unavailable = SourceError.Blocked("规则引擎尚未接入")
    private val failure = SourceResult.Failure(unavailable)
    override val sources = MutableStateFlow(emptyList<SourceSummary>()).asStateFlow()

    override fun feed(kind: FeedKind, page: Int) = flowOf(FeedPage(emptyList()))
    override fun search(query: String, page: Int) = flowOf(FeedPage(emptyList()))
    override fun actorWorks(sourceId: String, actorKey: String, page: Int) = flowOf(FeedPage(emptyList()))
    override fun magnetsFor(detail: MediaDetail) = flowOf(MagnetPage(emptyList()))
    override suspend fun detail(sourceId: String, stableMediaId: String) = DetailResult.Failed(unavailable)
    override suspend fun continueWithBrowserHtml(request: BrowserRequest, html: String) = failure

    override suspend fun previewSubscription(url: String) = failure
    override suspend fun confirmSubscription(preview: SubscriptionPreview) = failure
    override suspend fun checkUpdates() = listOf(UpdateResult.Failed(null, unavailable))
    override suspend fun rollback(sourceId: String) = failure
    override suspend fun setEnabled(sourceId: String, enabled: Boolean) = failure
    override suspend fun probeMirrors(sourceId: String) = failure
    override suspend fun overrideOrigin(sourceId: String, origin: String?) = failure

    override suspend fun search(query: SubtitleQuery) = failure
    override suspend fun fetch(candidate: SubtitleCandidate, mediaKey: String) = failure
}
