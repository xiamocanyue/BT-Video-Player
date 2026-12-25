package com.btplayer.app.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SignalWifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.EmptyStatePanel
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.ListGridViewToggle
import com.btplayer.app.ui.components.PosterCoverBox
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.components.formatSpeed
import com.btplayer.app.ui.components.progressFraction
import com.btplayer.app.ui.theme.LocalBtPalette

// Plan A: Home bookshelf shows only user-pinned downloads (全部 / 下载中 / 已完成).
private enum class BookshelfFilter(val label: String) {
    ALL("全部"),
    DOWNLOADING("下载中"),
    COMPLETED("已完成"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeDownloadsScreen(
    cards: List<TorrentCardUiModel>,
    parseGroups: List<ParseGroup>,
    onOpenGroup: (Long) -> Unit,
    onDismissGroup: (Long) -> Unit,
    onOpenParseScreen: () -> Unit,
    onTorrentCardClick: (TorrentCardUiModel) -> Unit,
    onOpenTorrentDetail: (TorrentCardUiModel) -> Unit,
    onToggleRunIntent: (TorrentCardUiModel) -> Unit,
    onPauseAllDownloads: () -> Unit,
    onResumeAllDownloads: () -> Unit,
    onStopNetwork: (TorrentCardUiModel) -> Unit,
    onDeleteTask: (TorrentCardUiModel) -> Unit,
    onRedownloadTask: (TorrentCardUiModel) -> Unit,
    loadCover: (suspend (TorrentCardUiModel) -> CoverRef?)?,
    onCoverSetting: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    var filter by remember { mutableStateOf(BookshelfFilter.ALL) }
    var showCoverSetting by remember { mutableStateOf(false) }
    if (showCoverSetting) {
        val enabled = loadCover != null
        AlertDialog(
            onDismissRequest = { showCoverSetting = false },
            title = { Text("按番号补封面") },
            text = {
                Text("开启后，书架会从任务标题和已选视频文件名识别番号。仅对缺少本地封面的任务向已启用的资料源查询番号，并缓存图片。不会发送完整路径或磁力链接。")
            },
            confirmButton = {
                TextButton(onClick = {
                    showCoverSetting = false
                    onCoverSetting(!enabled)
                }) { Text(if (enabled) "关闭补封面" else "开启补封面") }
            },
            dismissButton = { TextButton(onClick = { showCoverSetting = false }) { Text("取消") } },
        )
    }
    var isGrid by remember { mutableStateOf(false) } // Default list view makes download progress bars & speeds immediately obvious; user can toggle poster wall anytime
    var activeActionCard by remember { mutableStateOf<TorrentCardUiModel?>(null) }
    var confirmDeleteCard by remember { mutableStateOf<TorrentCardUiModel?>(null) }

    val pinnedCards = remember(cards) {
        cards.filter { it.retention == RetentionIntent.PINNED && it.inDownloadList }
    }

    val visibleCards = remember(pinnedCards, filter) {
        pinnedCards.filter { card ->
            when (filter) {
                BookshelfFilter.ALL -> true
                BookshelfFilter.DOWNLOADING -> card.lifecycle != TorrentLifecycle.DELETED && !card.isCompleted()
                BookshelfFilter.COMPLETED -> card.lifecycle != TorrentLifecycle.DELETED && card.isCompleted()
            }
        }
    }

    val downloadingCount = remember(pinnedCards) {
        pinnedCards.count { it.lifecycle != TorrentLifecycle.DELETED && !it.isCompleted() }
    }
    val completedCount = remember(pinnedCards) {
        pinnedCards.count { it.lifecycle != TorrentLifecycle.DELETED && it.isCompleted() }
    }
    val anyRunning = remember(pinnedCards) {
        pinnedCards.any { it.lifecycle != TorrentLifecycle.DELETED && !it.isCompleted() && it.userRunIntent == UserRunIntent.RUN }
    }
    val anyPaused = remember(pinnedCards) {
        pinnedCards.any { it.lifecycle != TorrentLifecycle.DELETED && !it.isCompleted() && it.userRunIntent == UserRunIntent.PAUSE }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "BT Player",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.inkPrimary,
                )
                if (visibleCards.isNotEmpty()) {
                    Text("长按管理任务", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                }
            }
            IconButton(onClick = { showCoverSetting = true }) {
                Icon(
                    Icons.Outlined.Image,
                    contentDescription = if (loadCover == null) "按番号补封面，已关闭" else "按番号补封面，已开启",
                    tint = if (loadCover == null) palette.inkMuted else MaterialTheme.colorScheme.primary,
                )
            }
            CompactPillButton(
                label = "解析磁力/种子",
                icon = Icons.Outlined.Add,
                primary = true,
                onClick = onOpenParseScreen,
            )
        }

        Spacer(Modifier.height(12.dp))

        if (parseGroups.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(parseGroups, key = { it.id }) { group ->
                    BtSectionCard(
                        modifier = Modifier.fillParentMaxWidth(if (parseGroups.size == 1) 1f else 0.9f)
                            .clickable { onOpenGroup(group.id) },
                        padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(group.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                                Text(group.status, style = MaterialTheme.typography.bodySmall, color = palette.accent)
                            }
                            if (group.resolving == 0) {
                                TextButton(onClick = { onDismissGroup(group.id) }) { Text("移除") }
                            } else {
                                TextButton(onClick = { onOpenGroup(group.id) }) { Text("查看") }
                            }
                        }
                        if (group.resolving > 0) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // Filter row + Grid/List toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(BookshelfFilter.entries) { option ->
                    val badge = when (option) {
                        BookshelfFilter.ALL -> pinnedCards.size.takeIf { it > 0 }
                        BookshelfFilter.DOWNLOADING -> downloadingCount.takeIf { it > 0 }
                        BookshelfFilter.COMPLETED -> completedCount.takeIf { it > 0 }
                    }
                    FilterChipPill(
                        label = option.label,
                        selected = filter == option,
                        badgeCount = badge,
                        onClick = { filter = option },
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            ListGridViewToggle(isGrid = isGrid, onToggle = { isGrid = it })
        }

        // Batch Pause All / Resume All bar when there are active/paused downloads
        if (downloadingCount > 0) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompactPillButton(
                    label = "全部暂停",
                    icon = Icons.Outlined.Pause,
                    onClick = onPauseAllDownloads,
                    modifier = Modifier.weight(1f),
                )
                CompactPillButton(
                    label = "全部恢复",
                    icon = Icons.Outlined.PlayArrow,
                    primary = anyPaused && !anyRunning,
                    onClick = onResumeAllDownloads,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        if (visibleCards.isEmpty()) {
            EmptyStatePanel(
                icon = Icons.Outlined.Download,
                title = when (filter) {
                    BookshelfFilter.ALL -> "书架还没有下载任务"
                    BookshelfFilter.DOWNLOADING -> "当前没有正在下载的任务"
                    BookshelfFilter.COMPLETED -> "还没有已完成的下载"
                },
                action = if (filter == BookshelfFilter.ALL) {
                    {
                        CompactPillButton(
                            label = "解析磁力链接 / .torrent",
                            icon = Icons.Outlined.Add,
                            primary = true,
                            onClick = onOpenParseScreen,
                        )
                    }
                } else null,
            )
        } else if (isGrid) {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(bottom = navBottom + 124.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(visibleCards, key = { it.torrentId }) { card ->
                    BookshelfGridItem(
                        card = card,
                        cover = rememberBookshelfCover(card, loadCover),
                        onClick = {
                            if (card.lifecycle == TorrentLifecycle.DELETED) activeActionCard = card
                            else onTorrentCardClick(card)
                        },
                        onLongClick = { activeActionCard = card },
                        onMore = { activeActionCard = card },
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
                items(visibleCards, key = { it.torrentId }) { card ->
                    BookshelfListItem(
                        card = card,
                        cover = rememberBookshelfCover(card, loadCover),
                        onClick = {
                            if (card.lifecycle == TorrentLifecycle.DELETED) activeActionCard = card
                            else onTorrentCardClick(card)
                        },
                        onLongClick = { activeActionCard = card },
                        onToggleRun = {
                            if (card.lifecycle == TorrentLifecycle.DELETED) onRedownloadTask(card)
                            else onToggleRunIntent(card)
                        },
                        onMore = { activeActionCard = card },
                    )
                }
            }
        }
    }

    activeActionCard?.let { card ->
        ModalBottomSheet(
            onDismissRequest = { activeActionCard = null },
            containerColor = palette.cardSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = card.title.ifBlank { card.code ?: card.torrentId },
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.inkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = card.statusCaption(),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                )
                Spacer(Modifier.height(8.dp))
                if (card.lifecycle == TorrentLifecycle.DELETED) {
                    ActionSheetRow(
                        icon = Icons.Outlined.Download,
                        label = "恢复重新下载",
                        tint = palette.accent,
                        onClick = {
                            activeActionCard = null
                            onRedownloadTask(card)
                        },
                    )
                } else {
                    ActionSheetRow(
                        icon = Icons.Outlined.FolderOpen,
                        label = "查看全部文件（视频 / 图片 / 字幕）",
                        onClick = {
                            activeActionCard = null
                            onOpenTorrentDetail(card)
                        },
                    )
                    ActionSheetRow(
                        icon = if (card.userRunIntent == UserRunIntent.RUN) Icons.Outlined.Pause else Icons.Outlined.Download,
                        label = if (card.userRunIntent == UserRunIntent.RUN) "暂停后台下载" else "继续后台下载",
                        onClick = {
                            activeActionCard = null
                            onToggleRunIntent(card)
                        },
                    )
                    ActionSheetRow(
                        icon = Icons.Outlined.SignalWifiOff,
                        label = "停止联网（仅播本地已下分片）",
                        onClick = {
                            activeActionCard = null
                            onStopNetwork(card)
                        },
                    )
                }
                HorizontalDivider(color = palette.hairline)
                ActionSheetRow(
                    icon = Icons.Outlined.DeleteOutline,
                    label = "删除任务",
                    tint = palette.danger,
                    onClick = {
                        activeActionCard = null
                        confirmDeleteCard = card
                    },
                )
                Spacer(Modifier.height(20.dp))
            }
        }
    }

    confirmDeleteCard?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDeleteCard = null },
            title = { Text("删除任务") },
            text = {
                Text(
                    text = "确定删除「${target.title.ifBlank { target.code ?: target.torrentId }}」吗？\n删除下载文件和任务；观看历史保留，可在历史页单独删除。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteCard = null
                        onDeleteTask(target)
                    },
                ) { Text("删除任务", color = palette.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteCard = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun rememberBookshelfCover(
    card: TorrentCardUiModel,
    loadCover: (suspend (TorrentCardUiModel) -> CoverRef?)?,
): CoverRef? {
    if (loadCover == null || !card.needsOnlineCover()) return null
    // Progress updates are frequent. Only restart when the lookup inputs change.
    var cover by remember(loadCover, card.torrentId, card.title, card.code, card.selectedBytes) {
        mutableStateOf<CoverRef?>(null)
    }
    LaunchedEffect(loadCover, card.torrentId, card.title, card.code, card.selectedBytes) {
        kotlinx.coroutines.delay(300) // Skip items that scroll past quickly.
        cover = loadCover(card)
    }
    return cover
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookshelfGridItem(
    card: TorrentCardUiModel,
    cover: CoverRef?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val shownBytes = card.downloadedSelectedBytes ?: card.verifiedSelectedBytes
    val fraction = progressFraction(shownBytes, card.selectedBytes)
    val badge = card.topLeftBadgeText()
    val badgeBg = when {
        card.lifecycle == TorrentLifecycle.DELETED -> Color(0xBD475569)
        card.runBlock != null || card.error != null -> Color(0xCCDC2626)
        card.isCompleted() -> Color(0xCC15803D)
        else -> Color(0xBD000000)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box {
            PosterCoverBox(
                coverPathOrUrl = card.coverPath,
                codeBadge = card.code ?: card.torrentId.take(8).uppercase(),
                sourceCover = cover,
                topLeftBadge = badge,
                topLeftBadgeColor = badgeBg,
                // Always display progress bar on pinned tasks (even at 0% while connecting)
                progress = if (card.isCompleted()) 1f else fraction,
                placeholderTitle = card.title.ifBlank { card.code ?: card.torrentId },
                colorSeed = card.torrentId,
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color(0x88000000))
                    .clickable(onClick = onMore),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.MoreVert,
                    contentDescription = "更多操作",
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        Text(
            text = card.title.ifBlank { card.code ?: card.torrentId },
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            color = palette.inkPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        Text(
            text = card.statusCaption(),
            fontSize = 11.sp,
            color = if (card.runBlock != null || card.error != null) palette.warning else palette.inkMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookshelfListItem(
    card: TorrentCardUiModel,
    cover: CoverRef?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleRun: () -> Unit,
    onMore: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val shownBytes = card.downloadedSelectedBytes ?: card.verifiedSelectedBytes
    val fraction = progressFraction(shownBytes, card.selectedBytes)
    val pct = (fraction * 100).toInt()
    val isCleaned = card.lifecycle == TorrentLifecycle.DELETED
    val completed = !isCleaned && card.isCompleted()

    BtSectionCard(
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
        padding = PaddingValues(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(modifier = Modifier.width(66.dp)) {
                PosterCoverBox(
                    coverPathOrUrl = card.coverPath,
                    codeBadge = null,
                    sourceCover = cover,
                    aspectRatio = 3f / 4f,
                    placeholderTitle = card.code?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { card.torrentId },
                    colorSeed = card.torrentId,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = card.title.ifBlank { card.code ?: card.torrentId },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.inkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = card.topLeftBadgeText(),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        color = when {
                            isCleaned -> palette.inkMuted
                            card.runBlock != null || card.error != null -> palette.danger
                            completed -> palette.success
                            else -> palette.accent
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = when {
                            isCleaned -> "已清理"
                            completed -> "100%"
                            else -> "$pct%"
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        color = palette.inkPrimary,
                    )
                }
                LinearProgressIndicator(
                    progress = { if (isCleaned) 0f else if (completed) 1f else fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    color = if (completed) palette.success else palette.accent,
                    trackColor = palette.insetSurface,
                )
                Text(
                    text = card.statusCaption(),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (card.runBlock != null || card.error != null) palette.warning else palette.inkMuted,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (isCleaned) {
                    CompactPillButton(
                        label = "恢复",
                        icon = Icons.Outlined.Download,
                        primary = true,
                        onClick = onToggleRun,
                    )
                } else if (!completed) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(palette.insetSurface)
                            .clickable(onClick = onToggleRun),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (card.userRunIntent == UserRunIntent.RUN) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = "暂停或恢复",
                            tint = palette.inkPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onMore),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = "更多",
                        tint = palette.inkMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionSheetRow(
    icon: ImageVector,
    label: String,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val resolvedTint = tint ?: palette.inkPrimary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = resolvedTint, modifier = Modifier.size(20.dp))
        Text(text = label, style = MaterialTheme.typography.titleSmall, color = resolvedTint)
    }
}

private fun TorrentCardUiModel.isCompleted(): Boolean {
    val total = selectedBytes ?: return false
    val done = verifiedSelectedBytes ?: return false
    return total > 0L && done >= total
}

private fun TorrentCardUiModel.topLeftBadgeText(): String {
    if (lifecycle == TorrentLifecycle.DELETED) return "已清理"
    if (error != null) return "异常"
    runBlock?.let { return it.shortLabel() }
    if (lifecycle == TorrentLifecycle.DELETING) return "清理中"
    if (lifecycle == TorrentLifecycle.METADATA_PENDING || lifecycle == TorrentLifecycle.ADDING) return "解析中"
    if (isCompleted()) return "已完结"
    val shownBytes = downloadedSelectedBytes ?: verifiedSelectedBytes
    val pct = (progressFraction(shownBytes, selectedBytes) * 100).toInt()
    return when {
        downloadingForPlaybackWhilePaused -> "$pct% · 已暂停（播放按需取片）"
        userRunIntent == UserRunIntent.PAUSE -> "$pct% · 已暂停"
        downloadBytesPerSecond > 0L -> "$pct% · ${formatSpeed(downloadBytesPerSecond)}"
        else -> "$pct% · 连接节点"
    }
}

private fun TorrentCardUiModel.statusCaption(): String {
    if (lifecycle == TorrentLifecycle.DELETED) {
        return "已清理本地下载文件 · 点「恢复」可重新下载"
    }
    if (error != null) return error.message ?: "错误：${error.code}"
    runBlock?.let { return it.description() }
    val shownBytes = downloadedSelectedBytes ?: verifiedSelectedBytes ?: 0L
    val sizeText = "${formatBytes(shownBytes)} / ${formatBytes(selectedBytes)}"
    return when {
        isCompleted() -> "已完成 · ${formatBytes(selectedBytes)}"
        downloadingForPlaybackWhilePaused -> {
            val speedPart = if (downloadBytesPerSecond > 0L) " · ${formatSpeed(downloadBytesPerSecond)}" else ""
            "已暂停 · 只下载播放需要的部分$speedPart · $sizeText"
        }
        downloadBytesPerSecond > 0L -> "${formatSpeed(downloadBytesPerSecond)} · $sizeText"
        userRunIntent == UserRunIntent.PAUSE -> "已暂停 · $sizeText"
        else -> "寻找节点 · $sizeText"
    }
}

private fun RunBlockReason.shortLabel(): String = when (this) {
    RunBlockReason.WIFI_REQUIRED -> "已因仅 Wi-Fi 设置暂停"
    RunBlockReason.INSUFFICIENT_SPACE -> "空间不足"
    RunBlockReason.STORAGE_UNAVAILABLE -> "存储不可用"
    RunBlockReason.FOREGROUND_LIMIT -> "后台限额暂停"
    RunBlockReason.NETWORK_STOPPED -> "已停网"
}

private fun RunBlockReason.description(): String = when (this) {
    RunBlockReason.WIFI_REQUIRED -> "已因仅 Wi-Fi 设置暂停，请连接 Wi-Fi 或在设置中关闭"
    RunBlockReason.INSUFFICIENT_SPACE -> "设备剩余空间不足，请先清理缓存"
    RunBlockReason.STORAGE_UNAVAILABLE -> "所在存储卷未挂载或不可访问"
    RunBlockReason.FOREGROUND_LIMIT -> "达到 Android 15 后台 6 小时限额，回到应用可恢复"
    RunBlockReason.NETWORK_STOPPED -> "已停止联网，仅可播放本地已验证分片"
}
