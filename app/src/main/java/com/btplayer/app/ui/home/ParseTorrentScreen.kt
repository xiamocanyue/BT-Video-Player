package com.btplayer.app.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.model.ParseDiagnostics
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.EmptyStatePanel
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.theme.LocalBtPalette

private val videoExts = setOf("mp4", "mkv", "avi", "mov", "wmv", "ts", "m2ts", "flv", "webm", "m4v")
private val imageExts = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
private val subtitleExts = setOf("srt", "ass", "ssa", "vtt", "sub")
private const val AD_MIN_VIDEO_BYTES = 20L * 1024 * 1024

enum class ParseAction { DOWNLOAD, STREAM, PREVIEW }

@Composable
fun ParseTorrentScreen(
    initialMagnetText: String,
    parseState: TorrentParseState?,
    onBack: () -> Unit,
    onChangeLink: () -> Unit,
    onRetryParse: () -> Unit = {},
    onStopParse: () -> Unit = {},
    onStartParseMagnet: (String) -> Unit,
    onPickTorrentFile: () -> Unit,
    onPreviewFile: (torrentId: String, fileIndex: Int) -> Unit,
    onStreamFile: (torrentId: String, fileIndex: Int) -> Unit,
    onPinDownload: (torrentId: String, selectedIndices: Set<Int>) -> Unit,
    modifier: Modifier = Modifier,
    requestedAction: ParseAction? = null,
    onConsumeRequestedAction: () -> Boolean = { false },
    temporaryTitle: String? = null,
) {
    val palette = LocalBtPalette.current
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var magnetInput by remember(initialMagnetText) { mutableStateOf(initialMagnetText) }
    var showInputPanel by remember { mutableStateOf(parseState == null) }
    var selectedIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }

    LaunchedEffect(parseState) {
        when (parseState) {
            is TorrentParseState.Resolving -> showInputPanel = false
            is TorrentParseState.Ready -> {
                showInputPanel = false
                selectedIndices = defaultSelectFiles(parseState.files)
            }
            is TorrentParseState.Failed -> showInputPanel = true
            null -> showInputPanel = true
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding(),
    ) {
        // Top App Bar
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
                    text = if (parseState is TorrentParseState.Ready) "选择下载文件" else "解析磁力 / .torrent",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.inkPrimary,
                    maxLines = 1,
                )
                if (parseState is TorrentParseState.Resolving && temporaryTitle != null) {
                    Text(temporaryTitle, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
                if (parseState is TorrentParseState.Ready) {
                    val selectable = parseState.files.count { !it.isPadding }
                    Text(
                        text = "共 $selectable 个文件 · 同种子内视频与图片统一保存",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                        maxLines = 1,
                    )
                }
            }
            if (!showInputPanel) {
                CompactPillButton(
                    label = "换链接",
                    icon = Icons.Outlined.Edit,
                    onClick = {
                        onChangeLink()
                        showInputPanel = true
                    },
                )
            }
        }

        // Collapsible Input Box (auto-hides once user starts parsing so the file tree owns the whole screen)
        if (showInputPanel) {
            BtSectionCard(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                OutlinedTextField(
                    value = magnetInput,
                    onValueChange = { magnetInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("粘贴 magnet:?xt=urn:btih:... 磁力链接", fontSize = 13.sp) },
                    minLines = 2,
                    maxLines = 4,
                    shape = RoundedCornerShape(12.dp),
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactPillButton(
                        label = "粘贴",
                        icon = Icons.Outlined.ContentPaste,
                        onClick = { scope.launch {
                            val text = clipboard.getClipEntry()?.clipData?.getItemAt(0)?.coerceToText(context)
                            text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                magnetInput = it
                                if (extractMagnetInputs(it).size > 1) onStartParseMagnet(it)
                            }
                        } },
                    )
                    CompactPillButton(
                        label = "导入 .torrent",
                        icon = Icons.Outlined.FolderOpen,
                        onClick = onPickTorrentFile,
                    )
                    Spacer(Modifier.weight(1f))
                    CompactPillButton(
                        label = "开始解析",
                        icon = Icons.Outlined.Search,
                        primary = true,
                        onClick = {
                            if (magnetInput.isNotBlank()) {
                                showInputPanel = false
                                onStartParseMagnet(magnetInput.trim())
                            }
                        },
                    )
                }
            }
        }

        // Main Body: Diagnostics + Full-Screen Smooth File Tree
        when (parseState) {
            null -> {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    EmptyStatePanel(
                        icon = Icons.Outlined.Search,
                        title = "等待输入磁力或种子文件",
                        subtitle = "粘贴磁力链后点击「开始解析」，输入框会自动收起并在全屏展示文件树，滑动无冲突",
                    )
                }
            }

            is TorrentParseState.Resolving -> {
                val diag = parseState.diagnostics
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ParseDiagnosticsCard(
                        diagnostics = diag,
                        loading = true,
                        errorText = null,
                    )
                    BtSectionCard {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = palette.accent,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = if (diag.stillSearching) {
                                        "仍在搜索，已发现 ${diag.discoveredPeers} 个 Peer"
                                    } else {
                                        "正在从 DHT 与公共 Tracker 获取种子元数据..."
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = palette.inkPrimary,
                                )
                                Text(
                                    text = if (diag.stillSearching) {
                                        "后台继续搜索中（最长 3 分钟），可随时点击停止或直接导入 .torrent"
                                    } else {
                                        "仅拉取文件目录，不会提前消耗视频流量"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkMuted,
                                )
                            }
                        }
                        if (diag.canStop) {
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CompactPillButton(
                                    label = "停止搜索",
                                    icon = Icons.Outlined.Close,
                                    primary = diag.stillSearching,
                                    onClick = onStopParse,
                                )
                                CompactPillButton(
                                    label = "导入 .torrent",
                                    icon = Icons.Outlined.FolderOpen,
                                    onClick = onPickTorrentFile,
                                )
                            }
                        }
                    }
                }
            }

            is TorrentParseState.Failed -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ParseDiagnosticsCard(
                        diagnostics = parseState.diagnostics,
                        loading = false,
                        errorText = parseState.error.message ?: "解析失败（${parseState.error.code}）",
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CompactPillButton(
                            label = "继续重试",
                            icon = Icons.Outlined.Refresh,
                            primary = true,
                            onClick = {
                                showInputPanel = false
                                onRetryParse()
                            },
                        )
                        CompactPillButton(
                            label = "导入 .torrent",
                            icon = Icons.Outlined.FolderOpen,
                            onClick = onPickTorrentFile,
                        )
                    }
                }
            }

            is TorrentParseState.Ready -> {
                val selectableFiles = remember(parseState.files) { parseState.files.filterNot { it.isPadding } }
                val videoIndices = remember(selectableFiles) {
                    selectableFiles.filter { isVideo(it.relativePath) }.map { it.fileIndex }.toSet()
                }
                val imageIndices = remember(selectableFiles) {
                    selectableFiles.filter { isImage(it.relativePath) }.map { it.fileIndex }.toSet()
                }
                val selectedBytes = remember(selectableFiles, selectedIndices) {
                    selectableFiles.filter { it.fileIndex in selectedIndices }.sumOf { it.sizeBytes }
                }
                val primaryVideoIndex = remember(selectableFiles, selectedIndices) {
                    selectableFiles.firstOrNull { it.fileIndex in selectedIndices && isVideo(it.relativePath) }?.fileIndex
                        ?: selectableFiles.firstOrNull { isVideo(it.relativePath) }?.fileIndex
                }
                LaunchedEffect(parseState.torrentId, requestedAction) {
                    if (requestedAction == null) return@LaunchedEffect
                    if (!onConsumeRequestedAction()) return@LaunchedEffect
                    val preferred = defaultSelectFiles(parseState.files)
                    val video = selectableFiles.firstOrNull { it.fileIndex in preferred && isVideo(it.relativePath) }
                        ?: selectableFiles.firstOrNull { isVideo(it.relativePath) }
                    if (video != null) when (requestedAction) {
                        ParseAction.STREAM -> onStreamFile(parseState.torrentId, video.fileIndex)
                        ParseAction.PREVIEW -> onPreviewFile(parseState.torrentId, video.fileIndex)
                        ParseAction.DOWNLOAD -> Unit
                    }
                }

                // Compact Diagnostics + Quick Selection Chips
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ParseDiagnosticsCard(
                        diagnostics = parseState.diagnostics,
                        loading = false,
                        errorText = null,
                        isPrivate = parseState.isPrivate,
                    )

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        item {
                            val allSelected = selectableFiles.isNotEmpty() && selectedIndices.size == selectableFiles.size
                            FilterChipPill(
                                label = "全选",
                                selected = allSelected,
                                badgeCount = selectableFiles.size,
                                onClick = {
                                    selectedIndices = if (allSelected) emptySet() else selectableFiles.map { it.fileIndex }.toSet()
                                },
                            )
                        }
                        if (videoIndices.isNotEmpty()) {
                            item {
                                FilterChipPill(
                                    label = "仅选视频",
                                    selected = selectedIndices == videoIndices,
                                    badgeCount = videoIndices.size,
                                    onClick = { selectedIndices = videoIndices },
                                )
                            }
                        }
                        if (imageIndices.isNotEmpty()) {
                            item {
                                FilterChipPill(
                                    label = "仅选图片",
                                    selected = selectedIndices == imageIndices,
                                    badgeCount = imageIndices.size,
                                    onClick = { selectedIndices = imageIndices },
                                )
                            }
                        }
                        item {
                            FilterChipPill(
                                label = "清空",
                                selected = selectedIndices.isEmpty(),
                                onClick = { selectedIndices = emptySet() },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "已选 ${selectedIndices.size}/${selectableFiles.size} 项（点击整行切换）",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                        Text(
                            text = formatBytes(selectedBytes),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            color = palette.accent,
                        )
                    }
                }

                // Full-screen Smooth File Tree (No BottomSheet gesture conflict!)
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(selectableFiles, key = { it.fileIndex }) { file ->
                        val checked = file.fileIndex in selectedIndices
                        val kindIcon = when {
                            isVideo(file.relativePath) -> Icons.Outlined.Movie
                            isImage(file.relativePath) -> Icons.Outlined.Image
                            isSubtitle(file.relativePath) -> Icons.Outlined.Subtitles
                            else -> Icons.Outlined.Description
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (checked) palette.accentTint else palette.cardSurface)
                                .border(
                                    width = 1.dp,
                                    color = if (checked) palette.accent else palette.hairline,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .clickable {
                                    selectedIndices = if (checked) {
                                        selectedIndices - file.fileIndex
                                    } else {
                                        selectedIndices + file.fileIndex
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            // Visual-only checkbox (onCheckedChange = null) so tapping ANYWHERE on the row toggles cleanly
                            Checkbox(
                                checked = checked,
                                onCheckedChange = null,
                            )
                            Icon(
                                imageVector = kindIcon,
                                contentDescription = null,
                                tint = if (checked) palette.accent else palette.inkMuted,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = file.relativePath,
                                    fontSize = 13.sp,
                                    fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                                    color = palette.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = formatBytes(file.sizeBytes),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkMuted,
                                )
                            }
                        }
                    }
                }

                // Bottom Sticky Action Bar
                Surface(
                    color = palette.cardSurface,
                    border = BorderStroke(1.dp, palette.hairline),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (primaryVideoIndex != null) {
                            CompactPillButton(
                                label = "预览",
                                icon = Icons.Outlined.PhotoLibrary,
                                onClick = { onPreviewFile(parseState.torrentId, primaryVideoIndex) },
                            )
                            CompactPillButton(
                                label = "边下边播",
                                icon = Icons.Outlined.PlayArrow,
                                onClick = { onStreamFile(parseState.torrentId, primaryVideoIndex) },
                            )
                        }
                        CompactPillButton(
                            label = if (selectedIndices.isNotEmpty()) "下载 (${selectedIndices.size})" else "请选择文件",
                            icon = Icons.Outlined.Download,
                            primary = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (selectedIndices.isNotEmpty()) {
                                    onPinDownload(parseState.torrentId, selectedIndices)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ParseDiagnosticsCard(
    diagnostics: ParseDiagnostics,
    loading: Boolean,
    errorText: String?,
    isPrivate: Boolean = false,
) {
    val palette = LocalBtPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.insetSurface)
            .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = palette.accent)
            }
            Text(
                text = when {
                    errorText != null -> errorText
                    loading && diagnostics.stillSearching ->
                        "仍在搜索，已发现 ${diagnostics.discoveredPeers} 个 Peer（${diagnostics.elapsedMs / 1000}s）"
                    loading -> "正在拉取元数据（${diagnostics.elapsedMs / 1000}s）"
                    else -> buildString {
                        append("元数据已就绪")
                        if (diagnostics.fromPublicCache) append(" · 公共缓存")
                        if (isPrivate) append(" · 私有种子")
                    }
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (errorText != null) palette.danger else palette.inkPrimary,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricPill("DHT", diagnostics.dhtNodes?.toString() ?: "—")
            MetricPill("Tracker", "${diagnostics.trackerSuccesses}✓/${diagnostics.trackerFailures}✗")
            MetricPill("Peer", "${diagnostics.connectedPeers}/${diagnostics.discoveredPeers}")
        }
        if (!diagnostics.hint.isNullOrBlank()) {
            Text(text = diagnostics.hint, fontSize = 11.sp, color = palette.inkSecondary)
        }
        if (errorText != null && diagnostics.dhtNodes == 0) {
            Text(
                text = "提示：当前 DHT 节点为 0（常见于 VPN/代理未开启 UDP 转发或弱网环境），可尝试关闭代理、切换网络后点「继续重试」，或直接导入 .torrent 文件。",
                fontSize = 11.sp,
                color = palette.warning,
            )
        }
    }
}

@Composable
private fun MetricPill(label: String, value: String) {
    val palette = LocalBtPalette.current
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(palette.cardSurface)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 10.sp, color = palette.inkMuted)
        Text(
            text = value,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            color = palette.inkPrimary,
        )
    }
}

internal fun isVideo(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in videoExts
internal fun isImage(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in imageExts
internal fun isSubtitle(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in subtitleExts

internal fun defaultSelectFiles(files: List<TorrentFileLayout>): Set<Int> {
    val nonPadding = files.filterNot { it.isPadding }
    val largeVideos = nonPadding.filter { isVideo(it.relativePath) && it.sizeBytes >= AD_MIN_VIDEO_BYTES }
    val images = nonPadding.filter { isImage(it.relativePath) }
    val subtitles = nonPadding.filter { isSubtitle(it.relativePath) }
    // Keep main videos + associated images + subtitles together in the same torrent folder by default!
    if (largeVideos.isNotEmpty()) {
        return (largeVideos + images + subtitles).map { it.fileIndex }.toSet()
    }
    val anyVideos = nonPadding.filter { isVideo(it.relativePath) }
    if (anyVideos.isNotEmpty()) {
        return (anyVideos + images + subtitles).map { it.fileIndex }.toSet()
    }
    if (images.isNotEmpty()) return images.map { it.fileIndex }.toSet()
    return nonPadding.map { it.fileIndex }.toSet()
}
