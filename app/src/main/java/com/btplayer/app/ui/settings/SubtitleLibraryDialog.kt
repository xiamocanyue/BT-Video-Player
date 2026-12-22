package com.btplayer.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.domain.DownloadedSubtitle
import com.btplayer.app.engine.source.SubtitleGroup
import com.btplayer.app.engine.source.SubtitleInventory
import com.btplayer.app.engine.source.SubtitleLibrary
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class Removal(val group: SubtitleGroup, val file: DownloadedSubtitle?)

@Composable
internal fun SubtitleLibraryDialog(library: SubtitleLibrary, dismiss: () -> Unit) {
    val palette = LocalBtPalette.current
    val scope = rememberCoroutineScope()
    var inventory by remember { mutableStateOf<SubtitleInventory?>(null) }
    var pending by remember { mutableStateOf<Removal?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun refresh(removal: Removal? = null) {
        busy = true
        error = null
        try {
            if (removal != null) {
                try {
                    if (!library.remove(removal.group, removal.file)) error = "文件已变更或移除，请核对最新列表。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error = "未能完成删除，请检查存储并核对剩余文件。"
                }
            }
            inventory = library.scan()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            inventory = null
            error = "无法读取字幕目录，请重试。"
        } finally {
            busy = false
        }
    }
    LaunchedEffect(library) { refresh() }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        containerColor = palette.cardSurface,
        title = { Text("已下载字幕") },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val data = inventory
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (data != null) {
                    if (data.incomplete) Text("部分存储不可用，仅统计可访问的字幕。", color = MaterialTheme.colorScheme.error)
                    if (data.count == 0) {
                        Text(if (data.incomplete) "未找到可访问的下载字幕" else "还没有下载过字幕")
                    } else {
                        Text("${data.groups.size} 个视频 · ${data.count} 份 · ${formatBytes(data.bytes)}")
                        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                            data.groups.forEach { group ->
                                item {
                                    HorizontalDivider(color = palette.hairline)
                                    val source = if (group.task == null) "本地" else "BT"
                                    LibraryRow(group.title, "$source · ${group.items.size} 份 · ${formatBytes(group.bytes)}") {
                                        TextButton(enabled = !busy, onClick = { pending = Removal(group, null) }) {
                                            Text("整组删除", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                                items(group.items) { file ->
                                    LibraryRow(file.displayName, formatBytes(file.sizeBytes)) {
                                        IconButton(enabled = !busy, onClick = { pending = Removal(group, file) }) {
                                            Icon(Icons.Outlined.DeleteOutline, "删除 ${file.displayName}")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { scope.launch { refresh() } }) { Text("刷新") } },
        confirmButton = { TextButton(enabled = !busy, onClick = dismiss) { Text("关闭") } },
    )

    pending?.let { request ->
        val group = request.group
        val file = request.file
        AlertDialog(
            onDismissRequest = { pending = null },
            containerColor = palette.cardSurface,
            title = { Text(if (file == null) "删除本视频的全部下载字幕？" else "删除这份字幕？") },
            text = {
                val what = file?.displayName ?: "全部 ${group.items.size} 份下载字幕"
                Text("${group.title}\n$what · ${formatBytes(file?.sizeBytes ?: group.bytes)}\n\n保留视频和本地外挂。删除后，离线加载或更改编码可能需要重新下载。")
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch { refresh(request) }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun LibraryRow(title: String, detail: String, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = LocalBtPalette.current.inkSecondary)
        }
        action()
    }
}
