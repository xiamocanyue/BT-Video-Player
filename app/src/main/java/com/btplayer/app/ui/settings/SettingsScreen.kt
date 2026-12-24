package com.btplayer.app.ui.settings

import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowOutward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.TorrentEngineDiagnostics
import com.btplayer.app.core.model.TorrentFocusReason
import com.btplayer.app.core.model.TorrentPauseReason
import com.btplayer.app.core.model.downloadReport
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.data.settings.ProxyMode
import com.btplayer.app.data.settings.ThemeMode
import com.btplayer.app.domain.StorageCleanupSummary
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.components.formatSpeed
import com.btplayer.app.ui.theme.AccentPresets
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

// Engine rate() converts kbps * 1000 / 8 -> bytes/sec, so 16_000 kbps = 2 MB/s.
private val UPLOAD_LIMIT_PRESETS = listOf(
    0 to "不限",
    4_000 to "500 KB/s",
    8_000 to "1 MB/s",
    16_000 to "2 MB/s",
    40_000 to "5 MB/s",
)

private fun formatUploadLimitLabel(kbps: Int): String {
    if (kbps <= 0) return "不限"
    UPLOAD_LIMIT_PRESETS.firstOrNull { it.first == kbps }?.second?.let { return it }
    val bytesPerSec = kbps.toLong() * 1_000L / 8L
    return if (bytesPerSec >= 1_000_000L) {
        String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1_000_000.0)
    } else {
        "${(bytesPerSec / 1_000L).coerceAtLeast(1L)} KB/s"
    }
}

