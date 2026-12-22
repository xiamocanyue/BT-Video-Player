package com.btplayer.app.ui.browser

import android.webkit.CookieManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.home.ParseAction
import com.btplayer.app.ui.theme.LocalBtPalette
import okhttp3.HttpUrl

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun BrowserScreen(
    session: BrowserSession, library: BrowserLibrary, initial: String, shared: Boolean, busy: Boolean,
    close: () -> Unit, notice: (String) -> Unit, browse: (HttpUrl, Boolean) -> Unit, copy: (String) -> Unit,
    submit: (String, ParseAction?) -> Unit, torrent: (BrowserLink) -> Unit,
) {
    val palette = LocalBtPalette.current
    val current = session.current
    val focus = LocalFocusManager.current
    var homeText by remember { mutableStateOf(initial) }
    var address by remember(current) { mutableStateOf(current?.toString() ?: homeText) }
    var showLinks by remember { mutableStateOf(shared) }
    var editor by remember { mutableStateOf<SearchSiteTemplate?>(null) }
    var selectedCategory by remember { mutableStateOf<SiteCategory?>(null) }
    val target = remember(address) { browserAddress(address.trim()) }

    fun open(url: HttpUrl, external: Boolean = false) {
        focus.clearFocus()
        val item = browserLink(url.toString())
        if (item?.isTorrent == true && !external) session.picked = item else browse(url, external)
    }

    fun launchTemplate(site: SearchSiteTemplate) {
        val destination = browserDestination(if (current == null) address else homeText, site)
        if (destination == null) {
            notice("请输入有效的公网 HTTP 或 HTTPS 网址")
        } else if (destination.initialUrl != null) {
            homeText = destination.initialKeyword
            open(destination.initialUrl, site.external && target == null)
        } else {
            notice("模板格式无效，请点编辑检查")
        }
    }

    fun go() {
        val text = address.trim()
        val magnet = browserLink(text)
        when {
            magnet != null -> session.picked = magnet
            target != null -> open(target)
            text.contains("://") || ':' in text.substringBefore(' ') -> notice("请输入公网 HTTPS 网址")
            text.isNotEmpty() -> {
                focus.clearFocus()
                homeText = text
                val firstSite = library.templates.firstOrNull { selectedCategory == null || it.category == selectedCategory }
                    ?: library.templates.firstOrNull()
                if (firstSite != null) {
                    launchTemplate(firstSite)
                } else if (current != null) {
                    session.home()
                } else {
                    notice("请先添加一个磁力搜索网站")
                }
            }
            current != null -> session.home()
        }
    }

    LaunchedEffect(current) {
        if (!shared || current != null) showLinks = false
    }

    Surface(Modifier.fillMaxSize(), color = palette.windowBg) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = close, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = palette.inkPrimary)
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(palette.insetSurface)
                        .border(1.dp, palette.hairline, CircleShape)
                        .padding(start = 12.dp, end = if (address.isEmpty()) 12.dp else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (target != null) Icons.Outlined.Language else Icons.Outlined.Search,
                        contentDescription = null,
                        tint = palette.inkMuted,
                        modifier = Modifier.size(17.dp),
                    )
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (address.isEmpty()) {
                            Text(
                                text = "输入关键词或网址（使用 HTTPS）",
                                color = palette.inkMuted,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = address,
                            onValueChange = { if (it.length <= 4096) address = it },
                            singleLine = true,
                            textStyle = TextStyle(color = palette.inkPrimary, fontSize = 13.sp),
                            cursorBrush = SolidColor(palette.accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { go() }),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            decorationBox = { field ->
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) { field() }
                            },
                        )
                    }
                    if (address.isNotEmpty()) {
                        IconButton(onClick = { address = "" }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Outlined.Clear, "清除", tint = palette.inkMuted, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                if (current != null) {
                    val saved = library.origin(current) in library.bookmarks
                    var expanded by remember(current) { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { focus.clearFocus(); expanded = true }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Outlined.MoreVert, "网页选项", tint = palette.inkPrimary)
                        }
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            containerColor = palette.cardSurface,
                        ) {
                            DropdownMenuItem(
                                text = { Text(if (session.wideLayout) "使用手机排版" else "查看网页全貌") },
                                leadingIcon = { Icon(if (session.wideLayout) Icons.Outlined.Smartphone else Icons.Outlined.ZoomOutMap, null) },
                                onClick = { expanded = false; session.togglePageLayout() },
                            )
                            DropdownMenuItem(
                                text = { Text(if (saved) "取消书签" else "收藏站点") },
                                leadingIcon = { Icon(if (saved) Icons.Outlined.Star else Icons.Outlined.StarBorder, null) },
                                onClick = { expanded = false; library.toggle(current) },
                            )
                            DropdownMenuItem(
                                text = { Text("系统浏览器打开") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) },
                                onClick = { expanded = false; open(current, true) },
                            )
                        }
                    }
                } else {
                    CompactPillButton(
                        label = if (target == null) "直搜" else "前往",
                        primary = true,
                        onClick = { go() },
                    )
                }
            }

            if (busy || (current != null && session.progress in 1..99)) {
                LinearProgressIndicator(
                    progress = { if (busy) 0.5f else session.progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = palette.accent,
                    trackColor = palette.hairline,
                )
            }

            if (current == null) {
                // Direct Magnet Site Hub
                val filteredSites = remember(library.templates, selectedCategory) {
                    library.templates.filter { selectedCategory == null || it.category == selectedCategory }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (target != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactPillButton(label = "内置打开", icon = Icons.Outlined.Language, primary = true, onClick = { open(target, false) })
                            CompactPillButton(label = "系统浏览器打开", icon = Icons.AutoMirrored.Outlined.OpenInNew, onClick = { open(target, true) })
                        }
                    }
                    if (session.links.isNotEmpty()) {
                        BtSectionCard(padding = PaddingValues(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(Icons.Outlined.Link, contentDescription = null, tint = palette.accent)
                                Column(Modifier.weight(1f)) {
                                    Text("收到外部分享 · ${session.links.size} 条链接", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                                    Text("点击查看并确认后再进入解析", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
                                }
                                CompactPillButton(label = "查看", primary = true, onClick = { showLinks = true })
                            }
                        }
                    }

                    // Category Filter Row + Add / Restore
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (address.isNotBlank() && target == null) "选择站点直搜「${address.trim()}」" else "常用磁力与资源站",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { editor = SearchSiteTemplate(category = selectedCategory ?: SiteCategory.GENERAL) },
                            enabled = library.templates.size < 40,
                        ) { Text("添加") }
                        TextButton(onClick = {
                            library.restoreDefaults()
                            notice("已恢复默认磁力站点")
                        }) { Text("恢复默认") }
                    }

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChipPill(
                                label = "全部",
                                selected = selectedCategory == null,
                                badgeCount = library.templates.size,
                                onClick = { selectedCategory = null },
                            )
                        }
                        items(SiteCategory.entries) { cat ->
                            val count = library.templates.count { it.category == cat }
                            FilterChipPill(
                                label = cat.label,
                                selected = selectedCategory == cat,
                                badgeCount = count,
                                onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                            )
                        }
                    }

                    // 2-Column Magnet Site Cards
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        filteredSites.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                pair.forEach { site ->
                                    SiteCard(
                                        site = site,
                                        modifier = Modifier.weight(1f),
                                        onClick = { launchTemplate(site) },
                                        onEdit = { editor = site },
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }

                    // Bookmarks
                    if (library.bookmarks.isNotEmpty()) {
                        BtSectionCard(padding = PaddingValues(12.dp)) {
                            Text("已收藏站点", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                            Spacer(Modifier.height(8.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                library.bookmarks.forEach { site ->
                                    Row(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(palette.insetSurface)
                                            .border(1.dp, palette.hairline, CircleShape)
                                            .clickable { open(site) }
                                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(site.host, fontSize = 12.sp, color = palette.inkPrimary, maxLines = 1)
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = "移除书签",
                                            tint = palette.inkMuted,
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clip(CircleShape)
                                                .clickable { library.toggle(site) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Privacy & History Controls
                    BtSectionCard(padding = PaddingValues(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("记录最近访问的站点", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                                Text(
                                    text = "使用系统 WebView 直接访问，可手动过盾；打开页面后会自动嗅探磁力与种子链接。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkMuted,
                                )
                            }
                            Switch(checked = library.record, onCheckedChange = library::setRecording)
                        }
                        if (library.history.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                library.history.take(10).forEach { site ->
                                    FilterChipPill(label = site.host, selected = false, onClick = { open(site) })
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (library.history.isNotEmpty()) {
                                CompactPillButton(label = "清空记录", icon = Icons.Outlined.DeleteOutline, onClick = library::clearHistory)
                            }
                            CompactPillButton(
                                label = "清除网页 Cookie",
                                icon = Icons.Outlined.CleaningServices,
                                onClick = {
                                    runCatching { CookieManager.getInstance().removeAllCookies { notice("已清除网页 Cookie") } }
                                        .onFailure { notice("无法访问 WebView") }
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            } else {
                // Active WebView with Floating Magnet Sniffer Pill
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    Column(Modifier.fillMaxSize()) {
                        session.pageError?.let { err ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(palette.danger.copy(alpha = 0.14f))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(err, color = palette.danger, style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CompactPillButton(label = "重试", icon = Icons.Outlined.Refresh, primary = true, onClick = session::reload)
                                    CompactPillButton(label = "换个站点", icon = Icons.Outlined.Apps, onClick = session::home)
                                    CompactPillButton(
                                        label = "系统浏览器",
                                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                                        onClick = { open(current, true) },
                                    )
                                }
                            }
                        }
                        AndroidView(
                            factory = session::create,
                            onRelease = session::release,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    }

                    // Prominent Floating Sniffer Pill whenever magnets or .torrent links are detected
                    if (session.links.isNotEmpty()) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                                .clickable {
                                    session.scan()
                                    showLinks = true
                                },
                            shape = CircleShape,
                            color = palette.accent,
                            shadowElevation = 6.dp,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Link,
                                    contentDescription = null,
                                    tint = palette.onAccent,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "已嗅探到 ${session.links.size} 条磁力 / 种子 · 点击查看解析",
                                    color = palette.onAccent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }

                // Clean Minimal Bottom Toolbar
                Surface(
                    color = palette.cardSurface,
                    border = BorderStroke(1.dp, palette.hairline),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        IconButton(onClick = session::goBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "后退", tint = palette.inkPrimary)
                        }
                        IconButton(onClick = session::goForward, enabled = session.canForward) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowForward,
                                "前进",
                                tint = if (session.canForward) palette.inkPrimary else palette.inkMuted,
                            )
                        }
                        IconButton(onClick = session::home) {
                            Icon(Icons.Outlined.Apps, "站点导航", tint = palette.inkPrimary)
                        }
                        IconButton(onClick = session::reload) {
                            Icon(Icons.Outlined.Refresh, "刷新", tint = palette.inkPrimary)
                        }
                        CompactPillButton(
                            label = if (session.links.isNotEmpty()) "嗅探 (${session.links.size})" else "嗅探链接",
                            icon = Icons.Outlined.Link,
                            primary = session.links.isNotEmpty(),
                            onClick = {
                                session.scan()
                                showLinks = true
                            },
                        )
                    }
                }
            }
        }
    }

    editor?.let { editing ->
        val previous = library.templates.firstOrNull { it === editing }
        TemplateEditor(
            edit = editing,
            existing = previous != null,
            dismiss = { editor = null },
            test = { url, external ->
                editor = null
                open(url, external)
            },
        ) {
            library.update(previous, it)
            editor = null
        }
    }

    if (showLinks) {
        LinkChooserSheet(
            links = session.links,
            rescan = session.current != null,
            scan = session::scan,
            dismiss = { showLinks = false },
            pick = { session.picked = it },
            copy = copy,
            submit = submit,
        )
    }

    session.picked?.let { item ->
        AlertDialog(
            onDismissRequest = { session.picked = null },
            containerColor = palette.cardSurface,
            title = { Text(if (item.isTorrent) "导入种子文件" else "选择磁力操作", color = palette.inkPrimary) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    Text(
                        text = if (item.isTorrent) "将从 ${browserUrl(item.link)?.host} 下载种子（≤ 8 MiB）并解析" else item.link,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = palette.inkMuted,
                    )
                    if (!item.isTorrent) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactPillButton(label = "边下边播", icon = Icons.Outlined.PlayArrow, primary = true, onClick = {
                                session.picked = null
                                submit(item.link, ParseAction.STREAM)
                            })
                            CompactPillButton(label = "预览", icon = Icons.Outlined.PhotoLibrary, onClick = {
                                session.picked = null
                                submit(item.link, ParseAction.PREVIEW)
                            })
                            CompactPillButton(label = "下载", icon = Icons.Outlined.Download, onClick = {
                                session.picked = null
                                submit(item.link, ParseAction.DOWNLOAD)
                            })
                            CompactPillButton(label = "复制短磁力", icon = Icons.Outlined.ContentCopy, onClick = {
                                copy(item.link)
                            })
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !busy,
                    onClick = {
                        session.picked = null
                        if (item.isTorrent) torrent(item) else submit(item.link, null)
                    },
                ) { Text(if (item.isTorrent) "下载并解析" else "查看文件树") }
            },
            dismissButton = { TextButton(onClick = { session.picked = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun SiteCard(
    site: SearchSiteTemplate,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onEdit: (() -> Unit)? = null,
) {
    val palette = LocalBtPalette.current
    val host = remember(site.path) { browserTemplate(site.path, "test")?.host.orEmpty() }
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(13.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(13.dp),
        color = palette.cardSurface,
        border = BorderStroke(1.dp, palette.hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = site.name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = host.ifBlank { site.category.label },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = palette.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onEdit != null) {
                Icon(
                    imageVector = Icons.Outlined.Edit,
                    contentDescription = "编辑",
                    tint = palette.inkMuted,
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onEdit),
                )
            } else {
                Icon(
                    imageVector = if (site.external) Icons.AutoMirrored.Outlined.OpenInNew else Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = palette.inkMuted,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinkChooserSheet(
    links: List<BrowserLink>, rescan: Boolean, scan: () -> Unit, dismiss: () -> Unit,
    pick: (BrowserLink) -> Unit, copy: (String) -> Unit, submit: (String, ParseAction?) -> Unit,
) {
    val palette = LocalBtPalette.current
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val magnets = links.filterNot { it.isTorrent }.map { it.link }
    val chosen = magnets.filter { it in selected }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        containerColor = palette.cardSurface,
        contentColor = palette.inkPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "页面嗅探结果 · ${links.size} 条",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.inkPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (magnets.isNotEmpty()) {
                    TextButton(onClick = {
                        selected = if (chosen.size == magnets.size) emptySet() else magnets.toSet()
                    }) { Text(if (chosen.size == magnets.size) "清空" else "全选磁力") }
                }
                if (rescan) {
                    IconButton(onClick = scan) {
                        Icon(Icons.Outlined.Refresh, "重新嗅探", tint = palette.accent)
                    }
                }
            }
            if (links.isEmpty()) {
                Text(
                    text = "当前页暂未发现公开磁力或 .torrent 链接。点进详情页或等网页加载完成后点右上角刷新即可重新嗅探。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(links, key = { it.link }) { item ->
                        val isSelected = item.link in selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isSelected) palette.accentTint else palette.insetSurface)
                                .border(
                                    1.dp,
                                    if (isSelected) palette.accent else palette.hairline,
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable { pick(item) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!item.isTorrent) {
                                Checkbox(
                                    checked = isSelected,
                                    onCheckedChange = {
                                        selected = if (it) selected + item.link else selected - item.link
                                    },
                                )
                            } else {
                                Icon(Icons.Outlined.Description, null, tint = palette.accent, modifier = Modifier.padding(horizontal = 8.dp).size(20.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = if (item.isTorrent) "种子文件 · ${browserUrl(item.link)?.host}" else "磁力 · …${item.link.takeLast(14)}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.inkMuted,
                                )
                            }
                            Icon(Icons.Outlined.ChevronRight, null, tint = palette.inkMuted, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
            if (chosen.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CompactPillButton(
                        label = "复制 (${chosen.size})",
                        icon = Icons.Outlined.ContentCopy,
                        onClick = { copy(chosen.joinToString("\n")) },
                    )
                    CompactPillButton(
                        label = "并行批量解析 (${chosen.size} 条)",
                        icon = Icons.Outlined.Download,
                        primary = true,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            dismiss()
                            submit(chosen.joinToString("\n"), null)
                        },
                    )
                }
            } else {
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TemplateEditor(
    edit: SearchSiteTemplate, existing: Boolean, dismiss: () -> Unit, test: (HttpUrl, Boolean) -> Unit,
    save: (SearchSiteTemplate?) -> Unit,
) {
    val palette = LocalBtPalette.current
    var name by remember { mutableStateOf(edit.name) }
    var path by remember { mutableStateOf(edit.path) }
    var external by remember { mutableStateOf(edit.external) }
    var category by remember { mutableStateOf(edit.category) }
    val example = browserTemplate(path.trim(), "test")
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = palette.cardSurface,
        title = { Text(if (existing) "编辑搜索网站" else "添加磁力搜索网站", color = palette.inkPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it.take(40) }, label = { Text("站点名称") }, singleLine = true)
                OutlinedTextField(path, { path = it.take(2048) }, label = { Text("HTTPS 搜索模板") }, maxLines = 4)
                Text(
                    text = "用 {keyword} 代替关键词，例如：https://knaben.org/search/{keyword}/0/1/seeders",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SiteCategory.entries.forEach { cat ->
                        FilterChipPill(label = cat.label, selected = category == cat, onClick = { category = cat })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("改用系统浏览器打开", Modifier.weight(1f), color = palette.inkPrimary)
                    Switch(external, { external = it })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactPillButton(label = "测试跳转", onClick = { example?.let { test(it, external) } })
                    if (existing) {
                        TextButton(onClick = { save(null) }) { Text("删除", color = palette.danger) }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() && example != null,
                onClick = { save(SearchSiteTemplate(name.trim(), path.trim(), external, category)) },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
