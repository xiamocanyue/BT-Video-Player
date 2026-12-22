package com.btplayer.app.engine.source

import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.domain.SubtitleQuery
import com.btplayer.app.domain.SubtitleSearchApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    }
    val responses = pending.filterKeys { it != SUBTITLE_CAT }.values.awaitAll().toMutableList()
    pending[SUBTITLE_CAT]?.let { supplement ->
        // A slow HTML page must not hold up an already usable result for the whole site timeout.
        val ready = responses.any { (_, result) -> result is SourceResult.Success && result.value.isNotEmpty() }
        val extra = if (ready) withTimeoutOrNull(1_200L) { supplement.await() } else supplement.await()
        if (extra == null) supplement.cancel() else responses.add(extra)
    }
    val failures = mutableMapOf<String, SourceError>()
    val candidates = buildList {
        for ((id, response) in responses) when (response) {
            is SourceResult.Success -> addAll(response.value)
            is SourceResult.Failure -> failures[id] = response.error
        }
    }
    // Candidate IDs are provider-local. Keep matching IDs from different providers.
    SubtitleSearchReport(keyword, sources, candidates, failures)
}