@Composable
fun SettingsScreen(
    settings: AppSettings,
    storageSummary: StorageCleanupSummary?,
    sourceRuleCount: Int,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onOpenStorageCleanup: () -> Unit,
    onOpenShareReceive: () -> Unit,
    onOpenSourceRules: () -> Unit,
    onOpenSourceLicenses: () -> Unit,
    onOpenSubtitleManagement: () -> Unit,
    engineDiagnosticsFlow: StateFlow<TorrentEngineDiagnostics> = remember { MutableStateFlow(TorrentEngineDiagnostics()) },
    cards: List<TorrentCardUiModel> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    var showProxyDialog by remember { mutableStateOf(false) }
    var showDohDialog by remember { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }

    SettingsList(modifier) { layout ->
        item {
            Text(
                "设置与存储", modifier = Modifier.padding(bottom = layout.gapDp.dp),
                style = MaterialTheme.typography.titleLarge, color = palette.inkPrimary,
                fontSize = 24.sp, lineHeight = SettingsLayout.HEADER_DP.sp, fontWeight = FontWeight.Bold,
            )
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(layout.gapDp.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(layout.gapDp.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    ShortcutCard(
                        layout,
                        icon = Icons.Outlined.CleaningServices,
                        tint = palette.accent,
                        title = "存储与缓存清理",
                        subtitle = storageSummary?.let { formatBytes(it.total.allocatedBytes) },
                        onClick = onOpenStorageCleanup,
                        modifier = Modifier.weight(1f),
                    )
                    ShortcutCard(
                        layout,
                        icon = Icons.Outlined.QrCodeScanner,
                        tint = if (palette.isDark) Color(0xFF5EEAD4) else Color(0xFF0F766E),
                        title = "接收分享口令",
                        onClick = onOpenShareReceive,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(layout.gapDp.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    ShortcutCard(
                        layout,
                        icon = Icons.Outlined.Dns,
                        tint = palette.warning,
                        title = "源规则与域名",
                        subtitle = if (sourceRuleCount > 0) "$sourceRuleCount 个源" else null,
                        onClick = onOpenSourceRules,
                        modifier = Modifier.weight(1f),
                    )
                    ShortcutCard(
                        layout,
                        icon = Icons.Outlined.Subtitles,
                        tint = if (palette.isDark) Color(0xFFC4B5FD) else Color(0xFF7244C6),
                        title = "字幕管理",
                        onClick = onOpenSubtitleManagement,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Appearance & Playback Display (default-collapsed together!)
        item(key = "appearance") {
            val themeLabel = when (settings.themeMode) {
                ThemeMode.LIGHT -> "浅色"
                ThemeMode.DARK -> "深色"
                ThemeMode.SYSTEM -> "跟随系统"
            }
            CollapsibleSettingsCard(
                layout, GroupPosition.FIRST, Icons.Outlined.Palette,
                title = "外观与播放显示",
                summary = themeLabel,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("外观模式", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    Text(
                        text = themeLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkMuted,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.insetSurface)
                        .border(1.dp, palette.hairline, RoundedCornerShape(10.dp))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        Triple(ThemeMode.LIGHT, "浅色", Icons.Outlined.LightMode),
                        Triple(ThemeMode.DARK, "深色", Icons.Outlined.DarkMode),
                        Triple(ThemeMode.SYSTEM, "跟随系统", Icons.Outlined.Smartphone),
                    ).forEach { (mode, label, icon) ->
                        val active = settings.themeMode == mode
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) palette.inkPrimary else Color.Transparent)
                                .clickable { onUpdateSettings { it.copy(themeMode = mode) } },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = if (active) palette.windowBg else palette.inkSecondary,
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = label,
                                fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) palette.windowBg else palette.inkSecondary,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Text("强调色", style = MaterialTheme.typography.bodyMedium, color = palette.inkSecondary)
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    AccentPresets.forEach { preset ->
                        val selected = preset.key == settings.accentKey
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onUpdateSettings { it.copy(accentKey = preset.key) } }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(preset.swatch)
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) palette.inkPrimary else palette.hairline,
                                        shape = CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Outlined.Check,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                            Text(
                                text = preset.label,
                                fontSize = 12.sp,
                                color = if (selected) palette.inkPrimary else palette.inkMuted,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }

                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 12.dp))
                SettingsSwitchRow(
                    title = "沉浸式播放（隐藏系统导航键）",
                    checked = settings.immersivePlaybackEnabled,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(immersivePlaybackEnabled = checked) }
                    },
                )
            }
        }

        // BT Engine Protection & Speed Limits (Phase 1 mandatory controls)
        item(key = "bt-protection") {
            val upload = formatUploadLimitLabel(settings.uploadLimitKbps)
            CollapsibleSettingsCard(
                layout, GroupPosition.MIDDLE, Icons.Outlined.Download,
                title = "BT 下载与流量保护",
                summary = if (settings.wifiOnlyDownload) "仅 Wi-Fi" else "允许蜂窝网络",
            ) {
                SettingsSwitchRow(
                    title = "仅 Wi-Fi 下载与流播",
                    subtitle = "使用蜂窝网络或无法确认 VPN 底层网络时暂停",
                    checked = settings.wifiOnlyDownload,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(wifiOnlyDownload = checked) } },
                )
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 8.dp))

                SettingsSwitchRow(
                    title = "下载完成后自动停止做种",
                    checked = settings.stopSeedingOnComplete,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(stopSeedingOnComplete = checked) } },
                )
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 8.dp))

                SettingsSwitchRow(
                    title = "公开磁力公共元数据缓存兜底",
                    subtitle = "P2P 超时后尝试 HTTP 拉取 .torrent（强制校验哈希；私有种子禁用）",
                    checked = settings.enablePublicTorrentCacheFallback,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(enablePublicTorrentCacheFallback = checked) }
                    },
                )
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 8.dp))

                SettingsSwitchRow(
                    title = "播放时自动协调后台任务带宽",
                    subtitle = "缓冲不足时限制其他任务的下载速度，暂停或退出播放后恢复",
                    checked = settings.enablePlaybackBandwidthCoordination,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(enablePlaybackBandwidthCoordination = checked) }
                    },
                )

                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 10.dp))
                Text("上传速率上限（当前：$upload）", style = MaterialTheme.typography.bodyMedium, color = palette.inkSecondary)
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    UPLOAD_LIMIT_PRESETS.forEach { (kbps, label) ->
                        FilterChipPill(
                            label = label,
                            selected = settings.uploadLimitKbps == kbps,
                            onClick = { onUpdateSettings { it.copy(uploadLimitKbps = kbps) } },
                        )
                    }
                }
            }
        }

        // Network Proxy & DoH
        item(key = "network") {
            val proxy = if (settings.proxyMode == ProxyMode.DIRECT) "直连" else settings.proxyMode.name
            CollapsibleSettingsCard(
                layout, GroupPosition.LAST, Icons.Outlined.Language,
                title = "网络、代理与 DoH", summary = proxy,
            ) {
                SettingsValueRow(
                    title = "自定义代理（仅作用于 HTTP）",
                    subtitle = when (settings.proxyMode) {
                        ProxyMode.DIRECT -> "直连（代理目前仅作用于 HTTP，不作用于 BT 流量）"
                        else -> "${settings.proxyMode.name} · ${settings.proxyHost}:${settings.proxyPort}（仅 HTTP）"
                    },
                    onClick = { showProxyDialog = true },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "代理作用于规则、封面与字幕的请求，BT/P2P 流量不受影响。本地流始终直连。走代理时域名仍在本机解析，开 DoH 可降低泄露。",
                    fontSize = 13.sp,
                    color = palette.inkMuted,
                )
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 8.dp))
                SettingsValueRow(
                    title = "DNS-over-HTTPS (DoH)",
                    subtitle = if (settings.dohEnabled && settings.dohUrl.isNotBlank()) settings.dohUrl else "未启用",
                    onClick = { showDohDialog = true },
                )
            }
        }

        // Privacy
        item(key = "privacy") {
            CollapsibleSettingsCard(
                layout, GroupPosition.FIRST, Icons.Outlined.Lock,
                title = "隐私与安全",
                summary = if (settings.flagSecureEnabled) "防截屏已开" else "防截屏已关",
            ) {
                SettingsSwitchRow(
                    title = "多任务防截屏遮罩 (FLAG_SECURE)",
                    subtitle = "防止系统最近任务预览暴露封面与播放画面",
                    checked = settings.flagSecureEnabled,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(flagSecureEnabled = checked) } },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "· 已默认写入 .nomedia 隔离系统相册，并禁用 Android Auto Backup 云备份",
                    fontSize = 13.sp,
                    color = palette.inkMuted,
                )
            }
        }
        item(key = "about") {
            CollapsibleSettingsCard(
                layout, GroupPosition.LAST, Icons.Outlined.Info,
                title = "关于", summary = "诊断与许可", asDialog = true,
            ) {
                SettingsValueRow(
                    title = "BT 引擎诊断与崩溃日志",
                    subtitle = "下载详情与近期日志",
                    action = "查看",
                    onClick = { showDiagnostics = true },
                )
                HorizontalDivider(color = palette.hairline)
                SettingsValueRow(
                    title = "开源许可",
                    subtitle = "许可证、仓库与版本出处",
                    action = "查看",
                    onClick = onOpenSourceLicenses,
                )
            }
        }
    }

    if (showDiagnostics) {
        DiagnosticLogDialog(
            engineDiagnosticsFlow = engineDiagnosticsFlow,
            cards = cards,
            onDismiss = { showDiagnostics = false },
        )
    }
    if (showProxyDialog) {
        ProxyConfigDialog(
            current = settings,
            onDismiss = { showProxyDialog = false },
            onSave = { mode, host, port ->
                onUpdateSettings { it.copy(proxyMode = mode, proxyHost = host, proxyPort = port) }
                showProxyDialog = false
            },
        )
    }

    if (showDohDialog) {
        DohConfigDialog(
            enabled = settings.dohEnabled,
            url = settings.dohUrl,
            onDismiss = { showDohDialog = false },
            onSave = { enabled, url ->
                onUpdateSettings { it.copy(dohEnabled = enabled, dohUrl = url) }
                showDohDialog = false
            },
        )
    }
}

