package com.btplayer.app.ui.browser

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.btplayer.app.ui.theme.LocalBtPalette

@Composable
internal fun SubtitleBrowserScreen(session: BrowserSession, close: () -> Unit, select: (String) -> Unit) {
    val palette = LocalBtPalette.current
    val file = session.subtitlePick
    val back = { if (session.canBack) session.goBack() else close() }
    BackHandler(onBack = back)
    Surface(Modifier.fillMaxSize(), color = palette.windowBg) {
        Column(Modifier.safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back) { Text("返回") }
                Text("SubtitleCat", Modifier.weight(1f), color = palette.inkPrimary)
                TextButton(onClick = session::reload, enabled = session.current != null) { Text("刷新") }
                TextButton(onClick = close) { Text("关闭") }
            }
            if (session.current != null) {
                if (session.progress in 1..99) LinearProgressIndicator(Modifier.fillMaxWidth())
                session.pageError?.let {
                    Text("网页加载失败，请刷新或返回播放器", Modifier.padding(12.dp), color = palette.warning)
                }
                AndroidView(factory = session::create, onRelease = session::release,
                    modifier = Modifier.fillMaxWidth().weight(1f))
            } else {
                Text("无法打开网页，请返回播放器", Modifier.padding(16.dp), color = palette.inkPrimary)
            }
        }
    }
    if (file != null) {
        AlertDialog(
            onDismissRequest = { session.subtitlePick = null },
            title = { Text("导入当前视频的字幕？") },
            text = { Text(file.title + "." + file.format) },
            confirmButton = {
                TextButton(onClick = { select(file.candidateId) }) { Text("下载并加载") }
            },
            dismissButton = {
                TextButton(onClick = { session.subtitlePick = null }) { Text("取消") }
            },
        )
    }
}
