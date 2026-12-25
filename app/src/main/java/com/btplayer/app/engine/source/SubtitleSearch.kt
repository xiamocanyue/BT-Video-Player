package com.btplayer.app.engine.source

import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.domain.SubtitleQuery
import com.btplayer.app.domain.SubtitleSearchApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class SubtitleSearchReport(
    val keyword: String,
    val sources: Map<String, String>,
    val candidates: List<SubtitleCandidate>,
    val failures: Map<String, SourceError>,
)

// Keep the source order and labels from the start of the search, even if settings change later.
internal suspend fun SubtitleSearchApi.searchAllSubtitles(
    query: String, sources: Map<String, String>, durationMs: Long? = null,
    onPartial: ((SubtitleSearchReport) -> Unit)? = null,
): SubtitleSearchReport = coroutineScope {
    val keyword = query.trim()
    require(keyword.length in 1..160)
    val permits = Semaphore(3)
    val pending = sources.keys.associateWith { id ->
        async {
            permits.withPermit {
                id to try {
                    search(SubtitleQuery(keyword, sourceId = id, durationMs = durationMs))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    SourceResult.Failure(SourceError.RuleBroken("字幕源搜索失败"))
                }
            }
        }
    }.toMutableMap()

    // Receive whichever source is ready first, but keep the original display order
    // and leave SubtitleCat after the primary sources. IDs are provider-local.
    val order = sources.keys.sortedBy { it == SUBTITLE_CAT }
    val completed = mutableMapOf<String, SourceResult<List<SubtitleCandidate>>>()
    fun snapshot(): SubtitleSearchReport {
        val failures = mutableMapOf<String, SourceError>()
        val candidates = buildList {
            for (id in order) when (val response = completed[id]) {
                is SourceResult.Success -> addAll(response.value)
                is SourceResult.Failure -> failures[id] = response.error
                null -> Unit
            }
        }
        // The optional supplement stays quiet when another source supplied usable subtitles.
        if (candidates.isNotEmpty()) failures.remove(SUBTITLE_CAT)
        return SubtitleSearchReport(keyword, sources, candidates, failures)
    }

    var hasResults = false
    while (pending.isNotEmpty()) {
        val response = if (hasResults && pending.keys.singleOrNull() == SUBTITLE_CAT) {
            // Preserve the grace period for the optional HTML supplement.
            val supplement = pending.getValue(SUBTITLE_CAT)
            val extra = withTimeoutOrNull(1_200L) { supplement.await() }
            if (extra == null) {
                supplement.cancel()
                break
            }
            extra
        } else select<Pair<String, SourceResult<List<SubtitleCandidate>>>> {
            for (source in pending.values) source.onAwait { it }
        }
        ensureActive()
        val (id, result) = response
        pending.remove(id)
        completed[id] = result
        if (result is SourceResult.Success && result.value.isNotEmpty()) hasResults = true
        // Do not report an empty search while a different source can still supply matches.
        if (hasResults && pending.isNotEmpty()) onPartial?.invoke(snapshot())
    }
    snapshot()
}