@Composable
private fun DiagnosticLogDialog(
    engineDiagnosticsFlow: StateFlow<TorrentEngineDiagnostics>,
    cards: List<TorrentCardUiModel>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val engineDiag by engineDiagnosticsFlow.collectAsState()
    var logReport by remember { mutableStateOf<String?>(null) }
    var previewReport by remember { mutableStateOf<String?>(null) }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context) {
        val (full, preview) = withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            DiagnosticLog.report(appCtx) to DiagnosticLog.report(appCtx, maxPerSection = 120)
        }
        logReport = full
        previewReport = preview
    }
    val titleMap = remember(cards) { cards.associate { it.torrentId to it.title.ifBlank { it.code.orEmpty() } } }
    val engineSection = remember(engineDiag, titleMap) { formatEngineDiagnosticsReport(engineDiag, titleMap) }
    val fullReport = remember(engineSection, logReport) {
        buildString {
            append(engineSection)
            append("\n\n")
            append(logReport ?: "正在读取近期日志…")
        }
    }
    val shownReport = remember(engineSection, previewReport, exportStatus) {
        buildString {
            exportStatus?.let {
                appendLine(it)
                appendLine()
            }
            append(engineSection)
            append("\n\n")
            append(previewReport ?: "正在读取近期日志…")
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("BT 引擎诊断与日志") },
        text = {
            SelectionContainer {
                Text(
                    text = shownReport,
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                DiagnosticLog.exportToDownloads(context.applicationContext, fullReport)
                            }
                            exportStatus = result.fold(
                                onSuccess = { "已导出到 $it" },
                                onFailure = { "导出失败：${DiagnosticLog.errorSummary(it)}" },
                            )
                        }
                    },
                ) { Text("导出") }
                TextButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("BT Player 诊断日志", fullReport)))
                            exportStatus = "已复制完整日志到剪贴板"
                        }
                    },
                ) { Text("复制全部") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

internal fun formatEngineDiagnosticsReport(
    diag: TorrentEngineDiagnostics,
    titles: Map<String, String>,
): String = buildString {
    appendLine("BT 引擎实时诊断")
    val portText = when {
        diag.listenPort == null -> "未绑定"
        diag.systemAssignedListenPort -> "${diag.listenPort}（系统分配）"
        else -> "${diag.listenPort}（持久化固定端口）"
    }
    appendLine("监听端口：$portText")
    appendLine("入站连接累计：${diag.incomingConnections} · DHT 节点：${diag.dhtNodes ?: "未启动"}")
    if (diag.torrents.isEmpty()) {
        append("活跃任务：0")
        return@buildString
    }
    appendLine("活跃任务 (${diag.torrents.size})：")
    diag.torrents.forEachIndexed { idx, task ->
        val name = titles[task.torrentId]?.takeIf { it.isNotBlank() } ?: "未命名任务"
        val totalTrackers = task.trackerSuccesses + task.trackerFailures
        val trackerRate = if (totalTrackers > 0) "${task.trackerSuccesses * 100 / totalTrackers}%" else "—"
        val swarmText = buildString {
            append("Peer ${task.transfer.connectedPeers}")
            task.swarmPeers?.let { append("/种群$it") }
            append(" · Seed ${task.connectedSeeds}")
            task.swarmSeeds?.let { append("/种群$it") }
        }
        val focusText = if (task.focusReasons.isEmpty()) "常规"
        else task.focusReasons.joinToString("+") { reason ->
            when (reason) {
                TorrentFocusReason.PLAYBACK -> "播放"
                TorrentFocusReason.PROBE -> "探测"
                TorrentFocusReason.PREVIEW -> "预览"
                TorrentFocusReason.SETTLING -> "聚焦缓冲"
            }
        }
        val pauseText = when {
            task.networkBlock == RunBlockReason.WIFI_REQUIRED -> "已因仅 Wi-Fi 设置暂停"
            task.networkBlock == RunBlockReason.INSUFFICIENT_SPACE -> "磁盘空间不足暂停"
            task.networkBlock == RunBlockReason.STORAGE_UNAVAILABLE -> "存储卷不可用暂停"
            task.networkBlock == RunBlockReason.FOREGROUND_LIMIT -> "Android 15 后台 6h 限额暂停"
            task.networkBlock == RunBlockReason.NETWORK_STOPPED -> "已停止联网"
            task.pauseReason == TorrentPauseReason.USER_PAUSED -> "用户暂停"
            task.pauseReason == TorrentPauseReason.COMPLETE -> "已下完停种"
            task.pauseReason == TorrentPauseReason.NATIVE_ERROR -> "原生错误暂停"
            task.pauseReason == TorrentPauseReason.NO_DEMAND -> "无活跃需求"
            task.pauseReason == TorrentPauseReason.NETWORK_POLICY -> "网络策略暂停"
            else -> "运行中"
        }
        appendLine("${idx + 1}. $name")
        appendLine("   速率：↓${formatSpeed(task.transfer.downloadBytesPerSecond)}  ↑${formatSpeed(task.transfer.uploadBytesPerSecond)}")
        appendLine("   节点：$swarmText · 入站:${if (task.hasIncoming) "有" else "无"} · WebSeed:${task.webSeedCount}")
        appendLine("   Tracker：${task.trackerSuccesses}✓/${task.trackerFailures}✗ ($trackerRate) · 在途读片:${task.pendingPieceReads}")
        appendLine("   状态：$pauseText · 聚焦:$focusText")
        append(task.downloadReport())
        if (idx != diag.torrents.lastIndex) appendLine()
    }
}

@Composable
private fun SettingsList(modifier: Modifier, content: LazyListScope.(SettingsLayout) -> Unit) {
    BoxWithConstraints(
        modifier.fillMaxSize().background(LocalBtPalette.current.windowBg)
            .statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp),
    ) {
        val layout = SettingsLayout.forHeight(maxHeight.value, LocalDensity.current.fontScale)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = layout.gapDp.dp, bottom = SettingsLayout.BOTTOM_BAR_DP.dp),
        ) { content(layout) }
    }
}

