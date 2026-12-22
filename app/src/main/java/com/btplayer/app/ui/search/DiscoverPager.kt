package com.btplayer.app.ui.search

import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.domain.FeedPage
import com.btplayer.app.domain.SourceError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class DiscoverPageState(
    val items: List<DiscoverFeedItem> = emptyList(),
    val actors: List<ActorCandidate> = emptyList(),
    val interpretedCode: String? = null,
    val errors: Map<String, SourceError> = emptyMap(),
    val loading: Boolean = false,
    val hasMore: Boolean = false,
    val interrupted: Boolean = false,
    val pageNumber: Int = 0,
    val newItemCount: Int = 0,
)

internal fun DiscoverPageState.canAutoPage() = hasMore && !loading && newItemCount > 0

/** Separates a completed page from the snapshots of the page currently being loaded. */
internal class DiscoverPager(
    private val scope: CoroutineScope,
    private val request: (Int) -> Flow<FeedPage>,
) {
    private val mutableState = MutableStateFlow(DiscoverPageState())
    val state = mutableState.asStateFlow()
    private var previous = DiscoverPageState()
    private var nextPage = 1
    private var job: Job? = null

    fun clear() {
        job?.cancel()
        job = null
        nextPage = 1
        previous = DiscoverPageState()
        mutableState.value = previous
    }

    fun refresh() {
        clear()
        load()
    }

    fun loadMore() {
        if (state.value.hasMore && !state.value.loading) load()
    }

    private fun load() {
        mutableState.value = previous.copy(loading = true, hasMore = false)
        job = scope.launch {
            val base = previous
            val page = nextPage
            try {
                request(page).takeWhile { snapshot ->
                    val items = (base.items + snapshot.items).distinctBy { it.sourceId to it.stableMediaId }
                        .sortedByDescending { it.exactCodeMatch }
                    val current = DiscoverPageState(
                        items = items,
                        actors = (base.actors + snapshot.actors).distinctBy { it.sourceId to it.actorKey },
                        interpretedCode = snapshot.interpretedCode ?: base.interpretedCode,
                        errors = base.errors + snapshot.errors,
                        loading = !snapshot.complete,
                        hasMore = snapshot.complete && snapshot.hasMore,
                        pageNumber = page,
                        newItemCount = items.size - base.items.size,
                    )
                    if (snapshot.complete) {
                        previous = current
                        nextPage = page + 1
                    }
                    mutableState.value = current
                    !snapshot.complete
                }.collect {}
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                mutableState.value = mutableState.value.copy(loading = false, interrupted = true)
            }
            if (mutableState.value.loading) {
                mutableState.value = mutableState.value.copy(loading = false, interrupted = true)
            }
        }
    }
}
