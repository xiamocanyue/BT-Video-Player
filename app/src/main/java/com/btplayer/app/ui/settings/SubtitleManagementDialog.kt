package com.btplayer.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.data.settings.BtSubtitlePreference
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.engine.source.OPEN_SUBTITLES
import com.btplayer.app.engine.source.SubtitleLibrary
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.player.SubtitleAppearanceDialog
import com.btplayer.app.ui.theme.LocalBtPalette

private enum class SubtitlePage { OVERVIEW, APPEARANCE, SOURCES, DOWNLOADS }

internal fun SubtitleAppearance.styleSummary(): String =
    listOf(color.label, position.label, if (darkBackground) "半透明黑底" else "无底色").joinToString(" · ")

internal fun sourceSummary(providers: Map<String, String>): String = when {
    providers.isEmpty() -> "正在读取字幕源…"
    OPEN_SUBTITLES in providers -> "${providers.size} 个可用源 · OpenSubtitles 已配置"
    else -> "${providers.size} 个可用源 · OpenSubtitles 未配置"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleManagementDialog(
    appearance: SubtitleAppearance,
    preference: BtSubtitlePreference,
    library: SubtitleLibrary,
    providers: Map<String, String>,
    saveAppearance: suspend (SubtitleAppearance) -> Unit,
    selectPreference: (BtSubtitlePreference) -> Unit,
    saveKey: suspend (String) -> Unit,
    dismiss: () -> Unit,
) {
    val palette = LocalBtPalette.current
    var page by remember { mutableStateOf(SubtitlePage.OVERVIEW) }
    val scroll = rememberScrollState()
    when (page) {
        SubtitlePage.APPEARANCE -> SubtitleAppearanceDialog(appearance, saveAppearance) { page = SubtitlePage.OVERVIEW }
        SubtitlePage.SOURCES -> SubtitleSourcesDialog(providers, saveKey) { page = SubtitlePage.OVERVIEW }
        SubtitlePage.DOWNLOADS -> SubtitleLibraryDialog(library) { page = SubtitlePage.OVERVIEW }
        SubtitlePage.OVERVIEW -> AlertDialog(
            onDismissRequest = dismiss,
            containerColor = palette.cardSurface,
            title = { Text("字幕管理") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SubtitleOption("字幕样式", appearance.styleSummary()) { page = SubtitlePage.APPEARANCE }
                    HorizontalDivider(color = palette.hairline)
                    SubtitleOption("已下载字幕", "查看占用空间，按视频或单个文件删除") { page = SubtitlePage.DOWNLOADS }
                    HorizontalDivider(color = palette.hairline)
                    Text("BT 同名字幕优先语言", style = MaterialTheme.typography.titleSmall)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BtSubtitlePreference.entries.forEach { choice ->
                            FilterChipPill(choice.label, preference == choice, { selectPreference(choice) })
                        }
                    }
                    Text("下次播放时生效。选「手动」只加入字幕列表，不自动切换。",
                        style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
                    HorizontalDivider(color = palette.hairline)
                    SubtitleOption("字幕源与 API Key", sourceSummary(providers)) { page = SubtitlePage.SOURCES }
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("完成") } },
        )
    }
}

@Composable
private fun SubtitleOption(title: String, summary: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = LocalBtPalette.current.inkSecondary)
        }
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null)
    }
}
