package com.btplayer.app.ui.detail

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.MediaRef
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.*
import com.btplayer.app.engine.source.sortSourceMagnets
import com.btplayer.app.ui.search.DiscoverPager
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
    val magnets: MagnetPage? = null,
    val retryAt: Map<String, Long> = emptyMap(),
    val retrying: Set<String> = emptySet(),
)

internal class MediaLookup(val ref: MediaRef?, val code: String?)

internal class MediaRouteViewModel(
    private val lookup: MediaLookup?,
    private val api: DiscoverApi,
) : ViewModel() {
    private val mutableState = MutableStateFlow(SourceDetailState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    init { load() }

    fun load() {
        if (job?.isActive == true) return
        mutableState.value = SourceDetailState()
        job = viewModelScope.launch {
            val code = lookup?.code
            val ref = lookup?.ref
            val detail = if (code != null) DetailResult.Success(MediaDetail("", "", code, code = code))
                else if (ref == null) DetailResult.NoResources("作品入口已失效") else try {
                api.detail(ref.sourceId, ref.stableMediaId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                DetailResult.Failed(SourceError.Network)
            }
            mutableState.value = SourceDetailState(detail)
            if (detail !is DetailResult.Success) return@launch
            val media = detail.media
            try {
                (if (code == null) api.magnetsFor(media) else api.magnetsForCode(code)).collect { page ->
                    val old = mutableState.value
                    val now = SystemClock.elapsedRealtime()
                    val deadlines = page.errors.mapValues { (id, error) ->
                        old.retryAt[id]?.takeIf { old.magnets?.errors?.get(id) == error }
                            ?: retryDeadline(error, now)
                    }
                    mutableState.value = old.copy(magnets = page, retryAt = deadlines)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                val old = mutableState.value
                val page = old.magnets ?: MagnetPage(media.magnets)
                mutableState.value = old.copy(magnets = page.copy(
                    errors = page.errors + (media.sourceId to SourceError.Network), complete = true,
                ))
            }
        }
    }

    fun retrySource(source: String) {
        val old = mutableState.value
        val media = (old.detail as? DetailResult.Success)?.media ?: return
        val page = old.magnets?.takeIf { it.complete } ?: return
        if (page.errors[source]?.action != SourceAction.RETRY_LATER ||
            !canRetryMagnetSource(SystemClock.elapsedRealtime(), old.retryAt[source], source in old.retrying)) return
        val retry = api as? SourceMagnetRetryApi ?: return
        mutableState.value = old.copy(retrying = old.retrying + source)
        viewModelScope.launch {
            val result = try {
                retry.retryMagnets(media, source)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                SourceResult.Failure(SourceError.Network)
            }
            val current = mutableState.value
            val magnetPage = current.magnets ?: return@launch
            mutableState.value = when (result) {
                is SourceResult.Success -> current.copy(
                    magnets = magnetPage.copy(
                        magnets = mergeRetriedMagnets(magnetPage.magnets, result.value, source),
                        errors = magnetPage.errors - source,
                    ),
                    retryAt = current.retryAt - source, retrying = current.retrying - source,
                )
                is SourceResult.Failure -> current.copy(
                    magnets = magnetPage.copy(errors = magnetPage.errors + (source to result.error)),
                    retryAt = current.retryAt + (source to retryDeadline(result.error, SystemClock.elapsedRealtime())),
                    retrying = current.retrying - source,
                )
            }
        }
    }
}

internal class ActorRouteViewModel(val actor: ActorCandidate?, api: DiscoverApi) : ViewModel() {
    val pager = actor?.let { selected ->
        DiscoverPager(viewModelScope) { page -> api.actorWorks(selected.sourceId, selected.actorKey, page) }
            .also { it.refresh() }
    }
}
