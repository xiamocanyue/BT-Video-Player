package com.btplayer.app.ui.history

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.model.PlaybackHistoryItem
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.EmptyStatePanel
import com.btplayer.app.ui.components.PosterCoverBox
import com.btplayer.app.ui.components.formatDuration
import com.btplayer.app.ui.components.formatRelativeTime
import com.btplayer.app.ui.components.progressFraction
import com.btplayer.app.ui.theme.LocalBtPalette

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(
    items: List<PlaybackHistoryItem>,
    activeTorrentIds: Set<String> = emptySet(),
    readdingMediaKey: String? = null,
    onResumeItem: (PlaybackHistoryItem) -> Unit,
    onReaddAndResumeItem: (PlaybackHistoryItem) -> Unit = onResumeItem,
    onDeleteItem: (PlaybackHistoryItem) -> Unit = {},
    onClearAll: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    var pendingDelete by remember { mutableStateOf<PlaybackHistoryItem?>(null) }
    var confirmClearAll by remember { mutableStateOf(false) }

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
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "观看历史", style = MaterialTheme.typography.titleLarge, color = palette.inkPrimary)
                if (items.isNotEmpty()) {
                    Text("长按可删除单条记录", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                }
            }
            if (items.isNotEmpty()) {
                CompactPillButton(
                    label = "清空",
                    icon = Icons.Outlined.DeleteOutline,
                    onClick = { confirmClearAll = true },
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        if (items.isEmpty()) {
            EmptyStatePanel(
                icon = Icons.Outlined.History,
                title = "暂无观看历史",
            )
        } else {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyColumn(
                contentPadding = PaddingValues(bottom = navBottom + 124.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { it.mediaKey.encoded }) { item ->
                    val torrentTarget = item.target as? PlaybackTarget.Torrent
                    val isDeletedTask = torrentTarget != null && torrentTarget.file.torrentId !in activeTorrentIds
                    val isReadding = readdingMediaKey == item.mediaKey.encoded
                    val kindTag = when (item.target) {
                        is PlaybackTarget.Torrent -> "BT"
                        is PlaybackTarget.Local -> "本地"
                        is PlaybackTarget.Online -> "在线"
                    }
                    val fraction = progressFraction(item.positionMs, item.durationMs)
                    BtSectionCard(
                        modifier = Modifier.combinedClickable(
                            enabled = !isReadding,
                            onClick = {
                                if (isDeletedTask) onReaddAndResumeItem(item)
                                else onResumeItem(item)
                            },
                            onLongClick = { pendingDelete = item },
                        ),
                        padding = PaddingValues(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(modifier = Modifier.width(62.dp)) {
                                PosterCoverBox(
                                    coverPathOrUrl = item.coverPath,
                                    sourceCover = (item.target as? PlaybackTarget.Online)?.cover,
                                    codeBadge = kindTag,
                                    placeholderTitle = item.title,
                                    colorSeed = torrentTarget?.file?.torrentId ?: item.mediaKey.encoded,
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = (item.target as? PlaybackTarget.Online)?.let {
                                        "${it.mediaKey.code} · ${it.mediaKey.host}\n${item.title}"
                                    } ?: item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = palette.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${formatDuration(item.positionMs)} / ${formatDuration(item.durationMs)} · ${formatRelativeTime(item.updatedAt)}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkMuted,
                                )
                                if (isDeletedTask) {
                                    Text(
                                        text = if (isReadding) "正在重新解析种子元数据…" else "任务已删除 · 点击重新添加并续播",
                                        fontSize = 11.sp,
                                        color = palette.accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(CircleShape),
                                    color = palette.accent,
                                    trackColor = palette.insetSurface,
                                )
                            }
                            if (isReadding) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = palette.accent,
                                )
                            } else {
                                Icon(
                                    imageVector = if (isDeletedTask) Icons.Outlined.Download else Icons.Outlined.PlayArrow,
                                    contentDescription = if (isDeletedTask) "重新添加并续播" else "继续播放",
                                    tint = palette.accent,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除观看历史") },
            text = { Text("确定移除「${target.title}」的观看历史吗？（不会删除已下载的本地文件）") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    onDeleteItem(target)
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    if (confirmClearAll) {
        AlertDialog(
            onDismissRequest = { confirmClearAll = false },
            title = { Text("清空观看历史") },
            text = { Text("确定清空全部 ${items.size} 条观看历史记录吗？（已下载文件不受影响）") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearAll = false
                    onClearAll()
                }) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearAll = false }) { Text("取消") }
            },
        )
    }
}
