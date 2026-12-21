package com.btplayer.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.btplayer.app.engine.source.OPEN_SUBTITLES
import com.btplayer.app.engine.source.WEBSITE
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SubtitleSourcesDialog(
    providers: Map<String, String>,
    saveKey: suspend (String) -> Unit,
    dismiss: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val scope = rememberCoroutineScope()
    val configured = OPEN_SUBTITLES in providers
    var key by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    fun save(value: String) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                saveKey(value)
                dismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                saving = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        containerColor = palette.cardSurface,
        title = { Text("字幕源管理") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Subtitles.website", style = MaterialTheme.typography.titleSmall)
                Text("无需密钥，访客有每日限额。仅在点击搜索时向选中的源发送关键词。")
                HorizontalDivider(color = palette.hairline)
                Text(if (configured) "OpenSubtitles · 已启用" else "OpenSubtitles · 未配置",
                    style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it.take(256); error = false },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !saving,
                    singleLine = true,
                    label = { Text(if (configured) "替换 API Key" else "API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    isError = error,
                )
                if (error) Text("保存失败，请检查密钥格式", color = MaterialTheme.colorScheme.error)
                Text("使用自己的 API Key。密钥保存在本机应用内，只发给 OpenSubtitles 接口。",
                    style = MaterialTheme.typography.bodySmall)
                if (configured) TextButton(enabled = !saving, onClick = { save("") }) { Text("清除密钥并停用") }
                HorizontalDivider(color = palette.hairline)
                Text("订阅字幕源", style = MaterialTheme.typography.titleSmall)
                Text(providers.filterKeys { it != WEBSITE && it != OPEN_SUBTITLES }.values.joinToString("、")
                    .ifBlank { "暂无。可在「源规则与域名」中添加或启用字幕规则。" })
            }
        },
        confirmButton = {
            TextButton(onClick = { save(key) }, enabled = !saving && key.isNotBlank()) { Text("保存密钥") }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !saving) { Text("关闭") } },
    )
}
