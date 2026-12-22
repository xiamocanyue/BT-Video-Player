package com.btplayer.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.domain.XUNLEI
import com.btplayer.app.engine.source.SUBTITLE_CAT
import com.btplayer.app.ui.theme.LocalBtPalette

@Composable
internal fun SubtitleSourcesDialog(providers: Map<String, String>, dismiss: () -> Unit) {
    val palette = LocalBtPalette.current
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = palette.cardSurface,
        title = { Text("字幕源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("迅雷字幕、SubtitleCat · 免密钥", style = MaterialTheme.typography.titleSmall)
                Text("搜索时会发送片名或番号。视频时长仅在本机用于排序。SubtitleCat 仅列出现成字幕，遇到网站验证时自动跳过。", style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(color = palette.hairline)
                Text("订阅字幕源", style = MaterialTheme.typography.titleSmall)
                Text(providers.filterKeys { it != XUNLEI && it != SUBTITLE_CAT }.values.joinToString("、")
                    .ifBlank { "暂无。可在「源规则与域名」中添加或启用字幕规则。" })
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
    )
}
