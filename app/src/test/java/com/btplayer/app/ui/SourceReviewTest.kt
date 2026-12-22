package com.btplayer.app.ui

import com.btplayer.app.data.settings.addRecentSourceSearch
import com.btplayer.app.ui.detail.numberResultShareText
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.ui.browser.DEFAULT_BROWSER_TEMPLATES
import com.btplayer.app.ui.browser.browserTemplate
import com.btplayer.app.ui.browser.isPublicDhtHost
import com.btplayer.app.ui.source.alternativeRuleOrigin
import com.btplayer.app.ui.source.sourceCategoryLabels
import com.btplayer.app.domain.*
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.source.*
import com.btplayer.app.ui.detail.*
import com.btplayer.app.ui.search.*
import java.nio.file.Files
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class SourceReviewTest {
    private val work = DiscoverFeedItem("tests/demo", "1", "示例")

    fun sourceActionsUseAvailableOriginsAndCategories() {
        val source = FakeSourceServices().sources.value.first()
        assertEquals(null, alternativeRuleOrigin(source))
        assertEquals(SourceOriginKind.SUBSCRIPTION, alternativeRuleOrigin(source.copy(
            availableRuleOrigins = setOf(SourceOriginKind.BUILTIN, SourceOriginKind.SUBSCRIPTION),
        )))
        assertEquals(listOf("资料站", "磁力站"), sourceCategoryLabels(SourceCapabilities(search = true, magnetSearch = true)))
        assertEquals(listOf("资料站"), sourceCategoryLabels(SourceCapabilities(actorWorks = true)))
        assertEquals(listOf("磁力站"), sourceCategoryLabels(SourceCapabilities(magnetSearch = true)))
    }

    fun builtinSearchLabelsFollowActiveRuleOrigin() {
        val rule = FakeSourceServices().sources.value.first().rule
        val capabilities = SourceCapabilities(magnetSearch = true)
        val groups = mapOf(
            "综合磁力" to listOf("btplayer/knaben", "jackett/1337x", "jackett/thepiratebay", "jackett/torrentkitty"),
            "番号" to listOf("jackett/sukebeinyaasi", "jackett/u3c3", "jackett/xxxclub"),
            "动漫" to listOf("jackett/dmhy", "jackett/mikan", "jackett/nyaasi"),
        )
        for ((label, ids) in groups) for (id in ids) {
            val builtin = rule.copy(sourceId = id, originKind = SourceOriginKind.BUILTIN)
            assertEquals(listOf(label), sourceCategoryLabels(capabilities, builtin))
            val subscription = builtin.copy(originKind = SourceOriginKind.SUBSCRIPTION)
            assertEquals(listOf("磁力站"), sourceCategoryLabels(capabilities, subscription))
            assertEquals(listOf("字幕源"), sourceCategoryLabels(SourceCapabilities(subtitleSearch = true), builtin))
        }
        assertEquals(listOf("磁力站"), sourceCategoryLabels(capabilities, rule.copy(sourceId = "other/demo")))
    }

    fun publicDhtLabelsOnlyMatchKnownDirectHosts() {
        val sites = DEFAULT_BROWSER_TEMPLATES.filter { site ->
            isPublicDhtHost(checkNotNull(browserTemplate(site.path, "test")).host)
        }
        assertEquals(setOf("BT4G", "BTDig"), sites.map { it.name }.toSet())
        check(!isPublicDhtHost("btdig.com.example.org"))
        check(!isPublicDhtHost("fakebt4gprx.com"))
    }

    fun magnetDatesParseStrictly() {
        val date = LocalDate.of(2026, 1, 5).toEpochDay()
        listOf("2026-1-5", "2026/01/05", "2026-01-05", "1/5/2026").forEach {
            assertEquals(date, magnetEpochDay(it))
        }
        listOf(null, "bad", "2026-2-29", "2026/1-05").forEach { assertEquals(null, magnetEpochDay(it)) }
    }

    fun magnetSortUsesSeedersThenEpochDayStably() {
        val empty = MagnetCandidate("example")
        val older = empty.copy(seeders = 5, epochDay = 10)
        val newer = older.copy(epochDay = 20)
        val same = newer.copy(title = "same date")
        val unknownDate = older.copy(epochDay = null)
        val zero = empty.copy(seeders = 0)
        assertEquals(listOf(newer, same, older, unknownDate, zero, empty),
            sortedMagnets(listOf(empty, older, zero, newer, same, unknownDate)))
    }

    fun debugProviderUsesOnlyExistingFlagFile() {
        val dir = Files.createTempDirectory("btplayer-flag")
        val flag = dir.resolve("fake_sources")
        try {
            val disabled = SourceServicesProvider.create(dir.toFile())
            check(disabled.discover === NoOpSourceServices)
            Files.createFile(flag)
            val enabled = SourceServicesProvider.create(dir.toFile())
            check(enabled.discover is FakeSourceServices && enabled.catalog === enabled.discover &&
                enabled.subtitles === enabled.discover)
            Files.delete(flag)
            Files.createDirectory(flag)
            check(SourceServicesProvider.create(dir.toFile()).discover === NoOpSourceServices)
        } finally {
            Files.deleteIfExists(flag)
            Files.deleteIfExists(dir)
        }
    }

    fun pagerMarksIncompleteFlowInterrupted() = runBlocking {
        val pager = DiscoverPager(this) { flowOf(FeedPage(listOf(work), complete = false)) }
        pager.refresh()
        yield()
        val state = pager.state.value
        check(state.interrupted && !state.loading && state.items == listOf(work))
    }

    fun pagerMarksUpstreamAndFactoryExceptionsInterrupted() = runBlocking {
        val flowFailure = DiscoverPager(this) { flow { error("upstream failure") } }
        val factoryFailure = DiscoverPager(this) { error("factory failure") }
        flowFailure.refresh()
        factoryFailure.refresh()
        yield()
        check(flowFailure.state.value.interrupted && factoryFailure.state.value.interrupted)
    }

    fun pagerKeepsPartialResultsAfterLinkageError() = runBlocking {
        val pager = DiscoverPager(this) {
            flow {
                emit(FeedPage(listOf(work), complete = false))
                throw NoClassDefFoundError("fixture")
            }
        }
        pager.refresh()
        yield()
        val state = pager.state.value
        check(!state.loading && state.interrupted && state.items == listOf(work))
    }

    fun pagerStopsAutomaticPagingOnEmptyOrDuplicatePage() = runBlocking {
        val calls = mutableListOf<Int>()
        val pager = DiscoverPager(this) { page ->
            calls += page
            when (page) {
                1, 3 -> flowOf(FeedPage(listOf(work), hasMore = true))
                2 -> flowOf(FeedPage(emptyList(), hasMore = true))
                else -> flowOf(FeedPage(listOf(work.copy(stableMediaId = "2")), hasMore = true))
            }
        }
        pager.refresh()
        yield()
        check(pager.state.value.canAutoPage())
        pager.loadMore()
        yield()
        check(pager.state.value.hasMore && !pager.state.value.canAutoPage())
        pager.loadMore()
        yield()
        check(pager.state.value.hasMore && !pager.state.value.canAutoPage())
        pager.loadMore()
        yield()
        assertEquals(listOf(1, 2, 3, 4), calls)
        check(pager.state.value.canAutoPage() && pager.state.value.items.size == 2)
    }

    fun pagerRefreshCancelsOldRequest() = runBlocking {
        var calls = 0
        val cancelled = CompletableDeferred<Unit>()
        val pager = DiscoverPager(this) {
            if (++calls == 1) flow {
                emit(FeedPage(listOf(work), complete = false))
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            } else flowOf(FeedPage(emptyList()))
        }
        pager.refresh()
        yield()
        pager.refresh()
        cancelled.await()
        yield()
        check(pager.state.value.items.isEmpty() && !pager.state.value.interrupted)
    }

    fun clearingSearchDropsPartialResultsAndStopsPagingUntilNextSearch() = runBlocking {
        val pages = mutableListOf<Int>()
        val cancelled = CompletableDeferred<Unit>()
        val pager = DiscoverPager(this) { page ->
            pages.add(page)
            if (page == 1) flowOf(FeedPage(listOf(work), hasMore = true))
            else flow {
                emit(FeedPage(listOf(work.copy(stableMediaId = "2")), complete = false))
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        pager.refresh()
        yield()
        pager.loadMore()
        yield()
        check(pager.state.value.loading && pager.state.value.items.size == 2)
        pager.clear()
        assertEquals(DiscoverPageState(), pager.state.value)
        cancelled.await()
        pager.loadMore()
        yield()
        assertEquals(listOf(1, 2), pages)
        assertEquals(DiscoverPageState(), pager.state.value)
        pager.refresh()
        yield()
        assertEquals(listOf(1, 2, 1), pages)
        assertEquals(listOf(work), pager.state.value.items)
    }

    fun numberResultSharesShortMagnetWithoutNeedingProfile() {
        val hash = "a".repeat(40)
        val link = "magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Ftracker.example%2Fprivate&dn=title"
        assertEquals("ABC-123\nmagnet:?xt=urn:btih:$hash", numberResultShareText("ABC-123", null, link))
    }

    fun recentSearchesKeepNewestAndDropDuplicates() {
        val original = listOf("old") + (1..30).map { "query $it" }
        val recent = addRecentSourceSearch(original, " OLD ")
        assertEquals("OLD", recent.first())
        assertEquals(20, recent.size)
        check("old" !in recent)
        assertEquals(original, addRecentSourceSearch(original, " "))
        assertEquals(original, addRecentSourceSearch(original, "magnet:?xt=urn:btih:hidden"))
    }

    fun routeHandoffsAreBoundedAndConsumedOnce() {
        val routes = RouteHandoffs<String>(2)
        routes.put("a", "first")
        routes.put("b", "second")
        routes.put("c", "third")
        assertEquals(null, routes.take("a"))
        assertEquals("second", routes.take("b"))
        assertEquals(null, routes.take("b"))
        assertEquals("third", routes.take("c"))
    }

    fun retryAfterExpiryIsSourceLocal() {
        val deadline = retryDeadline(SourceError.RateLimited(2500), 1000)
        assertEquals(3500L, deadline)
        check(!canRetryMagnetSource(3499, deadline, false))
        check(canRetryMagnetSource(3499, null, false))
        check(canRetryMagnetSource(3500, deadline, false))
        check(!canRetryMagnetSource(3501, deadline, true))
        assertEquals(Long.MAX_VALUE, retryDeadline(SourceError.RateLimited(Long.MAX_VALUE), 1000))
    }

    fun sourceRetryPreservesSuccessfulMagnets() {
        val a = MagnetCandidate("magnet:?xt=urn:btih:${"a".repeat(40)}", sourceIds = setOf("first"), seeders = 7)
        val b = MagnetCandidate("magnet:?xt=urn:btih:${"b".repeat(40)}", sourceIds = setOf("other"))
        val got = mergeRetriedMagnets(listOf(a, b), listOf(a.copy(sourceIds = emptySet(), seeders = 9)), "retry")
        assertEquals(listOf(a.copy(sourceIds = setOf("first", "retry"), seeders = 9), b), got)
    }
}
