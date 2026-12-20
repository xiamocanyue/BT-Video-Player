package com.btplayer.app.ui.search

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.SourceError
import com.btplayer.app.ui.browser.DEFAULT_BROWSER_TEMPLATES
import com.btplayer.app.ui.browser.SiteCategory
import com.btplayer.app.ui.browser.SiteCard
import com.btplayer.app.ui.browser.browserTemplateOrOrigin
import com.btplayer.app.ui.components.*
import com.btplayer.app.ui.home.ParseAction
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.flow.first

private enum class SearchViewMode { AGGREGATE, WEB_DIRECT, MEDIA }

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
    onDirectParse: (String, ParseAction) -> Unit,
    keywordMagnets: MagnetPager,
    onBrowse: (String) -> Unit,
    onCopy: (String) -> Unit,
    magnetSearchAvailable: Boolean,
    onDirectShare: ((DiscoverFeedItem) -> Unit)? = null,
    recentSearches: List<String> = emptyList(),
    onClearRecent: () -> Unit = {},
    loadingSources: Boolean = false,
    mediaSearchAvailable: Boolean,
    literalKeywordSearch: Boolean = false,
    onSearchLiteral: ((String) -> Unit)? = null,
) {
    val palette = LocalBtPalette.current
    val focus = LocalFocusManager.current
    var query by rememberSaveable(submittedQuery) { mutableStateOf(submittedQuery.orEmpty()) }
    var isGrid by rememberSaveable { mutableStateOf(true) }
    var viewMode by rememberSaveable(submittedQuery) { mutableStateOf(SearchViewMode.AGGREGATE) }
    var selectedCategory by rememberSaveable { mutableStateOf<SiteCategory?>(null) }

    val hasKeyword = submittedQuery != null && (literalKeywordSearch || page.interpretedCode == null)
    val showMagnets = hasKeyword && magnetSearchAvailable &&
        (viewMode == SearchViewMode.AGGREGATE || (!mediaSearchAvailable && viewMode != SearchViewMode.WEB_DIRECT))
    val showWebDirect = viewMode == SearchViewMode.WEB_DIRECT || submittedQuery == null

    val submit = {
        focus.clearFocus()
        val text = query.trim()
        if (text.isNotEmpty() && viewMode == SearchViewMode.WEB_DIRECT) {
            val firstSite = DEFAULT_BROWSER_TEMPLATES.firstOrNull { selectedCategory == null || it.category == selectedCategory }
                ?: DEFAULT_BROWSER_TEMPLATES.first()
            val directUrl = browserTemplateOrOrigin(firstSite.path, text)
            if (directUrl != null) onBrowse(directUrl.toString()) else onBrowse(text)
        } else {
            viewMode = SearchViewMode.AGGREGATE
            onSearchSubmit(text)
        }
    }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "磁力与资源搜索",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = if (loadingSources) "正在加载内置搜索源…"
                    else "聚合 $activeSourceCount 个源 · 支持 17 个直达磁力站嗅探",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            CompactPillButton(
                label = "源管理",
                icon = Icons.Outlined.Tune,
                onClick = onOpenSources,
            )
            IconButton(
                onClick = { onBrowse(query.trim()) },
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(palette.cardSurface)
                    .border(1.dp, palette.hairline, CircleShape),
            ) {
                Icon(Icons.Outlined.Language, contentDescription = "打开内置浏览器", tint = palette.accent, modifier = Modifier.size(18.dp))
            }
        }

        // Sleek Capsule Search Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(CircleShape)
                .background(palette.cardSurface)
                .border(1.dp, palette.hairline, CircleShape)
                .padding(start = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(19.dp),
            )
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = "输入关键词、番号、磁力或 HTTPS 网址",
                        color = palette.inkMuted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = palette.inkPrimary, fontSize = 14.sp),
                    cursorBrush = SolidColor(palette.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Outlined.Clear,
                    contentDescription = "清除",
                    tint = palette.inkMuted,
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .clickable {
                            query = ""
                            if (submittedQuery != null) onSearchSubmit("")
                        },
                )
            }
            CompactPillButton(
                label = if (viewMode == SearchViewMode.WEB_DIRECT && submittedQuery != null) "直搜" else "搜索",
                primary = true,
                onClick = submit,
            )
        }

        // Mode & Action Strip
        if (submittedQuery != null) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasKeyword && magnetSearchAvailable) {
                    item {
                        FilterChipPill(
                            label = "聚合磁力",
                            selected = viewMode == SearchViewMode.AGGREGATE,
                            onClick = { viewMode = SearchViewMode.AGGREGATE },
                        )
                    }
                }
                item {
                    FilterChipPill(
                        label = "直达网站搜索",
                        selected = viewMode == SearchViewMode.WEB_DIRECT,
                        onClick = { viewMode = SearchViewMode.WEB_DIRECT },
                    )
                }
                if (hasKeyword && mediaSearchAvailable) {
                    item {
                        FilterChipPill(
                            label = "作品与演员",
                            selected = viewMode == SearchViewMode.MEDIA,
                            onClick = { viewMode = SearchViewMode.MEDIA },
                        )
                    }
                }
                if (literalKeywordSearch && page.interpretedCode != null) {
                    item {
                        FilterChipPill(
                            label = "按番号 ${page.interpretedCode}",
                            selected = false,
                            onClick = {
                                viewMode = SearchViewMode.AGGREGATE
                                onSearchSubmit(page.interpretedCode)
                            },
                        )
                    }
                }
                if (!showMagnets && !showWebDirect && mediaSearchAvailable && hasKeyword) {
                    item { ListGridViewToggle(isGrid = isGrid, onToggle = { isGrid = it }) }
                }
            }
        }

        // Main Body
        if (showWebDirect) {
            DirectMagnetSitesPanel(
                query = query.trim(),
                recentSearches = if (submittedQuery == null) recentSearches else emptyList(),
                selectedCategory = selectedCategory,
                onSelectCategory = { selectedCategory = it },
                onClickRecent = { recent ->
                    query = recent
                    viewMode = SearchViewMode.AGGREGATE
                    onSearchSubmit(recent)
                },
                onClearRecent = onClearRecent,
                onOpenSite = { site ->
                    focus.clearFocus()
                    val url = browserTemplateOrOrigin(site.path, query.trim())
                    if (url != null) onBrowse(url.toString()) else onBrowse(query.trim())
                },
                onOpenFullBrowser = { onBrowse(query.trim()) },
                bottomPadding = navBottom + 108.dp,
                modifier = Modifier.weight(1f),
            )
        } else if (activeSourceCount == 0) {
            if (loadingSources) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(color = palette.accent, strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
                        Text("正在加载内置搜索源…", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                    }
                }
            } else {
                BtSectionCard {
                    Text("当前没有启用的聚合搜索源", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    Spacer(Modifier.height(4.dp))
                    Text("可以前往源管理启用内置源，或直接切换「直达网站搜索」使用内置浏览器找磁力。", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactPillButton("直达网站搜索", icon = Icons.Outlined.Language, primary = true, onClick = { viewMode = SearchViewMode.WEB_DIRECT })
                        CompactPillButton("前往源管理", icon = Icons.Outlined.Tune, onClick = onOpenSources)
                    }
                }
                Spacer(Modifier.weight(1f))
            }
        } else {
            PullToRefreshBox(
                isRefreshing = !showMagnets && page.loading && page.items.isEmpty(),
                onRefresh = onRefresh,
                modifier = Modifier.weight(1f),
            ) {
                key(submittedQuery) {
                    if (showMagnets) {
                        MagnetResults(
                            pager = keywordMagnets,
                            query = submittedQuery.orEmpty(),
                            sourceName = sourceName,
                            onCopy = onCopy,
                            onParse = onDirectParse,
                            onSourceError = onSourceError,
                            onBrowse = onBrowse,
                            padding = PaddingValues(bottom = navBottom + 124.dp),
                        )
                    } else {
                        DiscoverResults(
                            page = page,
                            isGrid = isGrid,
                            bottomPadding = navBottom + 124.dp,
                            sourceName = sourceName,
                            onOpenItem = onOpenItem,
                            onLoadMore = onLoadMore,
                            onRefresh = onRefresh,
                            onSourceError = onSourceError,
                            emptyText = when {
                                submittedQuery == null || page.interpretedCode != null -> null
                                else -> "暂无作品，可点上方「直达网站搜索」直接查磁力"
                            },
                            onDirectParse = onDirectParse,
                            onDirectShare = onDirectShare,
                        ) {
                            page.interpretedCode?.let { code ->
                                BtSectionCard(padding = PaddingValues(12.dp)) {
                                    Text("识别到番号 $code", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                                    Spacer(Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        CompactPillButton("查看番号结果", primary = true, onClick = { onSearchSubmit(code) })
                                        if (submittedQuery != null && onSearchLiteral != null) {
                                            CompactPillButton("按原文搜磁力", onClick = { onSearchLiteral(submittedQuery) })
                                        }
                                    }
                                }
                            }
                            if (page.actors.isNotEmpty()) {
                                Text("演员候选", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(page.actors, key = { "${it.sourceId}:${it.actorKey}" }) { actor ->
                                        FilterChipPill(
                                            "${actor.name} · ${sourceName(actor.sourceId)}${alternateLabel(actor.alternateSources.size)}",
                                            selected = false,
                                            onClick = { onOpenActor(actor) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectMagnetSitesPanel(
    query: String,
    recentSearches: List<String>,
    selectedCategory: SiteCategory?,
    onSelectCategory: (SiteCategory?) -> Unit,
    onClickRecent: (String) -> Unit,
    onClearRecent: () -> Unit,
    onOpenSite: (com.btplayer.app.ui.browser.SearchSiteTemplate) -> Unit,
    onOpenFullBrowser: () -> Unit,
    bottomPadding: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    val filteredSites = remember(selectedCategory) {
        DEFAULT_BROWSER_TEMPLATES.filter { selectedCategory == null || it.category == selectedCategory }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (recentSearches.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("最近搜索", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary, modifier = Modifier.weight(1f))
                    Text(
                        text = "清空",
                        fontSize = 12.sp,
                        color = palette.inkMuted,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(onClick = onClearRecent)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(recentSearches) { recent ->
                        FilterChipPill(label = recent, selected = false, onClick = { onClickRecent(recent) })
                    }
                }
            }
        }

        // Direct Magnet Site Hub Banner
        BtSectionCard(padding = PaddingValues(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(palette.accentTint),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.Explore, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (query.isNotEmpty()) "直达站点搜索「$query」" else "直达常用磁力网站",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.inkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "内置浏览器直开网页（兼容代理与手动验证），自动嗅探磁力并一键播放或批量解析",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                }
            }
        }

        // Category Filter Pills
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                FilterChipPill(
                    label = "全部",
                    selected = selectedCategory == null,
                    badgeCount = DEFAULT_BROWSER_TEMPLATES.size,
                    onClick = { onSelectCategory(null) },
                )
            }
            items(SiteCategory.entries) { cat ->
                val count = DEFAULT_BROWSER_TEMPLATES.count { it.category == cat }
                FilterChipPill(
                    label = cat.label,
                    selected = selectedCategory == cat,
                    badgeCount = count,
                    onClick = { onSelectCategory(if (selectedCategory == cat) null else cat) },
                )
            }
        }

        // 2-Column Direct Magnet Site Grid
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            filteredSites.chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pair.forEach { site ->
                        SiteCard(
                            site = site,
                            modifier = Modifier.weight(1f),
                            onClick = { onOpenSite(site) },
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }

        // Manage / Add Custom Site Footer
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(13.dp))
                .clickable(onClick = onOpenFullBrowser),
            shape = RoundedCornerShape(13.dp),
            color = palette.cardSurface,
            border = BorderStroke(1.dp, palette.hairline),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Outlined.AddCircleOutline, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f)) {
                    Text("管理书签、添加自定义网站或输入网址", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    Text("打开内置浏览器主页，可自定义任意 HTTPS 磁力搜索模板", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                }
                Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = palette.inkMuted, modifier = Modifier.size(18.dp))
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
    val palette = LocalBtPalette.current
    val currentLoadMore by rememberUpdatedState(onLoadMore)
    val listHeader: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            header()
            page.errors.forEach { (id, error) -> SourceErrorRow(sourceName(id), error) { onSourceError(error) } }
            if (page.interrupted) {
                SourceErrorRow(null, SourceError.Network, onAction = onRefresh)
            } else if (page.loading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(color = palette.accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    Text("搜索中…", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                }
            } else if (emptyText != null && page.items.isEmpty() && page.actors.isEmpty() && page.errors.isEmpty()) {
                Text(emptyText, style = MaterialTheme.typography.bodyMedium, color = palette.inkMuted)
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
    BtSectionCard(Modifier.clickable(onClickLabel = "查看详情", onClick = onOpen), PaddingValues(10.dp)) {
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
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactPillButton("播放", primary = true, onClick = { onDirectParse(magnet, ParseAction.STREAM) })
                CompactPillButton("下载", onClick = { onDirectParse(magnet, ParseAction.DOWNLOAD) })
                CompactPillButton("分享", onClick = { onDirectShare(item) })
            }
        }
    }
}

@Composable
private fun WorkLabels(item: DiscoverFeedItem, sourceName: String) {
    val palette = LocalBtPalette.current
    Text(item.title, style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    item.code?.let {
        Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = palette.accent)
    }
    Text(
        "$sourceName${alternateLabel(item.alternateSources.map { it.sourceId }.distinct().size)}",
        style = MaterialTheme.typography.bodySmall,
        color = palette.inkMuted,
    )
    val count = item.availability.magnetCount
    val magnet = when (count) {
        null -> "磁力未知"
        0 -> "无磁力"
        else -> "磁力 $count"
    }
    Text(magnet, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = palette.accent)
}
