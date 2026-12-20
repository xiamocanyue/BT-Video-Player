package com.btplayer.app.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.SourcePageHeader
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.launch

internal class BatchMagnetRow(
    val input: MagnetInput,
    val state: TorrentParseState? = null,
    val failed: Boolean = false,
)

@Composable
internal fun BatchMagnetScreen(
    rows: List<BatchMagnetRow>,
    onBack: () -> Unit,
    onChangeLink: () -> Unit,
    onRetryItem: (MagnetInput) -> Unit = {},
    onStopItem: (MagnetInput, String?) -> Unit = { _, _ -> },
    onPreviewFile: (torrentId: String, fileIndex: Int) -> Unit = { _, _ -> },
    onStreamFile: (torrentId: String, fileIndex: Int) -> Unit = { _, _ -> },
    confirm: suspend (List<Pair<String, Set<Int>>>) -> Unit,
) {
    val palette = LocalBtPalette.current
    var selectedTaskIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var fileSelections by remember { mutableStateOf<Map<String, Set<Int>>>(emptyMap()) }
    var expandedTaskIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var initializedTaskIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var committing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val readyRows = rows.mapNotNull { it.state as? TorrentParseState.Ready }
    // Auto-populate default file selections and expand newly ready tasks just like single-magnet parsing.
    LaunchedEffect(readyRows.map { it.torrentId }) {
        val newlyReady = readyRows.filter { it.torrentId !in initializedTaskIds }
        if (newlyReady.isNotEmpty()) {
            val addedSelections = newlyReady.associate { it.torrentId to defaultSelectFiles(it.files) }
            fileSelections = fileSelections + addedSelections
            // Expand the first ready task automatically (or all when batch is small <= 5).
            val autoExpand = if (rows.size <= 5) newlyReady.map { it.torrentId } else {
                if (expandedTaskIds.isEmpty()) listOf(newlyReady.first().torrentId) else emptyList()
            }
            expandedTaskIds = expandedTaskIds + autoExpand
            selectedTaskIds = (selectedTaskIds + newlyReady.map { it.torrentId }).distinct()
            initializedTaskIds = initializedTaskIds + newlyReady.map { it.torrentId }
        }
    }

    val failedCount = rows.count { it.failed || it.state is TorrentParseState.Failed }
    val activeCount = rows.size - readyRows.size - failedCount
    val doneCount = readyRows.size + failedCount
    val chosenTasks = readyRows.mapNotNull { ready ->
        if (ready.torrentId !in selectedTaskIds) return@mapNotNull null
        val files = fileSelections[ready.torrentId] ?: defaultSelectFiles(ready.files)
        if (files.isEmpty()) null else ready to files
    }
    val chosenFileCount = chosenTasks.sumOf { it.second.size }
    val chosenBytes = chosenTasks.sumOf { (ready, indices) ->
        ready.files.filter { !it.isPadding && it.fileIndex in indices }.sumOf { it.sizeBytes }
    }
    val allReadySelected = readyRows.isNotEmpty() && readyRows.all { it.torrentId in selectedTaskIds }

    Column(
        Modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding(),
    ) {
        SourcePageHeader("批量解析磁力", onBack) {
            TextButton(onClick = onChangeLink, enabled = !committing) { Text("换链接") }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "已就绪 ${readyRows.size}/${rows.size}" +
                        (if (activeCount > 0) " · 并行解析中 $activeCount" else "") +
                        (if (failedCount > 0) " · 失败 $failedCount" else ""),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (readyRows.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            selectedTaskIds = if (allReadySelected) emptyList() else readyRows.map { it.torrentId }
                        },
                        enabled = !committing,
                    ) { Text(if (allReadySelected) "清空任务" else "全选已就绪") }
                }
            }
            LinearProgressIndicator(
                progress = { if (rows.isEmpty()) 0f else doneCount.toFloat() / rows.size },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(rows) { index, row ->
                val ready = row.state as? TorrentParseState.Ready
                val resolving = row.state as? TorrentParseState.Resolving
                val failedState = row.state as? TorrentParseState.Failed
                val isFailed = row.failed || failedState != null
                BtSectionCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Card Header: Task Checkbox + Title + Expand/Collapse
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Checkbox(
                                checked = ready != null && ready.torrentId in selectedTaskIds,
                                onCheckedChange = { checked ->
                                    if (ready != null) {
                                        selectedTaskIds = if (checked) {
                                            (selectedTaskIds + ready.torrentId).distinct()
                                        } else {
                                            selectedTaskIds - ready.torrentId
                                        }
                                    }
                                },
                                enabled = ready != null && !committing,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val title = ready?.files?.firstOrNull { !it.isPadding }?.relativePath
                                    ?: row.input.temporaryTitle ?: "任务 ${index + 1}"
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = palette.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (ready != null) {
                                    val selectableFiles = ready.files.filterNot { it.isPadding }
                                    val selectedForTask = fileSelections[ready.torrentId] ?: defaultSelectFiles(ready.files)
                                    val selectedSize = selectableFiles
                                        .filter { it.fileIndex in selectedForTask }
                                        .sumOf { it.sizeBytes }
                                    Text(
                                        text = "已选 ${selectedForTask.size}/${selectableFiles.size} 个文件 · ${formatBytes(selectedSize)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkMuted,
                                    )
                                } else if (row.state == null && !row.failed) {
                                    Text(
                                        text = "排队等待并发槽（最多 4 路同时解析）…",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkMuted,
                                    )
                                }
                            }
                            if (ready != null) {
                                val expanded = ready.torrentId in expandedTaskIds
                                IconButton(
                                    onClick = {
                                        expandedTaskIds = if (expanded) {
                                            expandedTaskIds - ready.torrentId
                                        } else {
                                            expandedTaskIds + ready.torrentId
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                        contentDescription = if (expanded) "收起文件" else "展开文件",
                                        tint = palette.inkSecondary,
                                    )
                                }
                            }
                        }

                        // Full Diagnostics Card (matching ParseTorrentScreen 1:1)
                        when {
                            resolving != null -> {
                                val diag = resolving.diagnostics
                                ParseDiagnosticsCard(
                                    diagnostics = diag,
                                    loading = true,
                                    errorText = null,
                                )
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                Text(
                                    text = if (diag.stillSearching) {
                                        "后台继续搜索中（最长 3 分钟），可随时停止此项"
                                    } else {
                                        "仅拉取文件目录，不会提前消耗视频流量"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkMuted,
                                )
                                if (diag.canStop) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        CompactPillButton(
                                            label = "停止此项",
                                            icon = Icons.Outlined.Close,
                                            onClick = { onStopItem(row.input, diag.torrentId) },
                                        )
                                    }
                                }
                            }

                            failedState != null -> {
                                ParseDiagnosticsCard(
                                    diagnostics = failedState.diagnostics,
                                    loading = false,
                                    errorText = failedState.error.message ?: "解析失败（${failedState.error.code}）",
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CompactPillButton(
                                        label = "继续重试",
                                        icon = Icons.Outlined.Refresh,
                                        primary = true,
                                        onClick = { onRetryItem(row.input) },
                                    )
                                }
                            }

                            row.failed -> {
                                Text(
                                    text = "解析失败",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.danger,
                                )
                                CompactPillButton(
                                    label = "继续重试",
                                    icon = Icons.Outlined.Refresh,
                                    primary = true,
                                    onClick = { onRetryItem(row.input) },
                                )
                            }

                            ready != null -> {
                                val selectableFiles = remember(ready.files) { ready.files.filterNot { it.isPadding } }
                                val selectedForTask = fileSelections[ready.torrentId] ?: defaultSelectFiles(ready.files)
                                val videoIndices = remember(selectableFiles) {
                                    selectableFiles.filter { isVideo(it.relativePath) }.map { it.fileIndex }.toSet()
                                }
                                val imageIndices = remember(selectableFiles) {
                                    selectableFiles.filter { isImage(it.relativePath) }.map { it.fileIndex }.toSet()
                                }
                                val primaryVideoIndex = remember(selectableFiles, selectedForTask) {
                                    selectableFiles.firstOrNull { it.fileIndex in selectedForTask && isVideo(it.relativePath) }?.fileIndex
                                        ?: selectableFiles.firstOrNull { isVideo(it.relativePath) }?.fileIndex
                                }
                                val expanded = ready.torrentId in expandedTaskIds

                                ParseDiagnosticsCard(
                                    diagnostics = ready.diagnostics,
                                    loading = false,
                                    errorText = null,
                                    isPrivate = ready.isPrivate,
                                )

                                // Quick actions for this torrent: Preview, Stream, Expand/Collapse file list
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (primaryVideoIndex != null) {
                                        CompactPillButton(
                                            label = "预览",
                                            icon = Icons.Outlined.PhotoLibrary,
                                            onClick = { onPreviewFile(ready.torrentId, primaryVideoIndex) },
                                        )
                                        CompactPillButton(
                                            label = "边下边播",
                                            icon = Icons.Outlined.PlayArrow,
                                            onClick = { onStreamFile(ready.torrentId, primaryVideoIndex) },
                                        )
                                    }
                                    Spacer(Modifier.weight(1f))
                                    TextButton(
                                        onClick = {
                                            expandedTaskIds = if (expanded) {
                                                expandedTaskIds - ready.torrentId
                                            } else {
                                                expandedTaskIds + ready.torrentId
                                            }
                                        },
                                    ) {
                                        Text(if (expanded) "收起文件 (${selectableFiles.size})" else "查看文件 (${selectableFiles.size})")
                                    }
                                }

                                if (expanded) {
                                    fun updateTaskFiles(next: Set<Int>) {
                                        fileSelections = fileSelections + (ready.torrentId to next)
                                        selectedTaskIds = if (next.isNotEmpty()) {
                                            (selectedTaskIds + ready.torrentId).distinct()
                                        } else {
                                            selectedTaskIds - ready.torrentId
                                        }
                                    }

                                    LazyRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        item {
                                            val allSelected = selectableFiles.isNotEmpty() && selectedForTask.size == selectableFiles.size
                                            FilterChipPill(
                                                label = "全选",
                                                selected = allSelected,
                                                badgeCount = selectableFiles.size,
                                                onClick = {
                                                    updateTaskFiles(
                                                        if (allSelected) emptySet()
                                                        else selectableFiles.map { it.fileIndex }.toSet(),
                                                    )
                                                },
                                            )
                                        }
                                        if (videoIndices.isNotEmpty()) {
                                            item {
                                                FilterChipPill(
                                                    label = "仅选视频",
                                                    selected = selectedForTask == videoIndices,
                                                    badgeCount = videoIndices.size,
                                                    onClick = { updateTaskFiles(videoIndices) },
                                                )
                                            }
                                        }
                                        if (imageIndices.isNotEmpty()) {
                                            item {
                                                FilterChipPill(
                                                    label = "仅选图片",
                                                    selected = selectedForTask == imageIndices,
                                                    badgeCount = imageIndices.size,
                                                    onClick = { updateTaskFiles(imageIndices) },
                                                )
                                            }
                                        }
                                        item {
                                            FilterChipPill(
                                                label = "清空",
                                                selected = selectedForTask.isEmpty(),
                                                onClick = { updateTaskFiles(emptySet()) },
                                            )
                                        }
                                    }

                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        selectableFiles.forEach { file ->
                                            val checked = file.fileIndex in selectedForTask
                                            val kindIcon = when {
                                                isVideo(file.relativePath) -> Icons.Outlined.Movie
                                                isImage(file.relativePath) -> Icons.Outlined.Image
                                                isSubtitle(file.relativePath) -> Icons.Outlined.Subtitles
                                                else -> Icons.Outlined.Description
                                            }
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(if (checked) palette.accentTint else palette.insetSurface)
                                                    .border(
                                                        width = 1.dp,
                                                        color = if (checked) palette.accent else palette.hairline,
                                                        shape = RoundedCornerShape(10.dp),
                                                    )
                                                    .clickable(enabled = !committing) {
                                                        val next = if (checked) {
                                                            selectedForTask - file.fileIndex
                                                        } else {
                                                            selectedForTask + file.fileIndex
                                                        }
                                                        updateTaskFiles(next)
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Checkbox(checked = checked, onCheckedChange = null)
                                                Icon(
                                                    imageVector = kindIcon,
                                                    contentDescription = null,
                                                    tint = if (checked) palette.accent else palette.inkMuted,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text(
                                                        text = file.relativePath,
                                                        fontSize = 12.sp,
                                                        fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                                                        color = palette.inkPrimary,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = formatBytes(file.sizeBytes),
                                                        fontSize = 10.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = palette.inkMuted,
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
        }

        Surface(
            color = palette.cardSurface,
            border = BorderStroke(1.dp, palette.hairline),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CompactPillButton(
                    label = when {
                        chosenTasks.isEmpty() -> "请选择要下载的任务"
                        activeCount > 0 -> "先加入已选 · ${chosenTasks.size} 项（${chosenFileCount} 文件 · ${formatBytes(chosenBytes)}）"
                        else -> "加入下载 · ${chosenTasks.size} 项（${chosenFileCount} 文件 · ${formatBytes(chosenBytes)}）"
                    },
                    icon = Icons.Outlined.Download,
                    primary = chosenTasks.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (chosenTasks.isEmpty() || committing) return@CompactPillButton
                        scope.launch {
                            committing = true
                            try {
                                confirm(chosenTasks.map { (ready, indices) -> ready.torrentId to indices })
                                val remainingIds = rows.mapNotNull { (it.state as? TorrentParseState.Ready)?.torrentId }.toSet()
                                selectedTaskIds = selectedTaskIds.filter { it in remainingIds }
                            } finally {
                                committing = false
                            }
                        }
                    },
                )
            }
        }
    }
}
