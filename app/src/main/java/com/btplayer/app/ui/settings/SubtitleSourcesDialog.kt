package com.btplayer.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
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
        title = { Text("字幕源与 API Key") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Subtitles.website · 免 Key", style = MaterialTheme.typography.titleSmall)
                Text("本应用使用访客额度，每天 10 次 API 请求，按 UTC 零点重置。搜索和下载都会发送请求。",
                    style = MaterialTheme.typography.bodySmall)
                SourceLink("查看官方额度说明", "https://www.subtitles.website/docs/")
                HorizontalDivider(color = palette.hairline)
                Text(if (configured) "OpenSubtitles · 已启用" else "OpenSubtitles · 未配置",
                    style = MaterialTheme.typography.titleSmall)
                Text("需要 API Key。免费接口每个 IP 每秒最多 5 次请求。本应用未登录字幕账号，下载另受匿名每日额度限制。",
                    style = MaterialTheme.typography.bodySmall)
                Text("登录官网，在 API Consumers 中选择已注册的应用或注册应用，复制 API Key 后粘贴到下方。",
                    style = MaterialTheme.typography.bodySmall)
                SourceLink("打开 OpenSubtitles 官方申请页", "https://www.opensubtitles.com/en/consumers")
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

@Composable
private fun SourceLink(label: String, url: String) {
    val handler = LocalUriHandler.current
    var failed by remember { mutableStateOf(false) }
    TextButton(onClick = {
        try {
            handler.openUri(url)
            failed = false
        } catch (_: IllegalArgumentException) {
            failed = true
        }
    }) { Text(label) }
    if (failed) Text("无法打开浏览器，请访问 $url", style = MaterialTheme.typography.bodySmall)
}
