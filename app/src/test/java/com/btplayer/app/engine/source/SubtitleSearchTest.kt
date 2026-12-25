package com.btplayer.app.engine.source

import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.domain.SubtitleQuery
import com.btplayer.app.domain.SubtitleSearchApi
import com.btplayer.app.ui.player.emptySearchMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SubtitleSearchTest {
    private class Sources(
        val answer: suspend (String) -> SourceResult<List<SubtitleCandidate>>,
    ) : SubtitleSearchApi {
        override suspend fun search(query: SubtitleQuery) = answer(query.sourceId)
        override suspend fun fetch(candidate: SubtitleCandidate, mediaKey: String) = error("unexpected download")
    }

    private val providers = linkedMapOf("slow" to "慢源", "fast" to "快源")

    private fun match(id: String) = SourceResult.Success(listOf(SubtitleCandidate(id, "same", id)))

    fun earlySubtitleResultsKeepProviderOrderAndSnapshotIdentity() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val first = CompletableDeferred<SubtitleSearchReport>()
        val api = Sources { id ->
            if (id == "slow") release.await()
            match(id)
        }
        val search = async { api.searchAllSubtitles("  Demo  ", providers) { first.complete(it) } }
        val partial = withTimeout(3000) { first.await() }
        check(!search.isCompleted && partial.keyword == "Demo")
        check(partial.candidates.single().sourceId == "fast")
        release.complete(Unit)
        val complete = search.await()
        check(complete.candidates.map { it.sourceId } == listOf("slow", "fast"))
        check(partial.candidates.single().sourceId == "fast")
    }

    fun cancellingSubtitleSearchStopsWaitingSourcesAndKeepsMatches() = runBlocking {
        val stopped = CompletableDeferred<Unit>()
        val first = CompletableDeferred<SubtitleSearchReport>()
        val api = Sources { id ->
            if (id == "slow") try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
            match(id)
        }
        val search = async { api.searchAllSubtitles("Demo", providers) { first.complete(it) } }
        val partial = withTimeout(3000) { first.await() }
        search.cancelAndJoin()
        check(stopped.isCompleted && search.isCancelled)
        check(partial.failures.isEmpty() && partial.candidates.single().sourceId == "fast")
    }

    fun emptySubtitleResultsWaitForEverySourceAndKeepFailures() = runBlocking {
        val api = Sources { id ->
            if (id == "slow") SourceResult.Failure(SourceError.Network) else SourceResult.Success(emptyList())
        }
        val result = api.searchAllSubtitles("Demo", providers) { error("premature empty search") }
        check(result.candidates.isEmpty() && result.failures == mapOf("slow" to SourceError.Network))
        check(result.emptySearchMessage().contains("部分字幕源搜索失败"))
    }

    fun emptySearchMessageDistinguishesUnavailableSourcesFromNoMatches() = runBlocking {
        val keyword = "Sample Show 02"
        val empty = Sources { SourceResult.Success(emptyList()) }.searchAllSubtitles("  $keyword  ", providers)
        check(empty.emptySearchMessage().startsWith("搜索「$keyword」没有找到字幕"))
        val unavailable = Sources { SourceResult.Failure(SourceError.Network) }
            .searchAllSubtitles(keyword, providers)
        val message = unavailable.emptySearchMessage()
        check("搜索「$keyword」" in message && "所有字幕源搜索失败" in message && "没有找到字幕" !in message)
    }
}
