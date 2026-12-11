package com.btplayer.app.domain

import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.SourceRuleSummary
import com.btplayer.app.core.model.StreamRef
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface SourceCatalogApi {
    val sources: StateFlow<List<SourceSummary>>
    suspend fun previewSubscription(url: String): SourceResult<SubscriptionPreview>
    suspend fun confirmSubscription(preview: SubscriptionPreview): SourceResult<Unit>
    suspend fun checkUpdates(): List<UpdateResult>
    suspend fun rollback(sourceId: String): SourceResult<Unit>
    suspend fun setEnabled(sourceId: String, enabled: Boolean): SourceResult<Unit>
    suspend fun probeMirrors(sourceId: String): SourceResult<List<MirrorProbe>>
    suspend fun overrideOrigin(sourceId: String, origin: String?): SourceResult<Unit>
}

interface DiscoverApi {
    /** Each emission is a cumulative snapshot of the requested page. The last is marked complete. */
    fun feed(kind: FeedKind, page: Int): Flow<FeedPage>
    fun search(query: String, page: Int): Flow<FeedPage>
    fun actorWorks(sourceId: String, actorKey: String, page: Int): Flow<FeedPage>
    suspend fun detail(sourceId: String, stableMediaId: String): DetailResult
    /** Emits the detail's magnets first, then cumulative snapshots through completion. */
    fun magnetsFor(detail: MediaDetail): Flow<MagnetPage>
    suspend fun continueWithBrowserHtml(request: BrowserRequest, html: String): SourceResult<BrowserContinuation>
}

interface SubtitleSearchApi {
    suspend fun search(query: SubtitleQuery): SourceResult<List<SubtitleCandidate>>
    suspend fun fetch(candidate: SubtitleCandidate, mediaKey: String): SourceResult<File>
}

sealed interface SourceResult<out T> {
    data class Success<T>(val value: T) : SourceResult<T>
    data class Failure(val error: SourceError) : SourceResult<Nothing>
}

/** A retry requests only the given source and returns only its contribution. */
interface SourceMagnetRetryApi {
    suspend fun retryMagnets(detail: MediaDetail, sourceId: String): SourceResult<List<MagnetCandidate>>
}

enum class FeedKind { DAILY, RANK_DAY, RANK_WEEK, RANK_MONTH }

data class FeedPage(
    val items: List<DiscoverFeedItem>,
    val errors: Map<String, SourceError> = emptyMap(),
    val hasMore: Boolean = false,
    val complete: Boolean = true,
    val actors: List<ActorCandidate> = emptyList(),
    val interpretedCode: String? = null,
)

data class MagnetPage(
    val magnets: List<MagnetCandidate>,
    val errors: Map<String, SourceError> = emptyMap(),
    val complete: Boolean = true,
    val completedSources: Int = 0,
    val totalSources: Int = 0,
)

enum class SourceAction { RETRY_LATER, VERIFY_IN_BROWSER, MANAGE_SOURCE }

sealed interface SourceError {
    val action: SourceAction

    data object Network : SourceError {
        override val action = SourceAction.RETRY_LATER
    }
    data class Challenge(val request: BrowserRequest) : SourceError {
        override val action = SourceAction.VERIFY_IN_BROWSER
    }
    data class RuleBroken(val detail: String) : SourceError {
        override val action = SourceAction.MANAGE_SOURCE
        override fun toString(): String = "SourceError.RuleBroken"
    }
    data class RateLimited(val retryAfterMs: Long?) : SourceError {
        override val action = SourceAction.RETRY_LATER
    }
    data class Blocked(val reason: String) : SourceError {
        override val action = SourceAction.MANAGE_SOURCE
        override fun toString(): String = "SourceError.Blocked"
    }
}

enum class BrowserPurpose { FEED, DETAIL, ACTOR, MAGNET }

sealed interface BrowserContinuation {
    data class Feed(val page: FeedPage) : BrowserContinuation
    data class Detail(val result: DetailResult) : BrowserContinuation
    data class Magnets(val page: MagnetPage) : BrowserContinuation
}

data class BrowserRequest(
    val sourceId: String,
    val requestId: String,
    val url: String,
    val userAgent: String? = null,
    val purpose: BrowserPurpose = BrowserPurpose.FEED,
) {
    override fun toString(): String = "BrowserRequest(<redacted>)"
}

