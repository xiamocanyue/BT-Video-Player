package com.btplayer.app.ui.player

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.domain.*
import com.btplayer.app.engine.player.IncompleteSubtitleZip
import com.btplayer.app.engine.player.MissingSrtInZip
import com.btplayer.app.engine.source.SubtitleSearchReport
import com.btplayer.app.engine.source.hasSupportedSize
import com.btplayer.app.engine.source.searchAllSubtitles
import com.btplayer.app.engine.source.subtitleCatSelection
import com.btplayer.app.ui.browser.BrowserActivity
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.components.formatRelativeTime
import com.btplayer.app.ui.settings.SubtitleSourcesDialog
import com.btplayer.app.ui.theme.LocalBtPalette
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal enum class SubtitleTab { SEARCH, DOWNLOADS }

// Unknown formats and ZIPs need the downloaded bytes before we can decide.
internal fun subtitleDownloadOnly(format: String?, srtOnly: Boolean): Boolean =
    srtOnly && when (format?.trim()?.removePrefix(".")?.lowercase()) {
        "ass", "ssa", "vtt", "webvtt" -> true
        else -> false
    }

internal fun DownloadedSubtitle.loadIssue(srtOnly: Boolean): String? = when {
    sizeBytes == 0L -> "空文件，请重新下载"
    !hasSupportedSize -> "文件过大，请换一份字幕"
    subtitleDownloadOnly(file.extension, srtOnly) -> "系统播放器不支持"
    else -> null
}

