package com.btplayer.app.ui.detail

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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.EmptyStatePanel
import com.btplayer.app.ui.components.PosterCoverBox
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.components.formatSpeed
import com.btplayer.app.ui.components.progressFraction
import com.btplayer.app.ui.theme.LocalBtPalette
import java.io.File

private val detailVideoExts = setOf("mp4", "mkv", "avi", "mov", "wmv", "ts", "m2ts", "flv", "webm", "m4v")
private val detailImageExts = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
private val detailSubExts = setOf("srt", "ass", "ssa", "vtt", "sub")

@Composable
fun TorrentDetailScreen(
    card: TorrentCardUiModel?,
    files: List<TorrentFileProgressItem>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onToggleRunIntent: () -> Unit,
    onShare: () -> Unit,
    onPlayVideo: (fileIndex: Int, title: String) -> Unit,
    onPreviewVideo: (fileIndex: Int) -> Unit,
    onOpenImage: (imageListIndex: Int) -> Unit,
    onExportAll: () -> Unit = {},
    onExportFile: (TorrentFileProgressItem) -> Unit = {},
    onAddFileToDownload: (fileIndex: Int) -> Unit = {},
    onRemoveFileFromDownload: (fileIndex: Int) -> Unit = {},
    modifier: Modifier = Modifier,
    onCopyDownloadDiagnostics: () -> Unit = {},
) {
    val palette = LocalBtPalette.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var showUnselected by remember { mutableStateOf(false) }
    var confirmRemoveLastFile by remember { mutableStateOf<TorrentFileProgressItem?>(null) }

    val selectedFiles = remember(files) { files.filter { it.selectedForDownload } }
    val unselectedFiles = remember(files) { files.filterNot { it.selectedForDownload } }
    val primaryFiles = remember(files, selectedFiles) { selectedFiles.ifEmpty { files } }

    val requestRemoveFile: (TorrentFileProgressItem) -> Unit = { file ->
        if (selectedFiles.size == 1 && selectedFiles.first().fileIndex == file.fileIndex) {
            confirmRemoveLastFile = file
        } else {
            onRemoveFileFromDownload(file.fileIndex)
        }
    }

    val videos = remember(primaryFiles) { primaryFiles.filter { isDetailVideo(it.relativePath) } }
    val images = remember(primaryFiles) { primaryFiles.filter { isDetailImage(it.relativePath) } }
    val others = remember(primaryFiles) {
        primaryFiles.filter { !isDetailVideo(it.relativePath) && !isDetailImage(it.relativePath) }
    }
    val completedCount = remember(selectedFiles) {
        selectedFiles.count { it.isComplete && !it.localFilePath.isNullOrBlank() }
    }
    val storageDirHint = remember(primaryFiles) {
        primaryFiles.firstNotNullOfOrNull { it.localFilePath }
            ?.let { File(it).parent }
            ?: "App 私有隔离目录（/files/bt/）"
    }

    val shownSelectedBytes = card?.downloadedSelectedBytes ?: card?.verifiedSelectedBytes
    val fraction = progressFraction(shownSelectedBytes, card?.selectedBytes)
    val pct = (fraction * 100).toInt()
    val completed = card != null && (card.selectedBytes ?: 0L) > 0L &&
        (card.verifiedSelectedBytes ?: 0L) >= (card.selectedBytes ?: 0L)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding(),
    ) {
        // Top Bar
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
                Text(
                    text = card?.title?.ifBlank { card.code ?: card.torrentId } ?: "任务文件",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (unselectedFiles.isNotEmpty() && selectedFiles.isNotEmpty()) {
                        "已选 ${selectedFiles.size} 项（视频 ${videos.size} · 图片 ${images.size}）· 未选 ${unselectedFiles.size} 项"
                    } else {
                        "共 ${primaryFiles.size} 项（视频 ${videos.size} · 图片 ${images.size}）· 同目录保存"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Outlined.Refresh, contentDescription = "刷新", tint = palette.inkSecondary)
            }
            IconButton(onClick = onShare) {
                Icon(Icons.Outlined.Share, contentDescription = "分享", tint = palette.inkPrimary)
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = navBottom + 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                TextButton(onClick = onCopyDownloadDiagnostics) {
                    Text("复制下载诊断")
                }
            }
            // Summary & Progress Header
            if (card != null) {
                item {
                    BtSectionCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(modifier = Modifier.width(68.dp)) {
                                PosterCoverBox(
                                    coverPathOrUrl = card.coverPath,
                                    codeBadge = null,
                                    aspectRatio = 3f / 4f,
                                    placeholderTitle = card.code?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { card.torrentId },
                                    colorSeed = card.torrentId,
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = card.title.ifBlank { card.code ?: card.torrentId },
                                    style = MaterialTheme.typography.titleSmall,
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
                                        text = when {
                                            completed -> "已完成"
                                            card.error != null -> card.error.message ?: "异常"
                                            card.runBlock == RunBlockReason.WIFI_REQUIRED -> "已因仅 Wi-Fi 设置暂停"
                                            card.runBlock != null -> "已拦截"
                                            card.downloadingForPlaybackWhilePaused -> "已暂停 · 只下载播放需要的部分"
                                            card.userRunIntent == UserRunIntent.PAUSE -> "已暂停"
                                            card.downloadBytesPerSecond > 0L -> formatSpeed(card.downloadBytesPerSecond)
                                            else -> "连接节点中"
                                        },
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = when {
                                            completed -> palette.success
                                            card.error != null || card.runBlock != null -> palette.danger
                                            else -> palette.accent
                                        },
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "${if (completed) 100 else pct}%",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        color = palette.inkPrimary,
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { if (completed) 1f else fraction },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(CircleShape),
                                    color = if (completed) palette.success else palette.accent,
                                    trackColor = palette.insetSurface,
                                )
                                Text(
                                    text = "${formatBytes(shownSelectedBytes ?: 0L)} / ${formatBytes(card.selectedBytes)}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkSecondary,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (!completed) {
                                        CompactPillButton(
                                            label = if (card.userRunIntent == UserRunIntent.RUN) "暂停下载" else "继续下载",
                                            icon = if (card.userRunIntent == UserRunIntent.RUN) Icons.Outlined.Pause else Icons.Outlined.Download,
                                            primary = card.userRunIntent == UserRunIntent.PAUSE,
                                            onClick = onToggleRunIntent,
                                        )
                                    }
                                    if (completedCount > 0) {
                                        CompactPillButton(
                                            label = "导出到手机 ($completedCount)",
                                            icon = Icons.Outlined.FolderOpen,
                                            primary = completed,
                                            onClick = onExportAll,
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.insetSurface)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = palette.inkMuted, modifier = Modifier.size(14.dp))
                            Text(
                                text = "私有隔离保存：$storageDirHint · 点「导出到手机」可复制到 Download/BTPlayer/ 供系统文件管理器查看",
                                fontSize = 10.sp,
                                color = palette.inkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (files.isEmpty()) {
                item {
                    EmptyStatePanel(
                        icon = Icons.Outlined.Description,
                        title = "暂无文件列表",
                        subtitle = "请稍候或点击右上角刷新",
                    )
                }
            }

            // Video section
            if (videos.isNotEmpty()) {
                item {
                    Text(
                        text = "视频 (${videos.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.inkPrimary,
                    )
                }
                items(videos, key = { "v_${it.fileIndex}" }) { file ->
                    val name = file.relativePath.substringAfterLast('/')
                    val fileFrac = progressFraction(file.downloadedBytes, file.sizeBytes)
                    BtSectionCard(
                        modifier = Modifier.clickable { onPlayVideo(file.fileIndex, name) },
                        padding = PaddingValues(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(Icons.Outlined.Movie, contentDescription = null, tint = palette.accent, modifier = Modifier.size(22.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = name,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = palette.inkPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${(fileFrac * 100).toInt()}% · ${formatBytes(file.downloadedBytes)} / ${formatBytes(file.sizeBytes)}",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = palette.inkMuted,
                                    )
                                    LinearProgressIndicator(
                                        progress = { if (file.isComplete) 1f else fileFrac },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(CircleShape),
                                        color = if (file.isComplete) palette.success else palette.accent,
                                        trackColor = palette.insetSurface,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CompactPillButton(
                                    label = "播放",
                                    icon = Icons.Outlined.PlayArrow,
                                    primary = true,
                                    onClick = { onPlayVideo(file.fileIndex, name) },
                                )
                                CompactPillButton(
                                    label = "预览",
                                    icon = Icons.Outlined.PhotoLibrary,
                                    onClick = { onPreviewVideo(file.fileIndex) },
                                )
                                Spacer(Modifier.weight(1f))
                                if (file.selectedForDownload) {
                                    CompactPillButton(
                                        label = "移出下载",
                                        icon = Icons.Outlined.RemoveCircleOutline,
                                        onClick = { requestRemoveFile(file) },
                                    )
                                } else {
                                    CompactPillButton(
                                        label = "加入下载",
                                        icon = Icons.Outlined.Download,
                                        onClick = { onAddFileToDownload(file.fileIndex) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Image gallery section (kept right alongside videos from the same torrent!)
            if (images.isNotEmpty()) {
                item {
                    Text(
                        text = "图片 (${images.size}) · 点击放大 · 右上角可移出下载",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.inkPrimary,
                    )
                }
                item {
                    val rows = (images.size + 2) / 3
                    val gridHeight = (rows * 116).dp.coerceAtMost(480.dp)
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(images.size) { idx ->
                            val img = images[idx]
                            val localFile = img.localFilePath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
                            Box(
                                modifier = Modifier
                                    .height(108.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.cardSurface)
                                    .border(1.dp, palette.hairline, RoundedCornerShape(10.dp))
                                    .clickable { onOpenImage(idx) },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (localFile != null && img.isComplete) {
                                    AsyncImage(
                                        model = localFile,
                                        contentDescription = img.relativePath,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.padding(6.dp),
                                    ) {
                                        Icon(Icons.Outlined.Image, contentDescription = null, tint = palette.inkMuted, modifier = Modifier.size(20.dp))
                                        val imgPct = (progressFraction(img.downloadedBytes, img.sizeBytes) * 100).toInt()
                                        Text(
                                            text = if (img.selectedForDownload) "$imgPct%" else "未选下载",
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = palette.inkMuted,
                                        )
                                    }
                                }
                                if (img.selectedForDownload) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(4.dp)
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .background(Color(0x99000000))
                                            .clickable { requestRemoveFile(img) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.RemoveCircleOutline,
                                            contentDescription = "移出下载",
                                            tint = Color.White,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Subtitles & Other files
            if (others.isNotEmpty()) {
                item {
                    Text(
                        text = "字幕与其他 (${others.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.inkPrimary,
                    )
                }
                items(others, key = { "o_${it.fileIndex}" }) { file ->
                    val isSub = file.relativePath.substringAfterLast('.', "").lowercase() in detailSubExts
                    BtSectionCard(padding = PaddingValues(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (isSub) Icons.Outlined.Subtitles else Icons.Outlined.Description,
                                contentDescription = null,
                                tint = palette.inkMuted,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.relativePath,
                                    fontSize = 12.sp,
                                    color = palette.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${formatBytes(file.downloadedBytes)} / ${formatBytes(file.sizeBytes)}",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkMuted,
                                )
                            }
                            if (file.isComplete && !file.localFilePath.isNullOrBlank()) {
                                CompactPillButton(
                                    label = "导出",
                                    icon = Icons.Outlined.Download,
                                    onClick = { onExportFile(file) },
                                )
                            }
                            if (file.selectedForDownload) {
                                CompactPillButton(
                                    label = "移出下载",
                                    icon = Icons.Outlined.RemoveCircleOutline,
                                    onClick = { requestRemoveFile(file) },
                                )
                            } else {
                                CompactPillButton(
                                    label = "加入下载",
                                    icon = Icons.Outlined.Download,
                                    onClick = { onAddFileToDownload(file.fileIndex) },
                                )
                            }
                        }
                    }
                }
            }

            // Collapsed Unselected Files section (strictly separated from selected downloads!)
            if (unselectedFiles.isNotEmpty() && selectedFiles.isNotEmpty()) {
                item {
                    BtSectionCard(padding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showUnselected = !showUnselected },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "未选择下载的文件 (${unselectedFiles.size})",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = palette.inkSecondary,
                                )
                                Text(
                                    text = "已忽略不下载 · 展开后可单独补选加入下载",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkMuted,
                                )
                            }
                            Icon(
                                imageVector = if (showUnselected) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = null,
                                tint = palette.inkMuted,
                            )
                        }
                        if (showUnselected) {
                            Spacer(Modifier.height(10.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                unselectedFiles.forEach { file ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(palette.insetSurface)
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = file.relativePath.substringAfterLast('/'),
                                                fontSize = 12.sp,
                                                color = palette.inkSecondary,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "未选 · ${formatBytes(file.sizeBytes)}",
                                                fontSize = 10.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = palette.inkMuted,
                                            )
                                        }
                                        CompactPillButton(
                                            label = "加入下载",
                                            icon = Icons.Outlined.Download,
                                            onClick = { onAddFileToDownload(file.fileIndex) },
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

    confirmRemoveLastFile?.let { file ->
        val fileName = file.relativePath.substringAfterLast('/')
        AlertDialog(
            onDismissRequest = { confirmRemoveLastFile = null },
            title = { Text("将暂停整个任务") },
            text = {
                Text(
                    text = "「$fileName」是当前任务最后一个已选文件，移出下载将暂停整个任务（已下载数据不会删除，恢复下载时将继续从该文件下载）。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemoveLastFile = null
                        onRemoveFileFromDownload(file.fileIndex)
                    },
                ) { Text("确认暂停") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoveLastFile = null }) { Text("取消") }
            },
        )
    }
}

fun isDetailVideo(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in detailVideoExts
fun isDetailImage(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in detailImageExts