data class SourceCapabilities(
    val search: Boolean = false,
    val daily: Boolean = false,
    val ranks: Set<FeedKind> = emptySet(),
    val detail: Boolean = false,
    val magnets: Boolean = false,
    val onlineStreams: Boolean = false,
    val actorSearch: Boolean = false,
    val actorWorks: Boolean = false,
    val magnetSearch: Boolean = false,
) {
    fun supportsFeed(kind: FeedKind): Boolean = if (kind == FeedKind.DAILY) daily else kind in ranks
}

enum class SourceHealth { UNKNOWN, OK, CHALLENGE, RULE_BROKEN, ERROR }

data class SourceProvenance(val license: String, val repo: String, val commit: String) {
    override fun toString(): String = "SourceProvenance(<redacted>)"
}

sealed interface SubscriptionTrust {
    data class Signed(val publisher: String, val publicKeyFingerprint: String) : SubscriptionTrust {
        override fun toString(): String = "SubscriptionTrust.Signed"
    }
    data object Unsigned : SubscriptionTrust
}

data class SourceSummary(
    val rule: SourceRuleSummary,
    val name: String,
    val capabilities: SourceCapabilities,
    val currentMirror: String? = null,
    val health: SourceHealth = SourceHealth.UNKNOWN,
    val lastError: SourceError? = null,
    val provenance: SourceProvenance? = null,
    val subscriptionTrust: SubscriptionTrust? = null,
) {
    override fun toString(): String = "SourceSummary(origin=${rule.originKind}, health=$health)"
}

data class SubscriptionRule(val sourceId: String, val name: String, val revision: String)

data class SubscriptionPreview(
    val url: String,
    val trust: SubscriptionTrust,
    val rules: List<SubscriptionRule>,
) {
    override fun toString(): String = "SubscriptionPreview(rules=${rules.size})"
}

sealed interface UpdateResult {
    data class Updated(val sourceId: String, val previousRevision: String, val revision: String) : UpdateResult
    data class NoUpdate(val sourceId: String) : UpdateResult
    /** A null sourceId indicates a catalog-wide failure. */
    data class Failed(val sourceId: String?, val error: SourceError) : UpdateResult
    data class ManualConfirmationRequired(val sourceId: String, val preview: SubscriptionPreview) : UpdateResult
}

enum class MirrorProbeStatus { OK, CHALLENGE, SIGNATURE_MISMATCH, ERROR }

data class MirrorProbe(
    val origin: String,
    val status: MirrorProbeStatus,
    val firstByteMs: Long? = null,
) {
    override fun toString(): String = "MirrorProbe(status=$status, firstByteMs=$firstByteMs)"
}

sealed interface DetailResult {
    data class Success(val media: MediaDetail) : DetailResult
    data class Failed(val error: SourceError) : DetailResult
    data class NoResources(val reason: String) : DetailResult {
        override fun toString(): String = "DetailResult.NoResources"
    }
}

data class MediaDetail(
    val sourceId: String,
    val stableMediaId: String,
    val title: String,
    val code: String? = null,
    val coverRef: CoverRef? = null,
    val releaseDate: String? = null,
    val actorNames: List<String> = emptyList(),
    val magnets: List<MagnetCandidate> = emptyList(),
    val streams: List<StreamLine> = emptyList(),
    val actors: List<ActorCandidate> = emptyList(),
)

data class MagnetCandidate(
    val uri: String,
    val sizeBytes: Long? = null,
    val date: String? = null,
    val tags: List<String> = emptyList(),
    val infoHash: String? = null,
    val sourceIds: Set<String> = emptySet(),
    val seeders: Int? = null,
    val title: String? = null,
    val epochDay: Long? = null,
    val code: String? = null,
) {
    override fun toString(): String = "MagnetCandidate(<redacted>)"
}

data class StreamLine(val name: String, val episodes: List<StreamEpisode>)

data class StreamEpisode(
    val stableMediaId: String,
    val stream: StreamCandidate,
    val number: Int? = null,
    val title: String? = null,
)

data class StreamCandidate(
    val label: String,
    val ref: StreamRef,
    val needsBrowserSniff: Boolean = false,
) {
    override fun toString(): String = "StreamCandidate(needsBrowserSniff=$needsBrowserSniff)"
}

data class SubtitleQuery(val keyword: String, val languageCodes: Set<String> = emptySet())

data class SubtitleCandidate(
    val sourceId: String,
    val candidateId: String,
    val title: String,
    val languageCode: String? = null,
    val format: String? = null,
    val downloadCount: Long? = null,
) {
    override fun toString(): String = "SubtitleCandidate(<redacted>)"
}
