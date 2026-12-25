package com.btplayer.app.domain

import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.SourceRuleSummary
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

interface SourceCatalogApi {
    val sources: StateFlow<List<SourceSummary>>
    val builtinRuleLoadStatus: StateFlow<BuiltinRuleLoadStatus> get() = emptyBuiltinRuleLoadStatus
    suspend fun retryBuiltinRules(): SourceResult<Unit> =
        SourceResult.Failure(SourceError.Blocked("内置规则加载不可用"))
    suspend fun previewSubscription(url: String): SourceResult<SubscriptionPreview>
    suspend fun confirmSubscription(preview: SubscriptionPreview): SourceResult<Unit>
    suspend fun checkUpdates(): List<UpdateResult>
    suspend fun rollback(sourceId: String): SourceResult<Unit>
    suspend fun selectRuleOrigin(sourceId: String, origin: SourceOriginKind): SourceResult<Unit> =
        SourceResult.Failure(SourceError.Blocked("此规则来源不可切换"))
    suspend fun setEnabled(sourceId: String, enabled: Boolean): SourceResult<Unit>
    suspend fun probeMirrors(sourceId: String): SourceResult<List<MirrorProbe>>
    suspend fun overrideOrigin(sourceId: String, origin: String?): SourceResult<Unit>
}

data class BuiltinRuleRejection(val fileName: String, val reason: String)

data class BuiltinRuleLoadStatus(
    val loading: Boolean = false,
    val loadedFiles: List<String> = emptyList(),
    val rejectedFiles: List<BuiltinRuleRejection> = emptyList(),
    val initializationError: String? = null,
)

private val emptyBuiltinRuleLoadStatus: StateFlow<BuiltinRuleLoadStatus> = MutableStateFlow(BuiltinRuleLoadStatus())

interface DiscoverApi {
    /** Each emission is a cumulative snapshot of the requested page. The last is marked complete. */
    fun search(query: String, page: Int): Flow<FeedPage>
    /** A metadata link is a keyword even when its text resembles a work code. */
    fun searchRelated(query: String, page: Int): Flow<FeedPage> = search(query, page)
    fun actorWorks(sourceId: String, actorKey: String, page: Int): Flow<FeedPage>
    fun collectionWorks(collection: WorkCollection, page: Int): Flow<FeedPage> = flowOf(FeedPage(emptyList()))
    suspend fun detail(sourceId: String, stableMediaId: String): DetailResult
    fun profileFor(code: String): Flow<ProfileResult> = flowOf(ProfileResult.Missing)
    /** Emits the detail's magnets first, then cumulative snapshots through completion. */
    fun magnetsFor(detail: MediaDetail): Flow<MagnetPage>
    fun magnetsForCode(code: String): Flow<MagnetPage> = flowOf(MagnetPage(emptyList()))
    /** Null cursors start a new search. Otherwise request only the named sources and their own page/variant. */
    fun searchMagnets(
        query: String,
        cursors: Map<String, MagnetCursor>? = null,
        literal: Boolean = false,
    ): Flow<MagnetPage> = magnetsForCode(query)
    suspend fun resolveMagnet(candidate: MagnetCandidate): SourceResult<MagnetCandidate> =
        if (candidate.uri.isNotBlank()) SourceResult.Success(candidate)
        else SourceResult.Failure(SourceError.Blocked("无法解析磁力详情"))
    suspend fun continueWithBrowserHtml(request: BrowserRequest, html: String): SourceResult<BrowserContinuation>
}

interface SubtitleSearchApi {
    val providers: Flow<Map<String, String>> get() = flowOf(emptyMap())
    suspend fun search(query: SubtitleQuery): SourceResult<List<SubtitleCandidate>>
    suspend fun fetch(candidate: SubtitleCandidate, mediaKey: String): SourceResult<File>
    suspend fun downloaded(mediaKey: String): List<DownloadedSubtitle> = emptyList()
    suspend fun removeDownload(mediaKey: String, item: DownloadedSubtitle): Boolean = false
}

