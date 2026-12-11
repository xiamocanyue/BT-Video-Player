package com.btplayer.app.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.SourcePageHeader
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
    confirm: suspend (List<TorrentParseState.Ready>) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var committing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val readyRows = rows.mapNotNull { it.state as? TorrentParseState.Ready }
    val chosen = readyRows.filter { it.torrentId in selected }
    Column(Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg)
        .statusBarsPadding().navigationBarsPadding()) {
        SourcePageHeader("批量解析磁力", onBack) {
            TextButton(onClick = onChangeLink, enabled = !committing) { Text("换链接") }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(rows) { index, row ->
                val ready = row.state as? TorrentParseState.Ready
                BtSectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = ready != null && ready.torrentId in selected,
                            onCheckedChange = { checked ->
                                if (ready != null) selected =
                                    if (checked) selected + ready.torrentId else selected - ready.torrentId
                            },
                            enabled = ready != null && !committing,
                        )
                        Column(Modifier.weight(1f)) {
                            val title = ready?.files?.firstOrNull { !it.isPadding }?.relativePath
                                ?: row.input.temporaryTitle ?: "任务 ${index + 1}"
                            Text(title, style = MaterialTheme.typography.titleSmall)
                            val status = when {
                                row.failed -> "解析失败"
                                ready != null -> "共 ${ready.files.count { !it.isPadding }} 个文件"
                                row.state is TorrentParseState.Failed -> row.state.error.message ?: "解析失败"
                                row.state is TorrentParseState.Resolving -> "正在获取元数据"
                                else -> "等待解析"
                            }
                            Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        val complete = rows.all { it.failed || it.state is TorrentParseState.Ready || it.state is TorrentParseState.Failed }
        Button(
            onClick = {
                scope.launch {
                    committing = true
                    try { confirm(chosen) } finally { committing = false }
                }
            },
            enabled = complete && chosen.isNotEmpty() && !committing,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) { Text("加入下载 · ${chosen.size} 项") }
    }
}