private const val SYSTEM_FORMATS = "仅加载 SRT 或含 SRT 的 ZIP"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnlineSubtitleSheet(
    initialQuery: String,
    initialTab: SubtitleTab,
    mediaKey: String,
    api: SubtitleSearchApi,
    platformPlayer: Boolean,
    durationMs: Long?,
    load: suspend (File) -> Unit,
    dismiss: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val providers by api.providers.collectAsState(initial = emptyMap())
    var settings by remember { mutableStateOf(false) }
    var offline by remember { mutableStateOf(initialTab == SubtitleTab.DOWNLOADS) }
    val srtOnly by rememberUpdatedState(platformPlayer)
    var savedFormat by remember(mediaKey, offline) { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf(initialQuery) }
    var autoSearchPending by remember { mutableStateOf(initialQuery.isNotBlank()) }
    var report by remember { mutableStateOf<SubtitleSearchReport?>(null) }
    val results = report?.candidates
    var saved by remember(mediaKey, offline) { mutableStateOf<List<DownloadedSubtitle>?>(null) }
    var pendingRemoval by remember(mediaKey, offline) { mutableStateOf<DownloadedSubtitle?>(null) }
    var language by remember { mutableStateOf("全部") }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var canCancel by remember { mutableStateOf(true) }
    val idle = status == null

    fun stopSearch() {
        searchJob?.cancel()
        searchJob = null
    }
    fun reset() {
        stopSearch()
        report = null
        savedFormat = null
        error = null
        language = "全部"
    }
    fun runRequest(label: String, cancellable: Boolean = true, action: suspend () -> Unit) {
        if (status != null) return
        stopSearch()
        canCancel = cancellable
        focus.clearFocus()
        status = label
        savedFormat = null
        error = null
        job = scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "操作失败，请检查网络、字幕格式或视频是否仍在播放"
            } finally {
                status = null
            }
        }
    }
    fun search() {
        val sources = providers
        val keyword = query.trim()
        if (keyword.isBlank() || !idle || searchJob != null || sources.isEmpty()) return
        autoSearchPending = false
        reset()
        focus.clearFocus()
        // Keep downloads available while slower providers are still searching.
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val complete = api.searchAllSubtitles(keyword, sources, durationMs) {
                    if (isActive) report = it
                }
                if (isActive) report = complete
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isActive) error = "搜索失败，请检查网络或字幕源"
            } finally {
                if (searchJob === coroutineContext.job) searchJob = null
            }
        }
        searchJob = task
        task.start()
    }
    suspend fun loadFile(file: File) {
        try {
            load(file)
            dismiss()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MissingSrtInZip) {
            error = "ZIP 中没有 SRT 字幕，请选择其他文件。"
        } catch (_: IncompleteSubtitleZip) {
            error = "字幕 ZIP 不完整或已损坏，请在「在线搜索」中重新下载。"
        } catch (_: Exception) {
            error = "文件已保存，播放器未能加载。可在「已下载」重试，或改选 SRT 字幕。"
        }
    }
    fun download(item: SubtitleCandidate) {
        val saveOnly = subtitleDownloadOnly(item.format, srtOnly)
        runRequest(if (saveOnly) "正在下载字幕…" else "正在下载并加载字幕…") {
            when (val result = api.fetch(item, mediaKey)) {
                is SourceResult.Success -> {
                    // The source's format hint can differ from the validated file.
                    val format = result.value.extension.uppercase()
                    if (saveOnly || subtitleDownloadOnly(format, srtOnly)) savedFormat = format
                    else loadFile(result.value)
                }
                is SourceResult.Failure -> error = result.error.subtitleMessage()
            }
        }
    }
    val context = LocalContext.current
    var pendingMedia by remember { mutableStateOf<String?>(null) }
    val browser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val expected = pendingMedia
        pendingMedia = null
        if (result.resultCode == Activity.RESULT_OK && expected == mediaKey && !offline) {
            val file = result.data?.getStringExtra(BrowserActivity.SUBTITLE_FILE)?.let(::subtitleCatSelection)
            if (file == null) error = "字幕链接无效，请重新选择" else download(file)
        }
    }
    suspend fun refreshDownloads() {
        try {
            saved = api.downloaded(mediaKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            saved = null
            error = "无法读取当前视频的字幕目录"
        }
    }
    LaunchedEffect(offline, mediaKey) {
        if (offline) refreshDownloads()
    }
    LaunchedEffect(offline, providers.isNotEmpty()) {
        if (!offline && autoSearchPending && providers.isNotEmpty()) search()
    }
    val rows = remember(results) {
        results.orEmpty().map { it to subtitleLanguage(it.languageCode) }
    }
    val languages = remember(rows) { subtitleLanguageFilters(rows.map { it.second }) }
    if (settings) SubtitleSourcesDialog(providers) { settings = false }
    pendingRemoval?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            containerColor = palette.cardSurface,
            title = { Text("删除已下载字幕？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(item.displayName, style = MaterialTheme.typography.titleSmall)
                    Text("仅删除本视频的这份下载文件（" + formatBytes(item.sizeBytes) +
                        "）。已加载的字幕可继续播放，之后调整编码可能需要重新下载。")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRemoval = null
                    runRequest("正在删除字幕…", cancellable = false) {
                        try {
                            if (!api.removeDownload(mediaKey, item)) error = "文件已变更或已移除，请核对列表"
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "删除失败，请检查存储是否可用"
                        }
                        refreshDownloads()
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingRemoval = null }) { Text("取消") } },
        )
    }
    val visible = remember(results, language) {
        rows.filter { (_, label) -> matchesSubtitleLanguage(label, language) }
    }

    ModalBottomSheet(
        onDismissRequest = { stopSearch(); job?.cancel(); dismiss() },
        containerColor = palette.cardSurface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).padding(horizontal = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (offline) "已下载字幕" else "在线字幕", Modifier.weight(1f),
                    color = palette.inkPrimary, style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { stopSearch(); settings = true }, enabled = idle) { Text("管理源") }
                TextButton(onClick = { stopSearch(); offline = !offline; error = null; focus.clearFocus() }, enabled = idle) {
                    Text(if (offline) "在线搜索" else "已下载")
                }
                IconButton(onClick = { stopSearch(); job?.cancel(); dismiss() }) { Icon(Icons.Outlined.Close, "关闭") }
            }
            val progress = status ?: searchJob?.let { if (results.isNullOrEmpty()) "正在搜索字幕…" else "正在搜索其他字幕源…" }
            progress?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(message, Modifier.weight(1f).padding(start = 10.dp))
                    if (searchJob != null) TextButton(onClick = { stopSearch() }) { Text("取消") }
                    else if (canCancel) TextButton(onClick = { job?.cancel() }) { Text("取消") }
                }
            }
            savedFormat?.let { format ->
                val message = if (subtitleDownloadOnly(format, srtOnly)) {
                    "已保存 $format，系统播放器无法加载。"
                } else {
                    "已保存 $format，可在「已下载」中加载。"
                }
                Hint(message)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)) }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (offline) {
                    val downloads = saved
                    if (downloads == null) {
                        if (error == null) item { Hint("正在读取已下载字幕…") }
                    } else {
                        item {
                            val invalid = downloads.count { !it.hasSupportedSize }
                            val statusText = when {
                                invalid > 0 -> "$invalid 份大小异常"
                                srtOnly -> SYSTEM_FORMATS
                                else -> "可离线加载"
                            }
                            Hint(if (downloads.isEmpty()) "当前视频还没有下载过字幕" else
                                "本视频共 " + downloads.size + " 份 · " + formatBytes(downloads.sumOf { it.sizeBytes }) + " · " + statusText)
                        }
                        items(downloads, key = { it.file.name }) { entry ->
                            val issue = entry.loadIssue(srtOnly)
                            val note = issue ?: formatRelativeTime(entry.modifiedMs)
                            val detail = listOf(entry.file.extension.uppercase(), formatBytes(entry.sizeBytes), note).joinToString(" · ")
                            SubtitleRow(entry.displayName.substringBeforeLast('.'), detail, "加载", idle,
                                remove = { pendingRemoval = entry }, actionEnabled = issue == null) {
                                runRequest("正在加载…") { loadFile(entry.file) }
                            }
                        }
                    }
                } else {
                    item {
                        OutlinedTextField(
                            value = query, onValueChange = { autoSearchPending = false; query = it.take(160); reset() },
                            singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth(),
                            label = { Text("片名、番号或文件名") },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { search() }),
                            trailingIcon = {
                                TextButton(onClick = { search() }, enabled = idle && searchJob == null && query.isNotBlank() && providers.isNotEmpty()) {
                                    Icon(Icons.Outlined.Search, null, Modifier.size(18.dp))
                                    Text("搜索")
                                }
                            },
                        )
                    }
                    item {
                        TextButton(
                            enabled = idle && pendingMedia == null && query.isNotBlank(),
                            onClick = {
                                focus.clearFocus()
                                stopSearch()
                                pendingMedia = mediaKey
                                browser.launch(BrowserActivity.subtitleIntent(context, query))
                            },
                        ) { Text("浏览器搜 SubtitleCat") }
                    }
                    val response = report
                    if (response == null && idle && searchJob == null && error == null) {
                        item { Hint("输入片名或番号，搜索所有已启用的字幕源。") }
                    } else if (response != null && response.candidates.isEmpty()) {
                        item {
                            Hint(response.emptySearchMessage())
                        }
                        val alternatives = subtitleRetryKeywords(response.keyword)
                        if (alternatives.isNotEmpty()) item {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                alternatives.forEach { word ->
                                    FilterChipPill(word, false, { if (idle) { query = word; search() } })
                                }
                            }
                        }
                    }
                    response?.failures?.forEach { (id, reason) ->
                        item { Hint("${response.sources[id]} · ${reason.subtitleMessage()}") }
                    }
                    if (response != null && response.candidates.isNotEmpty()) {
                        item {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                languages.forEach { label ->
                                    FilterChipPill(label, language == label, { if (idle) language = label })
                                }
                            }
                        }
                        item {
                            val hint = if (srtOnly) SYSTEM_FORMATS else "下载并加载后可在字幕控制中更改编码"
                            Hint("共 " + visible.size + " 条 · " + hint)
                        }
                        items(visible) { (item, label) ->
                            val detail = listOfNotNull(response.sources[item.sourceId]?.take(32), label,
                                item.format?.take(12)?.uppercase(),
                                item.downloadCount?.let { it.toString() + " 次下载" }).joinToString("  ·  ")
                            val action = if (subtitleDownloadOnly(item.format, srtOnly)) "仅下载" else "下载并加载"
                            SubtitleRow(item.title, detail, action, idle) { download(item) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, color = LocalBtPalette.current.inkSecondary, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun SubtitleRow(
    title: String, detail: String, action: String, enabled: Boolean, remove: (() -> Unit)? = null,
    actionEnabled: Boolean = true, click: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Hint(detail)
        }
        TextButton(enabled = enabled && actionEnabled, onClick = click) { Text(action) }
        if (remove != null) {
            IconButton(enabled = enabled, onClick = remove) {
                Icon(Icons.Outlined.DeleteOutline, "删除下载的字幕 $title", tint = LocalBtPalette.current.inkSecondary)
            }
        }
    }
    HorizontalDivider(color = LocalBtPalette.current.hairline, modifier = Modifier.padding(top = 8.dp))
}

internal fun SubtitleSearchReport.emptySearchMessage(): String {
    val prefix = "搜索「$keyword」"
    return when {
        failures.isEmpty() -> "${prefix}没有找到字幕。可修改关键词重试。"
        failures.size == sources.size -> "$prefix：所有字幕源搜索失败。请查看下方原因后重试。"
        else -> "$prefix：部分字幕源搜索失败，其余来源没有找到字幕。可修改关键词重试。"
    }
}

private fun SourceError.subtitleMessage() = when (this) {
    SourceError.Network -> "无法连接字幕源。请重试或检查网络和 DoH 设置。"
    is SourceError.RateLimited -> "请求过于频繁或下载额度已用完，请稍后重试或更换字幕源"
    is SourceError.Blocked -> reason
    is SourceError.RuleBroken -> detail
    is SourceError.Challenge -> "字幕源要求验证，请更换来源"
}