sealed interface SourceResult<out T> {
    data class Success<T>(val value: T) : SourceResult<T>
    data class Failure(val error: SourceError) : SourceResult<Nothing>
}

/** A retry requests only the given source and returns only its contribution. */
interface SourceMagnetRetryApi {
    suspend fun retryMagnets(detail: MediaDetail, sourceId: String): SourceResult<List<MagnetCandidate>>
}

data class FeedPage(
    val items: List<DiscoverFeedItem>,
    val errors: Map<String, SourceError> = emptyMap(),
    val hasMore: Boolean = false,
    val complete: Boolean = true,
    val actors: List<ActorCandidate> = emptyList(),
    val interpretedCode: String? = null,
)

data class MagnetCursor(val page: Int = 1, val variant: Int = 0)

data class MagnetPage(
    val magnets: List<MagnetCandidate>,
    val errors: Map<String, SourceError> = emptyMap(),
    val complete: Boolean = true,
    val completedSources: Int = 0,
    val totalSources: Int = 0,
    val next: Map<String, MagnetCursor> = emptyMap(),
    val failed: Map<String, MagnetCursor> = emptyMap(),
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
    val detail: Boolean = false,
    val magnets: Boolean = false,
    val actorSearch: Boolean = false,
    val actorWorks: Boolean = false,
    val magnetSearch: Boolean = false,
    val subtitleSearch: Boolean = false,
)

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
    val availableRuleOrigins: Set<SourceOriginKind> = setOf(rule.originKind),
    val mirrorDegraded: Boolean = false,
) {
    override fun toString(): String = "SourceSummary(origin=${rule.originKind}, health=$health)"
}

data class SubscriptionRule(val sourceId: String, val name: String, val revision: String)

data class SubscriptionPreview(
    val url: String,
    val trust: SubscriptionTrust,
    val rules: List<SubscriptionRule>,
    val confirmationId: String? = null,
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

sealed interface ProfileResult {
    data class Found(val media: MediaDetail, val sourceIds: Set<String>, val complete: Boolean) : ProfileResult
    data object Missing : ProfileResult
}

sealed interface DetailResult {
    data class Success(val media: MediaDetail) : DetailResult
    data class Failed(val error: SourceError) : DetailResult
    data class NoResources(val reason: String) : DetailResult {
        override fun toString(): String = "DetailResult.NoResources"
    }
}

enum class CollectionKind(val path: String) {
    STUDIO("studio"), LABEL("label"), SERIES("series"), GENRE("genre"),
}

data class WorkCollection(val sourceId: String, val kind: CollectionKind, val key: String, val name: String)

data class MediaDetail(
    val sourceId: String,
    val stableMediaId: String,
    val title: String,
    val code: String? = null,
    val coverRef: CoverRef? = null,
    val releaseDate: String? = null,
    val actorNames: List<String> = emptyList(),
    val magnets: List<MagnetCandidate> = emptyList(),
    val actors: List<ActorCandidate> = emptyList(),
    val studio: String? = null,
    val label: String? = null,
    val series: String? = null,
    val durationMinutes: Int? = null,
    val tags: List<String> = emptyList(),
    val sampleImages: List<CoverRef> = emptyList(),
    val collections: List<WorkCollection> = emptyList(),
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
    /** When uri is empty, resolve this source-bound URL only on a user action. */
    val detailUrl: String? = null,
    val lastSeenDay: Long? = null,
    /** Source named by an aggregator, separate from the rules that returned the item. */
    val upstream: String? = null,
) {
    override fun toString(): String = "MagnetCandidate(<redacted>)"
}

data class DownloadedSubtitle(val file: File, val sizeBytes: Long, val modifiedMs: Long) {
    val displayName: String get() = file.name.substringAfter('-')
    override fun toString() = "DownloadedSubtitle(<redacted>)"
}

internal const val XUNLEI = "xunlei"

data class SubtitleQuery(
    val keyword: String,
    val languageCodes: Set<String> = emptySet(),
    val sourceId: String = XUNLEI,
    val durationMs: Long? = null,
) {
    override fun toString() = "SubtitleQuery(<redacted>)"
}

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
