package com.btplayer.app.ui.detail

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.DetailResult
import com.btplayer.app.domain.MagnetCandidate
import com.btplayer.app.domain.MagnetPage
import com.btplayer.app.domain.MediaDetail
import com.btplayer.app.domain.SourceAction
import com.btplayer.app.domain.SourceError
import com.btplayer.app.ui.components.*
import com.btplayer.app.ui.theme.LocalBtPalette
import com.btplayer.app.ui.home.ParseAction
import kotlinx.coroutines.delay

@Composable
internal fun MediaDetailScreen(
    result: DetailResult?,
    magnetPage: MagnetPage?,
    sourceName: (String) -> String,
    onBack: () -> Unit,
    onOpenActor: (ActorCandidate) -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onParseMagnet: (String, ParseAction) -> Unit,
    onSourceError: (SourceError) -> Unit,
    onMagnetError: (String, SourceError) -> Unit = { _, error -> onSourceError(error) },
    retryAt: Map<String, Long> = emptyMap(),
    retrying: Set<String> = emptySet(),
    code: String? = null,
) {
    val media = (result as? DetailResult.Success)?.media
    val candidates = magnetPage?.magnets ?: media?.magnets.orEmpty()
    val sorted = remember(candidates) { sortedMagnets(candidates) }
    val shareText = remember(sorted, code, media) {
        sorted.firstNotNullOfOrNull { numberResultShareText(code ?: media?.code, media?.title, it.uri) }
    }
    Column(Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg).statusBarsPadding()) {
        SourcePageHeader(code?.let { "番号结果 · $it" } ?: "作品详情", onBack) {
            if (shareText != null) TextButton(onClick = { onShare(shareText) }) { Text("分享") }
        }
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (result) {
                null -> item {
                    if (code == null) Text("正在加载作品详情…") else BtSectionCard {
                        Text("正在加载资料…")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                is DetailResult.NoResources -> item {
                    BtSectionCard {
                        Text(result.reason)
                        if (code == null) TextButton(onClick = onBack) { Text("返回选择其他作品") }
                    }
                }
                is DetailResult.Failed -> item {
                    SourceErrorRow(null, result.error) { onSourceError(result.error) }
                }
                is DetailResult.Success -> item { MediaHeader(result.media, sourceName, onOpenActor) }
            }
            if (code != null || result is DetailResult.Success) {
                item {
                    Text("磁力资源", style = MaterialTheme.typography.titleMedium)
                    if (magnetPage == null || !magnetPage.complete) {
                        val progress = if (magnetPage != null && magnetPage.totalSources > 0) {
                            "（已完成 ${magnetPage.completedSources}/${magnetPage.totalSources} 个源）"
                        } else ""
                        Text("正在查找更多磁力$progress", style = MaterialTheme.typography.bodySmall)
                    } else if (sorted.isEmpty()) {
                        Text("暂无磁力，可试试其他来源或返回搜索", style = MaterialTheme.typography.bodySmall)
                    }
                }
                magnetPage?.errors?.forEach { (id, error) ->
                    item(key = "magnet-error:$id") {
                        val deadline = retryAt[id]
                        var ready by remember(deadline) {
                            mutableStateOf(canRetryMagnetSource(SystemClock.elapsedRealtime(), deadline, false))
                        }
                        LaunchedEffect(deadline) {
                            if (deadline != null) delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                            ready = true
                        }
                        val isRetry = error.action == SourceAction.RETRY_LATER
                        val inProgress = id in retrying
                        val label = when {
                            inProgress -> "重试中…"
                            isRetry && !ready -> "等待限流结束"
                            else -> error.action.label()
                        }
                        SourceErrorRow(sourceName(id), error,
                            enabled = !isRetry || (magnetPage.complete && ready && !inProgress), label = label,
                        ) { onMagnetError(id, error) }
                    }
                }
                items(sorted) { magnet ->
                    MagnetRow(magnet, media?.sourceId.orEmpty(), sourceName, onCopy, onParseMagnet)
                }
            }
        }
    }
}

@Composable
private fun MediaHeader(detail: MediaDetail, sourceName: (String) -> String, onOpenActor: (ActorCandidate) -> Unit) {
    BtSectionCard {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.width(104.dp)) {
                PosterCoverBox(null, detail.code, placeholderTitle = detail.title, sourceCover = detail.coverRef)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(detail.title, style = MaterialTheme.typography.titleLarge)
                detail.code?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                detail.releaseDate?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text(sourceName(detail.sourceId), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (detail.actors.isNotEmpty() || detail.actorNames.isNotEmpty()) {
            Text("演员", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
            DetailActions {
                detail.actors.forEach { actor ->
                    AssistChip(onClick = { onOpenActor(actor) }, label = { Text(actor.name) })
                }
            }
            val otherNames = detail.actorNames.filterNot { name -> detail.actors.any { it.name == name } }
            if (otherNames.isNotEmpty()) Text(otherNames.joinToString("、"), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MagnetRow(
    magnet: MagnetCandidate,
    detailSource: String,
    sourceName: (String) -> String,
    onCopy: (String) -> Unit,
    onParse: (String, ParseAction) -> Unit,
) {
    val short = remember(magnet.uri) { shortMagnet(magnet.uri) }
    BtSectionCard {
        magnet.title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
        val details = listOfNotNull(
            magnet.sizeBytes?.let(::formatBytes),
            magnet.date,
            magnet.seeders?.let { "做种 $it" },
        ) + magnet.tags
        if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        val sources = magnet.sourceIds.ifEmpty { setOf(detailSource) }.joinToString("、", transform = sourceName)
        Text(sources, style = MaterialTheme.typography.labelMedium)
        DetailActions {
            if (short != null) TextButton(onClick = { onCopy(short) }) { Text("复制磁力") }
            TextButton(onClick = { onParse(magnet.uri, ParseAction.DOWNLOAD) }) { Text("下载") }
            TextButton(onClick = { onParse(magnet.uri, ParseAction.STREAM) }) { Text("边下边播") }
            TextButton(onClick = { onParse(magnet.uri, ParseAction.PREVIEW) }) { Text("预览 10 帧") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailActions(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}
