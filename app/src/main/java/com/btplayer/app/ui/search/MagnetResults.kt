package com.btplayer.app.ui.search

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.*
import com.btplayer.app.ui.browser.DEFAULT_BROWSER_TEMPLATES
import com.btplayer.app.ui.browser.SearchSiteTemplate
import com.btplayer.app.ui.components.*
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class MagnetResultAction(val label: String) {
    DOWNLOAD("下载"), SHARE("分享"), COPY("复制磁力");

    // Only the local parser needs tracker URLs and other private magnet parameters.
    fun payload(uri: String): String? {
        val short = shortMagnet(uri) ?: return null
        return if (this == DOWNLOAD) uri else short
    }
}

internal enum class MagnetEmptyState(val message: String) {
    FILTERED("当前筛选条件下没有匹配的磁力资源"),
    INTERRUPTED("聚合搜索中断，可改用网站搜索"),
    FAILED("所有聚合源均搜索失败，可改用网站搜索"),
    DISABLED("尚未启用聚合磁力源，可直接搜索网站"),
    NO_MATCH("没有找到匹配的磁力资源，试试其他网站"),
}

internal fun MagnetState.emptyState(hasVisibleRows: Boolean): MagnetEmptyState? = when {
    !page.complete || hasVisibleRows -> null
    page.magnets.isNotEmpty() -> MagnetEmptyState.FILTERED
    interrupted -> MagnetEmptyState.INTERRUPTED
    page.totalSources == 0 -> MagnetEmptyState.DISABLED
    page.errors.size == page.totalSources -> MagnetEmptyState.FAILED
    else -> MagnetEmptyState.NO_MATCH
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MagnetResults(
    pager: MagnetPager, query: String, sourceName: (String) -> String,
    onCopy: (String) -> Unit, onShare: (String) -> Unit, onParse: (String) -> Unit,
    onSourceError: (SourceError) -> Unit, onBrowse: (String, SearchSiteTemplate?) -> Unit,
    padding: PaddingValues, header: LazyListScope.() -> Unit = {},
) {
    val palette = LocalBtPalette.current
    val state by pager.state.collectAsState()
    val page = state.page
    var order by rememberSaveable(query) { mutableStateOf(MagnetOrder.RELEVANCE) }
    var source by rememberSaveable(query) { mutableStateOf<String?>(null) }
    var seeded by rememberSaveable(query) { mutableStateOf(false) }
    val ids = remember(page.magnets) { page.magnets.flatMap { it.sourceIds }.distinct().sortedBy(sourceName) }
    val rows = remember(page.magnets, query, order, source, seeded, state.literal) {
        orderedMagnets(page.magnets, query, order, source, seeded, literal = state.literal)
    }
    val scope = rememberCoroutineScope()
    var pending by remember(query) { mutableStateOf<MagnetCandidate?>(null) }
    var failure by remember(query) { mutableStateOf<Pair<MagnetCandidate, SourceError>?>(null) }
    var showErrors by rememberSaveable(query) { mutableStateOf(false) }

    val emptyState = state.emptyState(rows.isNotEmpty())
    val quickSites = remember { DEFAULT_BROWSER_TEMPLATES.take(6) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        header()
        item {
            BtSectionCard(padding = PaddingValues(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "磁力资源 · ${rows.size} 条",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.inkPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (!page.complete) {
                        Text(
                            text = "${page.completedSources}/${page.totalSources} 源",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = palette.accent,
                        )
                    } else if (page.errors.isNotEmpty() && rows.isNotEmpty()) {
                        Text(
                            text = if (showErrors) "收起异常" else "${page.errors.size} 源异常",
                            fontSize = 11.sp,
                            color = palette.warning,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(palette.warning.copy(alpha = 0.14f))
                                .clickable { showErrors = !showErrors }
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                if (!page.complete) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (page.totalSources > 0) (page.completedSources.toFloat() / page.totalSources).coerceIn(0.08f, 1f)
                            else 0.3f
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                        color = palette.accent,
                        trackColor = palette.insetSurface,
                    )
                }
                if (emptyState != null && emptyState != MagnetEmptyState.FILTERED) return@BtSectionCard
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterMenuPill(source?.let(sourceName) ?: "全部来源", active = source != null) { close ->
                        DropdownMenuItem(text = { Text("全部来源") }, onClick = { source = null; close() })
                        ids.forEach { id ->
                            DropdownMenuItem(text = { Text(sourceName(id)) }, onClick = { source = id; close() })
                        }
                    }
                    FilterMenuPill(order.label, active = order != MagnetOrder.RELEVANCE) { close ->
                        MagnetOrder.entries.forEach { value ->
                            DropdownMenuItem(text = { Text(value.label) }, onClick = { order = value; close() })
                        }
                    }
                    FilterChipPill(
                        label = "仅有做种",
                        selected = seeded,
                        onClick = { seeded = !seeded },
                    )
                    CompactPillButton(
                        label = "更多网站搜索",
                        icon = Icons.Outlined.Language,
                        onClick = { onBrowse(query, null) },
                    )
                }
            }
        }

        if (emptyState != null) {
            item {
                BtSectionCard(padding = PaddingValues(14.dp)) {
                    Text(emptyState.message, style = MaterialTheme.typography.bodySmall, color = palette.inkPrimary)
                    Spacer(Modifier.height(10.dp))
                    if (emptyState == MagnetEmptyState.FILTERED) {
                        CompactPillButton(
                            label = "清除筛选",
                            onClick = { source = null; seeded = false },
                        )
                    } else LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(quickSites) { site ->
                            CompactPillButton(
                                label = site.name,
                                icon = Icons.Outlined.Language,
                                primary = site == quickSites.first(),
                                onClick = { onBrowse(query, site) },
                            )
                        }
                        item {
                            CompactPillButton(
                                label = "全部站点",
                                icon = Icons.Outlined.Apps,
                                onClick = { onBrowse(query, null) },
                            )
                        }
                    }
                }
            }
        }

        if (state.interrupted) item { SourceErrorRow(null, SourceError.Network, onAction = pager::refresh) }
        if (showErrors || rows.isEmpty()) page.errors.forEach { (id, error) ->
            item(key = "error:$id") {
                val deadline = state.retryAt[id] ?: 0L
                var ready by remember(deadline) { mutableStateOf(deadline <= SystemClock.elapsedRealtime()) }
                LaunchedEffect(deadline) {
                    delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    ready = true
                }
                val retry = error.action == SourceAction.RETRY_LATER
                SourceErrorRow(
                    sourceName(id), error,
                    enabled = !retry || (page.complete && ready),
                    label = if (retry && !ready) "等待限流结束" else error.action.label(),
                ) { if (retry) pager.retry(id) else onSourceError(error) }
            }
        }

        items(rows) { row ->
            BtSectionCard(padding = PaddingValues(12.dp)) {
                Text(
                    text = row.title?.takeIf { it.isNotBlank() } ?: "未命名磁力资源",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    row.sizeBytes?.let {
                        MetaBadge(text = formatBytes(it), fg = palette.accent, bg = palette.accentTint)
                    }
                    val seederText = row.seeders?.let { "做种 $it" } ?: "做种未知"
                    val seederColor = if ((row.seeders ?: 0) > 0) Color(0xFF4ADE80) else palette.inkMuted
                    MetaBadge(
                        text = seederText,
                        fg = seederColor,
                        bg = seederColor.copy(alpha = 0.14f),
                    )
                    row.date?.let {
                        MetaBadge(text = it, fg = palette.inkSecondary, bg = palette.insetSurface)
                    }
                    MetaBadge(
                        text = row.sourceIds.joinToString(" / ", transform = sourceName),
                        fg = palette.inkMuted,
                        bg = palette.insetSurface,
                    )
                    row.upstream?.let {
                        MetaBadge(text = "原站 $it", fg = palette.inkMuted, bg = palette.insetSurface)
                    }
                    if (row.uri.isBlank()) {
                        MetaBadge(text = "需二跳解析", fg = palette.warning, bg = palette.warning.copy(alpha = 0.14f))
                    }
                    row.tags.take(3).forEach { tag ->
                        MetaBadge(text = tag, fg = palette.inkSecondary, bg = palette.insetSurface)
                    }
                }
                if (pending == row) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape),
                        color = palette.accent,
                        trackColor = palette.insetSurface,
                    )
                }
                failure?.takeIf { it.first == row }?.let { (_, error) ->
                    Spacer(Modifier.height(6.dp))
                    Text(error.description(), fontSize = 12.sp, color = palette.danger)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        if (error is SourceError.Challenge) {
                            CompactPillButton("浏览器打开", icon = Icons.Outlined.Language, onClick = { onSourceError(error) })
                        } else if (row.detailUrl != null) {
                            CompactPillButton("查看网页", icon = Icons.Outlined.Language, onClick = { onBrowse(row.detailUrl, null) })
                        }
                    }
                }
                fun perform(action: MagnetResultAction) {
                    if (pending != null) return
                    pending = row
                    failure = null
                    scope.launch {
                        try {
                            when (val result = pager.resolve(row)) {
                                is SourceResult.Failure -> failure = row to result.error
                                is SourceResult.Success -> {
                                    val payload = action.payload(result.value.uri)
                                    if (payload == null) failure = row to SourceError.RuleBroken("磁力链接无效")
                                    else when (action) {
                                        MagnetResultAction.DOWNLOAD -> onParse(payload)
                                        MagnetResultAction.SHARE -> onShare(payload)
                                        MagnetResultAction.COPY -> onCopy(payload)
                                    }
                                }
                            }
                        } finally {
                            pending = null
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (action in MagnetResultAction.entries) {
                        CompactPillButton(
                            label = action.label,
                            icon = when (action) {
                                MagnetResultAction.DOWNLOAD -> Icons.Outlined.Download
                                MagnetResultAction.SHARE -> Icons.Outlined.Share
                                MagnetResultAction.COPY -> Icons.Outlined.ContentCopy
                            },
                            primary = action == MagnetResultAction.DOWNLOAD,
                            onClick = { perform(action) },
                        )
                    }
                }
            }
        }
        if (page.next.isNotEmpty()) item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CompactPillButton(
                    label = if (page.complete) "加载更多磁力" else "加载中…",
                    icon = Icons.Outlined.ExpandMore,
                    onClick = { if (page.complete) pager.more() },
                )
            }
        }
    }
}

@Composable
private fun MetaBadge(text: String, fg: Color, bg: Color) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        color = fg,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

@Composable
private fun FilterMenuPill(
    label: String,
    active: Boolean,
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    val palette = LocalBtPalette.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (active) palette.accentTint else palette.insetSurface)
                .border(1.dp, if (active) palette.accent else palette.hairline, CircleShape)
                .clickable { expanded = true }
                .padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                color = if (active) palette.accent else palette.inkPrimary,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
            Icon(
                imageVector = Icons.Outlined.ArrowDropDown,
                contentDescription = null,
                tint = if (active) palette.accent else palette.inkMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = palette.cardSurface,
        ) {
            content { expanded = false }
        }
    }
}
