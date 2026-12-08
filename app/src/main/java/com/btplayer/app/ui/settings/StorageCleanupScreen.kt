package com.btplayer.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.domain.DiskUsage
import com.btplayer.app.domain.StorageCleanupSummary
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.components.progressFraction
import com.btplayer.app.ui.theme.LocalBtPalette

@Composable
fun StorageCleanupScreen(
    summary: StorageCleanupSummary?,
    pinnedTasks: List<TorrentCardUiModel>,
    cleanedTasks: List<TorrentCardUiModel>,
    ephemeralTorrentCount: Int,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onClearEphemeralPayloads: () -> Unit,
    onClearAllPinnedPayloads: () -> Unit,
    onCleanTaskData: (TorrentCardUiModel) -> Unit,
    onRedownloadTask: (TorrentCardUiModel) -> Unit,
    onClearPreviewAndCoverCache: () -> Unit,
    onClearShareExports: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var pendingConfirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = palette.inkPrimary)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("存储与缓存清理", style = MaterialTheme.typography.titleMedium, color = palette.inkPrimary)
                Text("按实际磁盘分配量统计 · 支持清理已下载内容", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Outlined.Refresh, contentDescription = "刷新", tint = palette.inkSecondary)
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                BtSectionCard {
                    val allocated = summary?.total?.allocatedBytes ?: 0L
                    val logical = summary?.total?.logicalBytes ?: 0L
                    Text("已占用真实磁盘空间", style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = formatBytes(allocated),
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = palette.inkPrimary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "稀疏文件逻辑总长度：${formatBytes(logical)} · ${pinnedTasks.size} 个下载任务 / $ephemeralTorrentCount 个临时试看任务",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "保存位置：App 私有隔离目录（/data/data/com.btplayer.app/files/bt/，防系统相册扫描）。如需在系统文件管理器查看，可在任务详情页点「导出到手机」复制到 Download/BTPlayer/。",
                        fontSize = 11.sp,
                        color = palette.inkMuted,
                    )
                }
            }

            if (summary != null && summary.unavailableVolumeIds.isNotEmpty()) {
                item {
                    BtSectionCard {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = palette.warning)
                            Text(
                                text = "检测到 ${summary.unavailableVolumeIds.size} 个外部存储卷当前不可用，相关任务已保护不自动删除。",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.warning,
                            )
                        }
                    }
                }
            }

            item {
                BtSectionCard {
                    Text("分项统计与一键清理", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    Spacer(Modifier.height(10.dp))

                    StorageItemRow(
                        title = "临时试看 / 流播缓存",
                        usage = summary?.payload,
                        extra = "含未加入书架的试看分片（当前 $ephemeralTorrentCount 个临时任务）",
                        actionLabel = "清临时缓存",
                        onAction = {
                            pendingConfirm = "仅清理未固定到书架且无活跃播放引用的临时流播分片，已下载与历史记录不受影响。" to onClearEphemeralPayloads
                        },
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 10.dp))

                    StorageItemRow(
                        title = "预览帧图与封面缓存",
                        usage = summary?.let { it.previews + it.covers },
                        extra = "可随时重新生成或拉取",
                        actionLabel = "清理缓存",
                        onAction = {
                            pendingConfirm = "将清理所有本地预览抽帧图片与封面磁盘缓存。" to onClearPreviewAndCoverCache
                        },
                    )
                    HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 10.dp))

                    StorageItemRow(
                        title = "分享海报导出缓存",
                        usage = summary?.shareExports,
                        extra = "通过 FileProvider 分享生成的临时图片",
                        actionLabel = "清理海报",
                        onAction = {
                            pendingConfirm = "将清理全部临时分享海报文件。" to onClearShareExports
                        },
                    )
                }
            }

            // Downloaded & Downloading tasks section (unified single cleanup action: delete payload only, keep recovery & history)
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "已下载 / 下载中任务 (${pinnedTasks.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.inkPrimary,
                    )
                    if (pinnedTasks.isNotEmpty()) {
                        CompactPillButton(
                            label = "一键清理下载",
                            icon = Icons.Outlined.DeleteOutline,
                            onClick = {
                                pendingConfirm = "将清理全部 ${pinnedTasks.size} 个任务的已下载内容以释放空间（观看历史与恢复下载入口都会保留）。" to onClearAllPinnedPayloads
                            },
                        )
                    }
                }
            }

            if (pinnedTasks.isEmpty()) {
                item {
                    BtSectionCard {
                        Text(
                            text = if (cleanedTasks.isNotEmpty()) {
                                "所有本地下载内容均已清理，下方保留了恢复下载入口（观看历史可在「历史」栏长按单独删除）。"
                            } else {
                                "当前没有已下载或下载中的任务"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkMuted,
                        )
                    }
                }
            } else {
                items(pinnedTasks, key = { it.torrentId }) { task ->
                    val shownBytes = task.downloadedSelectedBytes ?: task.verifiedSelectedBytes
                    val pct = (progressFraction(shownBytes, task.selectedBytes) * 100).toInt()
                    BtSectionCard(padding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = task.title.ifBlank { task.code ?: task.torrentId },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "$pct% · 已下 ${formatBytes(shownBytes ?: 0L)} / ${formatBytes(task.selectedBytes)}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkMuted,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            CompactPillButton(
                                label = "清理下载",
                                icon = Icons.Outlined.CleaningServices,
                                onClick = {
                                    pendingConfirm = "仅清理「${task.title.ifBlank { task.torrentId }}」的已下载文件以释放空间，保留观看历史与恢复下载入口。" to {
                                        onCleanTaskData(task)
                                    }
                                },
                            )
                        }
                    }
                }
            }

            if (cleanedTasks.isNotEmpty()) {
                item {
                    Text(
                        text = "已清理任务（可随时恢复下载 · ${cleanedTasks.size}）",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.inkPrimary,
                    )
                }
                items(cleanedTasks, key = { "cleaned_${it.torrentId}" }) { task ->
                    BtSectionCard(padding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = task.title.ifBlank { task.code ?: task.torrentId },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (task.selectedBytes != null && task.selectedBytes > 0L) {
                                        "本地下载内容已清理 · ${formatBytes(task.selectedBytes)}"
                                    } else {
                                        "本地下载内容已清理 · 可随时恢复重新下载"
                                    },
                                    fontSize = 11.sp,
                                    color = palette.inkMuted,
                                )
                            }
                            CompactPillButton(
                                label = "恢复下载",
                                icon = Icons.Outlined.Download,
                                primary = true,
                                onClick = { onRedownloadTask(task) },
                            )
                        }
                    }
                }
            }
        }
    }

    pendingConfirm?.let { (message, action) ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text("确认清理") },
            text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = {
                    pendingConfirm = null
                    action()
                }) { Text("确认清理") }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun StorageItemRow(
    title: String,
    usage: DiskUsage?,
    extra: String,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val palette = LocalBtPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            Text(
                text = "实际 ${formatBytes(usage?.allocatedBytes ?: 0L)} · 逻辑 ${formatBytes(usage?.logicalBytes ?: 0L)}",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = palette.accent,
            )
            Text(text = extra, style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
        }
        if (actionLabel != null && onAction != null) {
            CompactPillButton(
                label = actionLabel,
                icon = if (actionLabel.contains("临时")) Icons.Outlined.CleaningServices else Icons.Outlined.DeleteOutline,
                onClick = onAction,
            )
        }
    }
}
