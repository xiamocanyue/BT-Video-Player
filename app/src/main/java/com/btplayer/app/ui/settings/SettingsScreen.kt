package com.btplayer.app.ui.settings

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.LightMode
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.data.settings.ProxyMode
import com.btplayer.app.data.settings.ThemeMode
import com.btplayer.app.domain.StorageCleanupSummary
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.theme.AccentPresets
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val UPLOAD_LIMIT_PRESETS = listOf(0 to "不限", 256 to "256K", 512 to "512K", 1024 to "1M", 2048 to "2M")
private val TEMP_CACHE_PRESETS_GB = listOf(1L, 2L, 4L, 8L)

@Composable
fun SettingsScreen(
    settings: AppSettings,
    storageSummary: StorageCleanupSummary?,
    sourceRuleCount: Int,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onOpenStorageCleanup: () -> Unit,
    onOpenShareReceive: () -> Unit,
    onOpenSourceRules: () -> Unit,
    onOpenSubtitleSources: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var showProxyDialog by remember { mutableStateOf(false) }
    var showDohDialog by remember { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 10.dp, bottom = navBottom + 124.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text(text = "设置与存储", style = MaterialTheme.typography.titleLarge, color = palette.inkPrimary)
                Text(
                    text = "纯单机零自建后端 · 本地 BT 引擎与规则配置",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                )
            }
        }

        // 2x2 shortcut grid inspired by jm-tauri-darkmode SettingsPage
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    ShortcutCard(
                        icon = Icons.Outlined.CleaningServices,
                        title = "存储与缓存清理",
                        subtitle = storageSummary?.let { "实际占用 ${formatBytes(it.total.allocatedBytes)}" } ?: "分项统计与清理",
                        onClick = onOpenStorageCleanup,
                        modifier = Modifier.weight(1f),
                    )
                    ShortcutCard(
                        icon = Icons.Outlined.QrCodeScanner,
                        title = "接收分享口令",
                        subtitle = "识别短口令或二维码",
                        onClick = onOpenShareReceive,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    ShortcutCard(
                        icon = Icons.Outlined.Dns,
                        title = "源规则与域名",
                        subtitle = if (sourceRuleCount > 0) "已配置 $sourceRuleCount 个源" else "Phase 2 远程订阅",
                        onClick = onOpenSourceRules,
                        modifier = Modifier.weight(1f),
                    )
                    ShortcutCard(
                        icon = Icons.Outlined.Subtitles,
                        title = "字幕源管理",
                        subtitle = "UTF-8 自动转码 · 热加载",
                        onClick = onOpenSubtitleSources,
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
            val accentLabel = AccentPresets.firstOrNull { it.key == settings.accentKey }?.label ?: "默认"
            val immersiveLabel = if (settings.immersivePlaybackEnabled) "沉浸式开" else "导航栏常显"
            CollapsibleSettingsCard(
                title = "外观与播放显示",
                summary = "$themeLabel · $accentLabel · $immersiveLabel",
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("外观模式", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    Text(
                        text = themeLabel,
                        style = MaterialTheme.typography.bodySmall,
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
                                .height(36.dp)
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
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) palette.windowBg else palette.inkSecondary,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Text("强调色", style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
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
                                fontSize = 10.sp,
                                color = if (selected) palette.inkPrimary else palette.inkMuted,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }

                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 12.dp))
                SettingsSwitchRow(
                    title = "沉浸式播放（隐藏系统导航键）",
                    subtitle = "关闭时播放界面始终保留手机系统导航栏，开启后自动全屏隐藏",
                    checked = settings.immersivePlaybackEnabled,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(immersivePlaybackEnabled = checked) }
                    },
                )
            }
        }

        // BT Engine Protection & Speed Limits (Phase 1 mandatory controls)
        item(key = "bt-protection") {
            val upload = UPLOAD_LIMIT_PRESETS.firstOrNull { it.first == settings.uploadLimitKbps }?.second
                ?: "${settings.uploadLimitKbps}K"
            CollapsibleSettingsCard(
                title = "BT 下载与流量保护",
                summary = "仅 Wi-Fi ${if (settings.wifiOnlyDownload) "开" else "关"} · 上传 $upload · " +
                    if (settings.stopSeedingOnComplete) "下完停种" else "下完继续做种",
            ) {
                SettingsSwitchRow(
                    title = "仅 Wi-Fi 下载与流播",
                    subtitle = "仅有蜂窝网络时，BT 引擎暂停下载与流播取片",
                    checked = settings.wifiOnlyDownload,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(wifiOnlyDownload = checked) } },
                )
                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 8.dp))

                SettingsSwitchRow(
                    title = "下载完成后自动停止做种",
                    subtitle = "降低手机发热与电量消耗",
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

                HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(vertical = 10.dp))
                Text("上传速率上限", style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    UPLOAD_LIMIT_PRESETS.forEach { (kbps, label) ->
                        FilterChipPill(
                            label = label,
                            selected = settings.uploadLimitKbps == kbps,
                            onClick = { onUpdateSettings { it.copy(uploadLimitKbps = kbps) } },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                Text("临时流播缓存配额（LRU 实际磁盘占用）", style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TEMP_CACHE_PRESETS_GB.forEach { gb ->
                        val bytes = gb * 1024L * 1024L * 1024L
                        FilterChipPill(
                            label = "$gb GiB",
                            selected = settings.tempStreamMaxBytes == bytes,
                            onClick = { onUpdateSettings { it.copy(tempStreamMaxBytes = bytes) } },
                        )
                    }
                }
            }
        }

        // Network Proxy & DoH
        item(key = "network") {
            val proxy = if (settings.proxyMode == ProxyMode.DIRECT) "直连" else "${settings.proxyMode.name} 代理"
            val doh = if (settings.dohEnabled && settings.dohUrl.isNotBlank()) "开启" else "关闭"
            CollapsibleSettingsCard(title = "网络、代理与 DoH", summary = "$proxy · DoH $doh") {
                SettingsValueRow(
                    title = "自定义代理",
                    subtitle = when (settings.proxyMode) {
                        ProxyMode.DIRECT -> "直连（127.0.0.1 本地流始终绕过代理）"
                        else -> "${settings.proxyMode.name} · ${settings.proxyHost}:${settings.proxyPort}"
                    },
                    onClick = { showProxyDialog = true },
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
                title = "隐私与安全",
                summary = "防截屏${if (settings.flagSecureEnabled) "开" else "关"} · .nomedia 隔离",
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
                    fontSize = 11.sp,
                    color = palette.inkMuted,
                )
            }
        }
        item(key = "diagnostics") {
            BtSectionCard {
                SettingsValueRow(
                    title = "诊断与崩溃日志",
                    subtitle = "近期应用日志与系统进程退出记录",
                    onClick = { showDiagnostics = true },
                )
            }
        }
    }

    if (showDiagnostics) DiagnosticLogDialog(onDismiss = { showDiagnostics = false })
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
private fun DiagnosticLogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context) {
        report = withContext(Dispatchers.IO) { DiagnosticLog.report(context.applicationContext) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("诊断与崩溃日志") },
        text = {
            SelectionContainer {
                Text(
                    report ?: "正在读取日志…",
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = report != null,
                onClick = {
                    val text = report ?: return@TextButton
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("BT Player 诊断日志", text))) }
                },
            ) { Text("复制日志") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun CollapsibleSettingsCard(title: String, summary: String, content: @Composable () -> Unit) {
    val palette = LocalBtPalette.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    BtSectionCard(padding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                Text(
                    summary, style = MaterialTheme.typography.bodySmall, color = palette.inkMuted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null, tint = palette.inkSecondary,
            )
        }
        if (expanded) {
            HorizontalDivider(color = palette.hairline)
            Column(Modifier.padding(14.dp)) { content() }
        }
    }
}

@Composable
private fun ShortcutCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = palette.cardSurface,
        border = BorderStroke(1.dp, palette.hairline),
    ) {
        Column(modifier = Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accentTint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(imageVector = icon, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = palette.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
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
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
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
    onClick: () -> Unit,
) {
    val palette = LocalBtPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(text = "配置", fontSize = 12.sp, color = palette.accent, fontWeight = FontWeight.Medium)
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
                        text = "提示：Chromium WebView 仅支持无认证 SOCKS5 或 HTTP CONNECT；127.0.0.1 本地流始终直连。",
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
