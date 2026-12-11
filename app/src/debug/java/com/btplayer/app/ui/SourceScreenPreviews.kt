package com.btplayer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import com.btplayer.app.domain.DetailResult
import com.btplayer.app.domain.MagnetPage
import com.btplayer.app.engine.source.FakeSourceServices
import com.btplayer.app.ui.detail.MediaDetailScreen
import com.btplayer.app.ui.search.ActorWorksScreen
import com.btplayer.app.ui.search.DiscoverFeedTab
import com.btplayer.app.ui.search.DiscoverPageState
import com.btplayer.app.ui.search.SearchRankScreen
import com.btplayer.app.ui.source.SourceLicensesScreen
import com.btplayer.app.ui.source.SourceManagementScreen
import com.btplayer.app.ui.theme.BtPlayerTheme

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun SearchRankPreview() {
    val fake = remember { FakeSourceServices() }
    val feed = fake.previewFeed()
    BtPlayerTheme {
        SearchRankScreen(
            page = DiscoverPageState(items = feed.items, actors = feed.actors),
            activeSourceCount = 3, selectedTab = DiscoverFeedTab.DAILY, submittedQuery = "林晓",
            sourceName = fake::nameForPreview, onSelectTab = {}, onSearchSubmit = {}, onRefresh = {},
            onLoadMore = {}, onOpenItem = {}, onOpenActor = {}, onOpenSources = {}, onSourceError = {},
        )
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun MediaDetailPreview() {
    val fake = remember { FakeSourceServices() }
    val media = fake.previewMedia()
    BtPlayerTheme {
        MediaDetailScreen(
            result = DetailResult.Success(media),
            magnetPage = MagnetPage(media.magnets, complete = false, completedSources = 1, totalSources = 3),
            sourceName = fake::nameForPreview, onBack = {}, onOpenActor = {}, onPlayOnline = {},
            onCopy = {}, onShare = {}, onParseMagnet = { _, _ -> }, onSourceError = {},
        )
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun ActorWorksPreview() {
    val fake = remember { FakeSourceServices() }
    val feed = fake.previewFeed()
    BtPlayerTheme {
        ActorWorksScreen(
            actor = feed.actors.first(), page = DiscoverPageState(items = feed.items),
            sourceName = fake::nameForPreview, onBack = {}, onRefresh = {}, onLoadMore = {},
            onOpenItem = {}, onSourceError = {},
        )
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun SourceManagementPreview() {
    val fake = remember { FakeSourceServices() }
    BtPlayerTheme { SourceManagementScreen(fake, onBack = {}, onOpenLicenses = {}, onMessage = {}) }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun SourceLicensesPreview() {
    val fake = remember { FakeSourceServices() }
    BtPlayerTheme { SourceLicensesScreen(fake.sources.value, onBack = {}) }
}

private fun FakeSourceServices.nameForPreview(id: String): String =
    sources.value.firstOrNull { it.rule.sourceId == id }?.name ?: id