private enum class GroupPosition { FIRST, MIDDLE, LAST }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CollapsibleSettingsCard(
    layout: SettingsLayout,
    position: GroupPosition,
    icon: ImageVector,
    title: String,
    summary: String,
    asDialog: Boolean = false,
    content: @Composable () -> Unit,
) {
    val palette = LocalBtPalette.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val top = if (position == GroupPosition.FIRST) 20.dp else 0.dp
    val bottom = if (position == GroupPosition.LAST) 20.dp else 0.dp
    Column(
        Modifier.fillMaxWidth()
            .padding(top = if (position == GroupPosition.FIRST) layout.gapDp.dp else 0.dp)
            .clip(RoundedCornerShape(top, top, bottom, bottom))
            .background(palette.cardSurface),
    ) {
        if (position != GroupPosition.FIRST) {
            HorizontalDivider(Modifier.padding(start = 52.dp, end = 12.dp), color = palette.hairline)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .heightIn(min = layout.sectionDp.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsIcon(icon, if (expanded) palette.accent else palette.inkBody, 32)
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    title, Modifier.padding(end = 6.dp), color = palette.inkPrimary,
                    style = MaterialTheme.typography.titleMedium, fontSize = 15.sp,
                )
                Text(
                    summary, color = palette.inkSecondary, style = MaterialTheme.typography.bodyMedium,
                    fontSize = 12.sp, lineHeight = 22.sp,
                )
            }
            Icon(
                when {
                    asDialog -> Icons.Outlined.ChevronRight
                    expanded -> Icons.Outlined.ExpandLess
                    else -> Icons.Outlined.ExpandMore
                },
                contentDescription = null, tint = if (expanded) palette.accent else palette.inkSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
        if (expanded && asDialog) {
            AlertDialog(
                onDismissRequest = { expanded = false },
                title = { Text(title) },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) { content() } },
                confirmButton = { TextButton(onClick = { expanded = false }) { Text("关闭") } },
            )
        } else if (expanded) {
            HorizontalDivider(color = palette.hairline)
            Column(Modifier.padding(14.dp)) { content() }
        }
    }
}

