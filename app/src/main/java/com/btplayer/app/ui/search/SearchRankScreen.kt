package com.btplayer.app.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.EmptyStatePanel
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.ListGridViewToggle
import com.btplayer.app.ui.components.PosterCoverBox
import com.btplayer.app.ui.theme.LocalBtPalette

enum class DiscoverFeedTab(val label: String) {
    DAILY("每日更新"),
    RANK_DAY("日榜"),
    RANK_WEEK("周榜"),
    RANK_MONTH("月榜"),
}

@Composable
fun SearchRankScreen(
    items: List<DiscoverFeedItem>,
    activeSourceCount: Int,
    selectedTab: DiscoverFeedTab,
    onSelectTab: (DiscoverFeedTab) -> Unit,
    onSearchSubmit: (String) -> Unit,
    onRefresh: () -> Unit,
    onPlayItem: (DiscoverFeedItem) -> Unit,
    onDownloadItem: (DiscoverFeedItem) -> Unit,
    onShareItem: (DiscoverFeedItem) -> Unit,
    onOpenSources: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    var query by remember { mutableStateOf("") }
    var isGrid by remember { mutableStateOf(true) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = {
                Text(
                    text = "搜索番号、片名或演员...",
                    fontSize = 13.sp,
                    color = palette.inkMuted,
                )
            },
            leadingIcon = {
                Icon(Icons.Outlined.Search, contentDescription = null, tint = palette.inkMuted)
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Outlined.Clear, contentDescription = "清除", tint = palette.inkMuted)
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearchSubmit(query.trim()) }),
            shape = CircleShape,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = palette.cardSurface,
                unfocusedContainerColor = palette.cardSurface,
                focusedBorderColor = palette.accent,
                unfocusedBorderColor = palette.hairline,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(DiscoverFeedTab.entries) { tab ->
                    FilterChipPill(
                        label = tab.label,
                        selected = selectedTab == tab,
                        onClick = { onSelectTab(tab) },
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(palette.cardSurface)
                    .border(1.dp, palette.hairline, CircleShape)
                    .clickable(onClick = onRefresh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = "刷新",
                    modifier = Modifier.size(16.dp),
                    tint = palette.inkSecondary,
                )
            }
            Spacer(Modifier.width(6.dp))
            ListGridViewToggle(isGrid = isGrid, onToggle = { isGrid = it })
        }

        Spacer(Modifier.height(14.dp))

        if (items.isEmpty()) {
            EmptyStatePanel(
                icon = Icons.Outlined.Search,
                title = if (activeSourceCount == 0) "尚未配置规则源" else "暂无榜单内容",
                subtitle = if (activeSourceCount == 0) {
                    "Phase 2 接入远程 JSON 规则订阅后，此处展示每日更新与热门榜单，支持直接播放、下载与分享"
                } else {
                    "点击右上角刷新或输入番号搜索"
                },
                action = {
                    CompactPillButton(
                        label = if (activeSourceCount == 0) "前往源规则设置" else "立即刷新",
                        primary = true,
                        onClick = if (activeSourceCount == 0) onOpenSources else onRefresh,
                    )
                },
            )
        } else if (isGrid) {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 148.dp),
                contentPadding = PaddingValues(bottom = navBottom + 124.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { "${it.sourceId}:${it.stableMediaId}" }) { item ->
                    DiscoverGridCard(
                        item = item,
                        onPlay = { onPlayItem(item) },
                        onDownload = { onDownloadItem(item) },
                        onShare = { onShareItem(item) },
                    )
                }
            }
        } else {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyColumn(
                contentPadding = PaddingValues(bottom = navBottom + 124.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { "${it.sourceId}:${it.stableMediaId}" }) { item ->
                    DiscoverListCard(
                        item = item,
                        onPlay = { onPlayItem(item) },
                        onDownload = { onDownloadItem(item) },
                        onShare = { onShareItem(item) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoverGridCard(
    item: DiscoverFeedItem,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onShare: () -> Unit,
) {
    val palette = LocalBtPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box {
            PosterCoverBox(
                coverPathOrUrl = item.coverRef,
                codeBadge = item.code ?: item.stableMediaId,
                placeholderTitle = item.title,
                colorSeed = "${item.sourceId}:${item.stableMediaId}",
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SmallOverlayAction(Icons.Outlined.Download, "下载", onDownload)
                SmallOverlayAction(Icons.Outlined.Share, "分享", onShare)
            }
        }
        Text(
            text = item.title,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            color = palette.inkPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DiscoverListCard(
    item: DiscoverFeedItem,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onShare: () -> Unit,
) {
    val palette = LocalBtPalette.current
    BtSectionCard(
        modifier = Modifier.clickable(onClick = onPlay),
        padding = PaddingValues(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(modifier = Modifier.width(62.dp)) {
                PosterCoverBox(
                    coverPathOrUrl = item.coverRef,
                    codeBadge = null,
                    placeholderTitle = item.code?.takeIf { it.isNotBlank() } ?: item.title,
                    colorSeed = "${item.sourceId}:${item.stableMediaId}",
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.inkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!item.code.isNullOrBlank()) {
                    Text(
                        text = item.code,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.inkMuted,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompactPillButton("播放", Icons.Outlined.PlayArrow, primary = true, onClick = onPlay)
                    CompactPillButton("下载", Icons.Outlined.Download, onClick = onDownload)
                    CompactPillButton("分享", Icons.Outlined.Share, onClick = onShare)
                }
            }
        }
    }
}

@Composable
private fun SmallOverlayAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(Color(0x99000000))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(14.dp),
        )
    }
}
