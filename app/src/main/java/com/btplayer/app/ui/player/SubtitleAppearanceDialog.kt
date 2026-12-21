package com.btplayer.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleColor
import com.btplayer.app.data.settings.SubtitlePosition
import com.btplayer.app.data.settings.SubtitleRenderStyle
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BoxScope.StyledSubtitle(
    text: String,
    appearance: SubtitleRenderStyle,
    scale: Float,
    preview: Boolean = false,
) {
    Box(
        modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
            .fillMaxHeight(appearance.positionPercent / 100f),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Text(
            text, color = Color(appearance.color.argb), fontSize = (18 * scale).sp,
            lineHeight = (23 * scale).sp, textAlign = TextAlign.Center,
            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 5f)),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = if (preview) 10.dp else 36.dp)
                .background(if (appearance.darkBackground) Color(0xB8000000) else Color.Transparent, RoundedCornerShape(4.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleAppearanceDialog(
    current: SubtitleAppearance,
    save: suspend (SubtitleAppearance) -> Unit,
    dismiss: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(current) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        containerColor = palette.cardSurface,
        title = { Text("字幕样式", color = palette.inkPrimary) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.fillMaxWidth().height(112.dp).background(
                        Brush.linearGradient(listOf(Color(0xFF203455), Color(0xFF658C9E), Color(0xFF33445A))),
                        RoundedCornerShape(12.dp),
                    ),
                ) { StyledSubtitle("字幕效果预览", draft.renderStyle(), 1f, preview = true) }
                Text("文字颜色", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitleColor.entries.forEach { color ->
                        FilterChipPill(color.label, color == draft.color, onClick = {
                            if (!saving) draft = draft.copy(color = color)
                        })
                    }
                }
                Text("字幕位置", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitlePosition.entries.forEach { position ->
                        FilterChipPill(position.label, position == draft.position, onClick = {
                            if (!saving) draft = draft.copy(position = position)
                        })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("半透明黑底", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(checked = draft.darkBackground, enabled = !saving,
                        onCheckedChange = { draft = draft.copy(darkBackground = it) })
                }
                Text("应用到所有视频。ASS 等自带样式的字幕可能保留原有颜色和排版。",
                    color = palette.inkSecondary, style = MaterialTheme.typography.bodySmall)
                if (failed) Text("保存失败，请重试", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { draft = SubtitleAppearance() }) { Text("恢复默认") }
            TextButton(enabled = !saving, onClick = dismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                failed = false
                scope.launch {
                    try {
                        save(draft)
                        dismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            }) { Text(if (saving) "保存中…" else "应用") }
        },
    )
}
