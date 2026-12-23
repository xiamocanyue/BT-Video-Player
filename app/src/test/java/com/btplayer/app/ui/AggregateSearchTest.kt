package com.btplayer.app.ui

import com.btplayer.app.domain.*
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.source.mergeMagnetCandidates
import com.btplayer.app.engine.source.workCodeQueries
import com.btplayer.app.ui.search.*

class AggregateSearchTest {
    fun resultActionsKeepFullMagnetOnlyForDownload() {
        val actions = MagnetResultAction.entries
        assertEquals(listOf("下载", "分享", "复制磁力"), actions.map { it.label })
        val short = "magnet:?xt=urn:btih:" + "1".repeat(40)
        val full = "$short&dn=demo&tr=https%3A%2F%2Fexample.org%2Fprivate"
        assertEquals(full, MagnetResultAction.DOWNLOAD.payload(full))
        assertEquals(short, MagnetResultAction.SHARE.payload(full))
        assertEquals(short, MagnetResultAction.COPY.payload(full))
        for (action in actions) assertEquals(null, action.payload("magnet:?dn=demo"))
    }

    fun searchHeaderShowsOnlyRelevantSourceNotices() {
        for (showingSites in listOf(false, true)) {
            assertEquals(null, searchHeaderHint(loading = false, activeSources = 10, showingSites = showingSites))
            assertEquals("正在加载内置搜索源…", searchHeaderHint(true, 1, showingSites))
        }
        assertEquals(null, searchHeaderHint(true, 0, showingSites = false))
        assertEquals(null, searchHeaderHint(false, 0, showingSites = false))
        assertEquals("正在加载内置搜索源…", searchHeaderHint(true, 0, showingSites = true))
        assertEquals("未启用聚合源，可直接搜索网站", searchHeaderHint(false, 0, showingSites = true))
    }

    fun pendingLinksRemainDistinctUntilResolvedAndFiltersPreserveUnknownCounts() {
        val a = MagnetCandidate("", sourceIds = setOf("one"), title = "ABC-123", detailUrl = "https://example.org/a")
        val b = a.copy(sourceIds = setOf("two"), seeders = 0, epochDay = 22, sizeBytes = 300)
        val c = b.copy(detailUrl = "https://example.org/c", seeders = 3, epochDay = 10, sizeBytes = 100)
        val rows = mergeMagnetCandidates(listOf(a, b, a, c))
        assertEquals(listOf(a, b, c), rows)
        assertEquals(listOf(c, b, a), orderedMagnets(rows, "ABC-123", MagnetOrder.SEEDERS, null, false))
        val older = b.copy(epochDay = 10)
        assertEquals(listOf(b, older), orderedMagnets(listOf(older, b), "ABC-123", MagnetOrder.RELEVANCE, null, false, today = 22))
        assertEquals(listOf(b, c), orderedMagnets(rows, "ABC-123", MagnetOrder.SIZE, "two", false))
        assertEquals(listOf(c), orderedMagnets(rows, "ABC-123", MagnetOrder.RELEVANCE, "two", true))
        assertEquals(4, workCodeQueries("ABC-123").size)
        assertEquals(1, a.copy(sourceIds = setOf("btplayer/knaben", "jackett/thepiratebay"),
            upstream = "The Pirate Bay").independentSources())
        check("FC2-123" in workCodeQueries("FC2-PPV-123"))
        check(workCodeQueries("1PONDO-123456_001").all { it.endsWith("001") })
        val numericTitle = MagnetCandidate("", sourceIds = setOf("one"), title = "Dune 2024 Part Two", detailUrl = "https://example.org/d")
        val otherTitle = MagnetCandidate("", sourceIds = setOf("one"), title = "Other Movie", detailUrl = "https://example.org/o")
        assertEquals(listOf(numericTitle, otherTitle),
            orderedMagnets(listOf(otherTitle, numericTitle), "Dune 2024", MagnetOrder.RELEVANCE, null, false, literal = true))
    }

    fun magnetEmptyStatesSeparateFilteredRowsFromFailedSearches() {
        assertEquals(listOf(MagnetOrder.RELEVANCE, MagnetOrder.SEEDERS, MagnetOrder.SIZE), MagnetOrder.entries)
        val failure = MagnetPage(emptyList(), errors = mapOf("A" to SourceError.Network), totalSources = 1)
        val state = MagnetState(page = failure)
        check(state.copy(page = failure.copy(complete = false)).emptyState(false) == null)
        assertEquals(MagnetEmptyState.FAILED, state.emptyState(false))
        assertEquals(MagnetEmptyState.DISABLED, MagnetState().emptyState(false))
        assertEquals(MagnetEmptyState.INTERRUPTED, MagnetState(interrupted = true).emptyState(false))
        assertEquals(MagnetEmptyState.NO_MATCH, state.copy(page = failure.copy(totalSources = 2)).emptyState(false))

        val row = MagnetCandidate("", sourceIds = setOf("B"), seeders = 0)
        val partial = state.copy(page = failure.copy(magnets = listOf(row), totalSources = 2))
        fun filtered(seeded: Boolean, source: String?) = partial.emptyState(
            orderedMagnets(partial.page.magnets, "test", MagnetOrder.SIZE, source, seeded).isNotEmpty(),
        )
        assertEquals(MagnetEmptyState.FILTERED, filtered(true, null))
        assertEquals(MagnetEmptyState.FILTERED, filtered(false, "A"))
        check(filtered(false, null) == null)
    }

    fun retriesPreserveUnrelatedPageCursors() {
        val a = MagnetCandidate("magnet:?xt=urn:btih:" + "a".repeat(40), sourceIds = setOf("A"))
        val base = MagnetPage(listOf(a), mapOf("B" to SourceError.Network), totalSources = 2,
            next = mapOf("A" to MagnetCursor(2, 1)), failed = mapOf("B" to MagnetCursor(3)))
        val retry = MagnetPage(listOf(a.copy(sourceIds = setOf("B"))), next = mapOf("B" to MagnetCursor(4)))
        val page = appendMagnetPage(base, setOf("B"), retry)
        check(page.errors.isEmpty() && page.failed.isEmpty())
        assertEquals(setOf("A", "B"), page.magnets.single().sourceIds)
        assertEquals(mapOf("A" to MagnetCursor(2, 1), "B" to MagnetCursor(4)), page.next)
        val last = appendMagnetPage(page, setOf("B"), MagnetPage(emptyList()))
        assertEquals(base.next, last.next)
        assertEquals(1, last.magnets.size)
    }
}
