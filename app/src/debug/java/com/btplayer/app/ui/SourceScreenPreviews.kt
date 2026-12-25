package com.btplayer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import com.btplayer.app.domain.DetailResult
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import com.btplayer.app.ui.search.MagnetPager
import com.btplayer.app.engine.source.FakeSourceServices
import com.btplayer.app.ui.detail.MediaDetailScreen
import com.btplayer.app.ui.detail.WorksLookup
import com.btplayer.app.ui.search.WorksScreen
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
    val scope = rememberCoroutineScope()
    BtPlayerTheme {
        SearchRankScreen(
            page = DiscoverPageState(items = feed.items, actors = feed.actors),
            activeSourceCount = 3, submittedQuery = "林晓",
            sourceName = fake::nameForPreview, onSearchSubmit = {}, onRefresh = {},
            onLoadMore = {}, onOpenItem = {}, onOpenActor = {}, onOpenSources = {}, onSourceError = {},
            keywordMagnets = remember { MagnetPager(scope, fake) }, onDirectParse = {}, onShare = {},
            onBrowse = { _, _ -> }, onCopy = {}, magnetSearchAvailable = false, mediaSearchAvailable = true,
        )
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun MediaDetailPreview() {
    val fake = remember { FakeSourceServices() }
    val media = fake.previewMedia()
    val scope = rememberCoroutineScope()
    val pager = remember { MagnetPager(scope, fake) }
    LaunchedEffect(pager) { pager.start(media.code, media) }
    BtPlayerTheme {
        MediaDetailScreen(
            result = DetailResult.Success(media), onSearchRelated = {},
            magnetPager = pager, onBrowse = { _, _ -> },
            sourceName = fake::nameForPreview, onBack = {}, onOpenActor = {},
            onCopy = {}, onShare = {}, onParseMagnet = {}, onSourceError = {},
        )
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 840)
@Composable
private fun ActorWorksPreview() {
    val fake = remember { FakeSourceServices() }
    val feed = fake.previewFeed()
    BtPlayerTheme {
        WorksScreen(
            lookup = WorksLookup.Actor(feed.actors.first()), page = DiscoverPageState(items = feed.items),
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
