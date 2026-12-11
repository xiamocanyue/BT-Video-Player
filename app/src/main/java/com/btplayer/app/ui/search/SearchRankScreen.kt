package com.btplayer.app.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.SourceError
import com.btplayer.app.ui.components.*
import com.btplayer.app.ui.theme.LocalBtPalette
import com.btplayer.app.ui.home.ParseAction
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchRankScreen(
    page: DiscoverPageState,
    activeSourceCount: Int,
    submittedQuery: String?,
    sourceName: (String) -> String,
    onSearchSubmit: (String) -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenItem: (DiscoverFeedItem) -> Unit,
    onOpenActor: (ActorCandidate) -> Unit,
    onOpenSources: () -> Unit,
    onSourceError: (SourceError) -> Unit,
    onDirectParse: ((String, ParseAction) -> Unit)? = null,
    onDirectShare: ((DiscoverFeedItem) -> Unit)? = null,
    recentSearches: List<String> = emptyList(),
    onClearRecent: () -> Unit = {},
    loadingSources: Boolean = false,
) {
    val focus = LocalFocusManager.current
    var query by rememberSaveable(submittedQuery) { mutableStateOf(submittedQuery.orEmpty()) }
    var isGrid by rememberSaveable { mutableStateOf(true) }
    val submit = {
        focus.clearFocus()
        val text = query.trim()
        if (activeSourceCount > 0 || text.startsWith("magnet:?", ignoreCase = true)) onSearchSubmit(text)
    }
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(
        Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg)
            .statusBarsPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(Modifier.height(2.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索番号、片名或演员") },
            leadingIcon = { IconButton(onClick = submit) { Icon(Icons.Outlined.Search, "搜索") } },
            trailingIcon = if (query.isNotEmpty()) ({
                IconButton(onClick = {
                    query = ""
                    if (submittedQuery != null) onSearchSubmit("")
                }) { Icon(Icons.Outlined.Clear, "清除") }
            }) else null,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        if (activeSourceCount == 0) {
            if (loadingSources) {
                Text("正在加载搜索源…", style = MaterialTheme.typography.bodySmall)
            } else {
                BtSectionCard {
                    Text("还没有可用的搜索源，去源管理查看")
                    CompactPillButton("前往源管理", primary = true, onClick = onOpenSources)
                }
            }
            return@Column
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            ListGridViewToggle(isGrid = isGrid, onToggle = { isGrid = it })
        }
        PullToRefreshBox(isRefreshing = page.loading && page.items.isEmpty(), onRefresh = onRefresh,
            modifier = Modifier.weight(1f)) {
            key(submittedQuery) {
                DiscoverResults(page, isGrid, navBottom + 124.dp, sourceName, onOpenItem, onLoadMore,
                    onRefresh, onSourceError,
                    emptyText = if (submittedQuery != null && page.interpretedCode == null) "暂无作品，试试其他关键词" else null,
                    onDirectParse = onDirectParse, onDirectShare = onDirectShare) {
                    page.interpretedCode?.let {
                        Text("识别番号 $it", style = MaterialTheme.typography.labelLarge)
                    }
                    if (submittedQuery == null && recentSearches.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("最近搜索", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            TextButton(onClick = onClearRecent) { Text("清空") }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(recentSearches) { recent ->
                                FilterChipPill(recent, selected = false, onClick = {
                                    query = recent
                                    onSearchSubmit(recent)
                                })
                            }
                        }
                    }
                    if (page.actors.isNotEmpty()) {
                        Text("演员候选", style = MaterialTheme.typography.titleSmall)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(page.actors, key = { "${it.sourceId}:${it.actorKey}" }) { actor ->
                                FilterChipPill(
                                    "${actor.name} · ${sourceName(actor.sourceId)}${alternateLabel(actor.alternateSources.size)}",
                                    selected = false, onClick = { onOpenActor(actor) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val MORE = "load-more"

@Composable
internal fun DiscoverResults(
    page: DiscoverPageState,
    isGrid: Boolean,
    bottomPadding: androidx.compose.ui.unit.Dp,
    sourceName: (String) -> String,
    onOpenItem: (DiscoverFeedItem) -> Unit,
    onLoadMore: () -> Unit,
    onRefresh: () -> Unit,
    onSourceError: (SourceError) -> Unit,
    emptyText: String?,
    onDirectParse: ((String, ParseAction) -> Unit)? = null,
    onDirectShare: ((DiscoverFeedItem) -> Unit)? = null,
    header: @Composable ColumnScope.() -> Unit = {},
) {
    val currentLoadMore by rememberUpdatedState(onLoadMore)
    val listHeader: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            header()
            page.errors.forEach { (id, error) -> SourceErrorRow(sourceName(id), error) { onSourceError(error) } }
            if (page.interrupted) {
                SourceErrorRow(null, SourceError.Network, onAction = onRefresh)
            } else if (page.loading) {
                Text("加载中…", style = MaterialTheme.typography.bodySmall)
            } else if (emptyText != null && page.items.isEmpty() && page.actors.isEmpty() && page.errors.isEmpty()) {
                Text(emptyText, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    val padding = PaddingValues(bottom = bottomPadding)
    if (isGrid) {
        val state = rememberLazyGridState()
        LaunchedEffect(page.hasMore, page.pageNumber, state) {
            if (page.canAutoPage()) {
                snapshotFlow { state.layoutInfo.visibleItemsInfo.any { it.key == MORE } }.first { it }
                currentLoadMore()
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(148.dp), state = state,
            contentPadding = padding, modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { listHeader() }
            items(page.items, key = ::workKey) {
                DiscoverWorkCard(it, sourceName(it.sourceId), true, onDirectParse, onDirectShare) { onOpenItem(it) }
            }
            if (page.hasMore) item(key = MORE, span = { GridItemSpan(maxLineSpan) }) { MoreButton(onLoadMore) }
        }
    } else {
        val state = rememberLazyListState()
        LaunchedEffect(page.hasMore, page.pageNumber, state) {
            if (page.canAutoPage()) {
                snapshotFlow { state.layoutInfo.visibleItemsInfo.any { it.key == MORE } }.first { it }
                currentLoadMore()
            }
        }
        LazyColumn(
            state = state, contentPadding = padding, modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { listHeader() }
            items(page.items, key = ::workKey) {
                DiscoverWorkCard(it, sourceName(it.sourceId), false, onDirectParse, onDirectShare) { onOpenItem(it) }
            }
            if (page.hasMore) item(key = MORE) { MoreButton(onLoadMore) }
        }
    }
}

@Composable
private fun MoreButton(onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text("加载更多") }
}

private fun workKey(item: DiscoverFeedItem) =
    "${item.sourceId.length}:${item.sourceId}${item.stableMediaId}"

internal fun alternateLabel(count: Int) = if (count > 0) " · 另 $count 个源" else ""

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiscoverWorkCard(
    item: DiscoverFeedItem, sourceName: String, isGrid: Boolean,
    onDirectParse: ((String, ParseAction) -> Unit)?, onDirectShare: ((DiscoverFeedItem) -> Unit)?,
    onOpen: () -> Unit,
) {
    val cover: @Composable () -> Unit = {
        PosterCoverBox(
            coverPathOrUrl = null, codeBadge = null, placeholderTitle = item.title, sourceCover = item.cover,
            topLeftBadge = if (item.exactCodeMatch) "番号精确命中" else null,
        )
    }
    BtSectionCard(Modifier.clickable(onClickLabel = "查看详情", onClick = onOpen), PaddingValues(8.dp)) {
        if (isGrid) {
            cover()
            Spacer(Modifier.height(6.dp))
            WorkLabels(item, sourceName)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(72.dp)) { cover() }
                Column(Modifier.weight(1f)) { WorkLabels(item, sourceName) }
            }
        }
        val magnet = item.uniqueMagnet
        val shareable = remember(magnet) { magnet?.let(::shortMagnet) != null }
        if (magnet != null && shareable && onDirectParse != null && onDirectShare != null) {
            FlowRow {
                TextButton(onClick = { onDirectParse(magnet, ParseAction.STREAM) }) { Text("播放") }
                TextButton(onClick = { onDirectParse(magnet, ParseAction.DOWNLOAD) }) { Text("下载") }
                TextButton(onClick = { onDirectShare(item) }) { Text("分享") }
            }
        }
    }
}

@Composable
private fun WorkLabels(item: DiscoverFeedItem, sourceName: String) {
    Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    item.code?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
    Text("$sourceName${alternateLabel(item.alternateSources.map { it.sourceId }.distinct().size)}",
        style = MaterialTheme.typography.bodySmall)
    val count = item.availability.magnetCount
    val magnet = when (count) {
        null -> "磁力未知"
        0 -> "无磁力"
        else -> "磁力 $count"
    }
    Text(magnet,
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    Text("查看详情", style = MaterialTheme.typography.labelMedium)
}
