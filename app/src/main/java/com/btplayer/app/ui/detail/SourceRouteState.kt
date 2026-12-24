package com.btplayer.app.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.MediaRef
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.*
import com.btplayer.app.engine.source.sortSourceMagnets
import com.btplayer.app.ui.search.DiscoverPager
import com.btplayer.app.ui.search.MagnetPager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One-shot navigation payloads. The destination ViewModel owns the data after taking it. */
internal class RouteHandoffs<T>(private val capacity: Int = 32) {
    private val pending = linkedMapOf<String, T>()

    fun put(key: String, value: T) {
        pending[key] = value
        if (pending.size > capacity) pending.remove(pending.keys.first())
    }

    fun take(key: String?): T? = pending.remove(key)
}

internal fun sortedMagnets(magnets: List<MagnetCandidate>): List<MagnetCandidate> =
    sortSourceMagnets(magnets)

internal fun retryDeadline(error: SourceError, now: Long): Long =
    now + ((error as? SourceError.RateLimited)?.retryAfterMs ?: 0L).coerceIn(0L, Long.MAX_VALUE - now)

internal fun canRetryMagnetSource(now: Long, deadline: Long?, inProgress: Boolean): Boolean =
    !inProgress && (deadline == null || now >= deadline)

internal fun mergeRetriedMagnets(
    current: List<MagnetCandidate>, incoming: List<MagnetCandidate>, source: String,
): List<MagnetCandidate> {
    val merged = current.toMutableList()
    for (candidate in incoming) {
        val key = shortMagnet(candidate.uri)
        val index = if (key == null) -1 else merged.indexOfFirst { shortMagnet(it.uri) == key }
        if (index == -1) merged += candidate.copy(sourceIds = candidate.sourceIds + source)
        else {
            val existing = merged[index]
            merged[index] = existing.copy(
                sourceIds = existing.sourceIds + candidate.sourceIds + source,
                seeders = listOfNotNull(existing.seeders, candidate.seeders).maxOrNull(),
            )
        }
    }
    return merged
}

internal data class SourceDetailState(
    val detail: DetailResult? = null,
    val code: String? = null,
    val rawQuery: String? = null,
)

internal class MediaLookup(val ref: MediaRef?, val code: String?, val rawQuery: String? = null)

internal class MediaRouteViewModel(
    private val lookup: MediaLookup?,
    private val api: DiscoverApi,
) : ViewModel() {
    val magnetPager = MagnetPager(viewModelScope, api)
    private val mutableState = MutableStateFlow(SourceDetailState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    init { load() }

    fun load() {
        if (job?.isActive == true) return
        val code = lookup?.code
        mutableState.value = SourceDetailState(code = code, rawQuery = lookup?.rawQuery)
        job = viewModelScope.launch {
            if (code != null) {
                loadNumberResult(code)
                return@launch
            }
            val ref = lookup?.ref
            val detail = if (ref == null) DetailResult.NoResources("作品入口已失效") else try {
                api.detail(ref.sourceId, ref.stableMediaId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                DetailResult.Failed(SourceError.Network)
            }
            mutableState.value = SourceDetailState(detail)
            if (detail !is DetailResult.Success) return@launch
            val media = detail.media
            magnetPager.start(media.code, media)
        }
    }

    private suspend fun loadNumberResult(code: String) {
        magnetPager.start(code)
        try {
            api.profileFor(code).collect { profile ->
                val detail = when (profile) {
                    is ProfileResult.Found -> DetailResult.Success(profile.media)
                    ProfileResult.Missing -> DetailResult.NoResources("未找到资料")
                }
                mutableState.value = mutableState.value.copy(detail = detail)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            mutableState.value = mutableState.value.copy(detail = DetailResult.NoResources("未找到资料"))
        }
    }
}

internal sealed class WorksLookup(val name: String, val sourceId: String, val alternateCount: Int = 0) {
    class Actor(val actor: ActorCandidate) : WorksLookup(actor.name, actor.sourceId, actor.alternateSources.size)
    class Collection(val link: WorkCollection) : WorksLookup(link.name, link.sourceId)

    fun page(api: DiscoverApi, page: Int) = when (this) {
        is Actor -> api.actorWorks(actor.sourceId, actor.actorKey, page)
        is Collection -> api.collectionWorks(link, page)
    }
}

internal class WorksRouteViewModel(val lookup: WorksLookup?, api: DiscoverApi) : ViewModel() {
    val pager = lookup?.let { selected ->
        DiscoverPager(viewModelScope) { page -> selected.page(api, page) }.also { it.refresh() }
    }
}


internal fun numberResultShareText(code: String?, title: String?, uri: String): String? =
    shortMagnet(uri)?.let { listOfNotNull(code, title?.takeIf { name -> name.isNotBlank() }, it).distinct().joinToString("\n") }