@Composable
private fun SettingsIcon(icon: ImageVector, tint: Color, sizeDp: Int) {
    Box(
        modifier = Modifier.size(sizeDp.dp)
            .background(tint.copy(alpha = if (LocalBtPalette.current.isDark) 0.15f else 0.10f), RoundedCornerShape(11.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size((sizeDp - 12).dp))
    }
}

@Composable
private fun ShortcutCard(
    layout: SettingsLayout,
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    val compact = layout == SettingsLayout.COMPACT
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(18.dp),
        color = palette.cardSurface,
    ) {
        Column(
            modifier = Modifier.heightIn(min = layout.shortcutDp.dp)
                .background(Brush.linearGradient(listOf(tint.copy(alpha = 0.07f), Color.Transparent)))
                .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsIcon(icon, tint, if (compact) 32 else 36)
                if (subtitle != null) {
                    Text(
                        subtitle, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.bodySmall,
                        color = palette.inkBody, fontWeight = FontWeight.Medium,
                    )
                } else {
                    Icon(Icons.Outlined.ArrowOutward, null, tint = palette.inkSecondary, modifier = Modifier.size(17.dp))
                }
            }
            Text(
                title, modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.titleMedium.copy(lineBreak = LineBreak.Heading),
                color = palette.inkPrimary,
            )
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = LocalBtPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            if (!subtitle.isNullOrBlank()) {
                Text(text = subtitle, style = MaterialTheme.typography.bodyMedium, color = palette.inkMuted)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onAccent,
                checkedTrackColor = palette.accent,
            ),
        )
    }
}

