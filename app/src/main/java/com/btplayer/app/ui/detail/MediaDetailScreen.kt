package com.btplayer.app.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.domain.DetailResult
import com.btplayer.app.domain.MediaDetail
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.WorkCollection
import com.btplayer.app.ui.browser.SearchSiteTemplate
import com.btplayer.app.ui.components.*
import com.btplayer.app.ui.theme.LocalBtPalette
import com.btplayer.app.ui.search.MagnetPager
import com.btplayer.app.ui.search.MagnetResults

@Composable
internal fun MediaDetailScreen(
    result: DetailResult?,
    magnetPager: MagnetPager,
    sourceName: (String) -> String,
    onBack: () -> Unit,
    onOpenActor: (ActorCandidate) -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onParseMagnet: (String) -> Unit,
    onSourceError: (SourceError) -> Unit,
    onBrowse: (String, SearchSiteTemplate?) -> Unit,
    code: String? = null,
    rawQuery: String? = null,
    onSearchRelated: (String) -> Unit,
    onOpenCollection: (WorkCollection) -> Unit = {},
    onSearchLiteral: ((String) -> Unit)? = null,
    onlineConfiguration: Pair<String, String> = "" to "",
    saveOnlineSource: suspend (String, String) -> Unit = { _, _ -> },
    onPlayOnline: (PlaybackTarget.Online) -> Unit = {},
) {
    val media = (result as? DetailResult.Success)?.media
    val state by magnetPager.state.collectAsState()
    val candidates = state.page.magnets
    val sorted = remember(candidates) { sortedMagnets(candidates) }
    val shareText = remember(sorted, code, media) {
        sorted.firstNotNullOfOrNull { numberResultShareText(code ?: media?.code, media?.title, it.uri) }
    }
    Column(Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg).statusBarsPadding()) {
        SourcePageHeader(code?.let { "番号结果 · $it" } ?: "作品详情", onBack) {
            if (shareText != null) TextButton(onClick = { onShare(shareText) }) { Text("分享") }
        }
        if (code == null && media == null) {
            Column(Modifier.padding(16.dp)) {
                when (result) {
                    is DetailResult.Failed -> SourceErrorRow(null, result.error) { onSourceError(result.error) }
                    is DetailResult.NoResources -> Text(result.reason)
                    else -> Text("正在加载作品详情…")
                }
            }
            return@Column
        }
        val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        MagnetResults(magnetPager, code ?: media?.title.orEmpty(), sourceName, onCopy, onShare, onParseMagnet,
            onSourceError, onBrowse, PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 20.dp)) {
            if (code != null && onSearchLiteral != null) {
                val literalQuery = rawQuery?.takeIf { it.isNotBlank() } ?: code
                item {
                    TextButton(onClick = { onSearchLiteral(literalQuery) }) {
                        Text("按原文「$literalQuery」搜磁力")
                    }
                }
            }
            when (result) {
                null -> item {
                    if (code == null) Text("正在加载作品详情…") else BtSectionCard {
                        Text("正在加载资料…")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                is DetailResult.NoResources -> item {
                    BtSectionCard {
                        Text(result.reason)
                        if (code == null) TextButton(onClick = onBack) { Text("返回选择其他作品") }
                    }
                }
                is DetailResult.Failed -> item {
                    SourceErrorRow(null, result.error) { onSourceError(result.error) }
                }
                is DetailResult.Success -> item { MediaHeader(result.media, sourceName, onOpenActor, onSearchRelated, onOpenCollection) }
            }
            val work = (code ?: media?.code)?.takeIf { PlaybackMediaKey.Online.validCode(it) }
            if (work != null) item(key = "online-$work") {
                OnlinePlayButton(onlineConfiguration, saveOnlineSource) { source ->
                    onPlayOnline(PlaybackTarget.Online(PlaybackMediaKey.Online(source.host, work),
                        media?.title?.takeIf { it.isNotBlank() } ?: work, media?.coverRef))
                }
            }
        }
    }
}

@Composable
private fun MediaHeader(
    detail: MediaDetail,
    sourceName: (String) -> String,
    onOpenActor: (ActorCandidate) -> Unit,
    onSearchRelated: (String) -> Unit,
    onOpenCollection: (WorkCollection) -> Unit,
) {
    BtSectionCard {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.width(104.dp)) {
                PosterCoverBox(null, detail.code, placeholderTitle = detail.title, sourceCover = detail.coverRef)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(detail.title, style = MaterialTheme.typography.titleLarge)
                detail.code?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                detail.releaseDate?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                detail.durationMinutes?.let { Text("$it 分钟", style = MaterialTheme.typography.bodySmall) }
                Text(sourceName(detail.sourceId), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (detail.actors.isNotEmpty() || detail.actorNames.isNotEmpty()) {
            Text("演员", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
            DetailActions {
                detail.actors.forEach { actor ->
                    AssistChip(onClick = { onOpenActor(actor) }, label = { Text(actor.name) })
                }
                detail.actorNames.filterNot { name -> detail.actors.any { it.name == name } }.forEach { name ->
                    AssistChip(onClick = { onSearchRelated(name) }, label = { Text(name) })
                }
            }
        }
        WorkMetadata(detail, onSearchRelated, onOpenCollection)
    }
}


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailActions(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}
