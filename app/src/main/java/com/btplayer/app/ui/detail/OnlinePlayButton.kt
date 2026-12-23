package com.btplayer.app.ui.detail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.engine.source.OnlineSource
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
internal fun OnlinePlayButton(
    configuration: Pair<String, String>,
    save: suspend (String, String) -> Unit,
    play: (OnlineSource) -> Unit,
) {
    val source = remember(configuration) { OnlineSource.parse(configuration.first, configuration.second) }
    var editing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { if (source == null) editing = true else play(source) },
            modifier = Modifier.weight(1f)) { Text("在线播放") }
        OutlinedButton(onClick = { editing = true }) { Text("播放来源") }
    }
    if (!editing) return
    var template by remember { mutableStateOf(configuration.first) }
    var hosts by remember { mutableStateOf(configuration.second) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val next = remember(template, hosts) { OnlineSource.parse(template, hosts) }
    val clearing = template.isBlank() && source != null
    AlertDialog(
        onDismissRequest = { if (!saving) editing = false },
        title = { Text("在线播放来源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("填写你有权访问的 HTTPS 播放页或点播清单。用 {code} 代表番号，勿填临时链接或密钥。")
                OutlinedTextField(template, { template = it }, singleLine = true, enabled = !saving,
                    label = { Text("地址模板") }, placeholder = { Text("https://video.example/{code}.m3u8") })
                OutlinedTextField(hosts, { hosts = it }, singleLine = true, enabled = !saving,
                    label = { Text("额外的分片域名（可选）") }, placeholder = { Text("cdn.example,media.example") })
                Text("多个域名用英文逗号分隔。仅支持无需登录、使用 MPEG-TS 分片的 HLS 点播。")
                if (failed || (template.isNotBlank() && next == null)) {
                    Text(if (failed) "无法保存，请重试" else "请检查 HTTPS 地址、{code} 和域名",
                        color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !saving && (next != null || clearing), onClick = {
                saving = true
                scope.launch {
                    try {
                        if (clearing) save("", "") else save(template, hosts)
                        editing = false
                        if (next != null) play(next)
                    } catch (_: IOException) {
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            }) { Text(if (clearing) "清除来源" else "保存并播放") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = { editing = false }) { Text("取消") } },
    )
}
