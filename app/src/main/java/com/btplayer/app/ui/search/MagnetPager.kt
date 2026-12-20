package com.btplayer.app.ui.search

import android.os.SystemClock
import com.btplayer.app.domain.*
import com.btplayer.app.engine.source.mergeMagnetCandidates
import com.btplayer.app.ui.detail.canRetryMagnetSource
import com.btplayer.app.ui.detail.retryDeadline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class MagnetState(
    val page: MagnetPage = MagnetPage(emptyList()),
    val retryAt: Map<String, Long> = emptyMap(),
    val interrupted: Boolean = false,
    val literal: Boolean = false,
)

internal fun appendMagnetPage(base: MagnetPage, requested: Set<String>, update: MagnetPage) = MagnetPage(
    magnets = mergeMagnetCandidates(base.magnets + update.magnets),
    errors = (base.errors - requested) + update.errors,
    next = (base.next - requested) + update.next,
    failed = (base.failed - requested) + update.failed,
    complete = update.complete,
    completedSources = if (update.complete) maxOf(base.totalSources, update.totalSources) else update.completedSources,
    totalSources = if (update.complete) maxOf(base.totalSources, update.totalSources) else update.totalSources,
)

/** One page cursor per source. A failed retry leaves all other sources and pages untouched. */
internal class MagnetPager(private val scope: CoroutineScope, private val api: DiscoverApi) {
    private val mutableState = MutableStateFlow(MagnetState())
    val state = mutableState.asStateFlow()
    private var query: String? = null
    private var detail: MediaDetail? = null
    private var literal = false
    private var job: Job? = null
    private var generation = 0L
    private val resolved = mutableMapOf<Pair<String, String>, MagnetCandidate>()

    fun start(text: String?, media: MediaDetail? = null, literal: Boolean = false) {
        job?.cancel()
        generation++
        resolved.clear()
        detail = media
        query = text
        this.literal = literal
        mutableState.value = MagnetState(literal = literal)
        if (text != null || media != null) request(null)
    }

    fun refresh() = start(query, detail, literal)

    fun more() {
        val page = state.value.page
        if (page.complete && page.next.isNotEmpty()) request(page.next)
    }

    fun retry(id: String) {
        val old = state.value
        val cursor = old.page.failed[id] ?: return
        if (old.page.complete && canRetryMagnetSource(SystemClock.elapsedRealtime(), old.retryAt[id], false)) {
            request(mapOf(id to cursor))
        }
    }

    private fun request(cursors: Map<String, MagnetCursor>?) {
        val base = state.value
        val requested = cursors?.keys.orEmpty()
        val text = query.orEmpty()
        val media = detail
        val literalMode = literal
        val run = generation
        mutableState.value = base.copy(page = base.page.copy(complete = false), interrupted = false, literal = literalMode)
        job = scope.launch {
            try {
                val pages = if (media != null && cursors == null) api.magnetsFor(media)
                    else api.searchMagnets(text, cursors, literalMode)
                pages.collect { update ->
                    if (run != generation) return@collect
                    val merged = appendMagnetPage(base.page, requested, update)
                    val deadlines = (base.retryAt - requested) +
                        update.errors.mapValues { retryDeadline(it.value, SystemClock.elapsedRealtime()) }
                    mutableState.value = MagnetState(merged.withResolved(), deadlines, literal = literalMode)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (generation == run) mutableState.value = base.copy(interrupted = true)
            }
        }
    }

    private fun MagnetCandidate.pendingKey() = detailUrl?.let { sourceIds.singleOrNull()?.let { id -> id to it } }

    private fun MagnetPage.withResolved(): MagnetPage {
        if (resolved.isEmpty()) return this
        return copy(magnets = mergeMagnetCandidates(magnets.map { resolved[it.pendingKey()] ?: it }))
    }

    /** Caller owns cancellation, so leaving the result screen cannot trigger a later action. */
    suspend fun resolve(candidate: MagnetCandidate): SourceResult<MagnetCandidate> {
        if (candidate.uri.isNotBlank()) return SourceResult.Success(candidate)
        val key = candidate.pendingKey() ?: return SourceResult.Failure(SourceError.Blocked("来源信息不完整"))
        resolved[key]?.let { return SourceResult.Success(it) }
        val run = generation
        val result = try {
            api.resolveMagnet(candidate)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            SourceResult.Failure(SourceError.Network)
        }
        currentCoroutineContext().ensureActive()
        if (run != generation) throw CancellationException("Search changed")
        if (result is SourceResult.Success) {
            resolved[key] = result.value
            val old = mutableState.value
            mutableState.value = old.copy(page = old.page.withResolved())
        }
        return result
    }
}