@Composable
private fun SettingsValueRow(
    title: String,
    subtitle: String,
    action: String = "配置",
    onClick: () -> Unit,
) {
    val palette = LocalBtPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.inkMuted,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(text = action, fontSize = 14.sp, color = palette.accent, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ProxyConfigDialog(
    current: AppSettings,
    onDismiss: () -> Unit,
    onSave: (ProxyMode, String, Int) -> Unit,
) {
    var mode by remember { mutableStateOf(current.proxyMode) }
    var host by remember { mutableStateOf(current.proxyHost) }
    var portText by remember { mutableStateOf(if (current.proxyPort > 0) current.proxyPort.toString() else "7890") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("代理设置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ProxyMode.entries.forEach { option ->
                        FilterChipPill(
                            label = option.name,
                            selected = mode == option,
                            onClick = {
                                mode = option
                                error = null
                            },
                        )
                    }
                }
                if (mode != ProxyMode.DIRECT) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it; error = null },
                        label = { Text("主机地址 (如 127.0.0.1)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter(Char::isDigit); error = null },
                        label = { Text("端口 (1-65535)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "提示：当前代理仅作用于 HTTP 请求，不作用于 BT/P2P 流量；Chromium WebView 仅支持无认证 SOCKS5 或 HTTP CONNECT；127.0.0.1 本地流始终直连。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                error?.let {
                    Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (mode == ProxyMode.DIRECT) {
                    onSave(ProxyMode.DIRECT, "", 0)
                } else {
                    val trimmedHost = host.trim()
                    val parsedPort = portText.toIntOrNull()
                    if (trimmedHost.isEmpty() || parsedPort == null || parsedPort !in 1..65535) {
                        error = "请输入有效的主机与端口"
                    } else {
                        onSave(mode, trimmedHost, parsedPort)
                    }
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun DohConfigDialog(
    enabled: Boolean,
    url: String,
    onDismiss: () -> Unit,
    onSave: (Boolean, String) -> Unit,
) {
    var isEnabled by remember { mutableStateOf(enabled) }
    var dohUrl by remember { mutableStateOf(url.ifBlank { "https://dns.alidns.com/dns-query" }) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("DoH 配置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsSwitchRow(
                    title = "启用 DNS-over-HTTPS",
                    subtitle = "仅作用于 OkHttp 规则请求，不改变本地回环地址",
                    checked = isEnabled,
                    onCheckedChange = { isEnabled = it; error = null },
                )
                OutlinedTextField(
                    value = dohUrl,
                    onValueChange = { dohUrl = it; error = null },
                    label = { Text("HTTPS DoH 地址") },
                    singleLine = true,
                    enabled = isEnabled,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmed = dohUrl.trim()
                if (isEnabled && !trimmed.startsWith("https://")) {
                    error = "DoH 地址必须以 https:// 开头"
                } else {
                    onSave(isEnabled, if (isEnabled) trimmed else "")
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
