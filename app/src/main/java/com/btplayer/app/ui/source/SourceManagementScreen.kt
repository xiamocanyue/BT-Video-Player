package com.btplayer.app.ui.source

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.diagnostics.CrashLog
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.SourceRuleSummary
import com.btplayer.app.domain.*
import com.btplayer.app.ui.browser.BrowserActivity
import com.btplayer.app.ui.components.*
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.launch

private sealed interface CatalogDialog {
    data object Types : CatalogDialog
    data object Subscription : CatalogDialog
    data class Review(val preview: SubscriptionPreview) : CatalogDialog
    data class Override(val source: SourceSummary) : CatalogDialog
    data class Probes(val source: String, val results: List<MirrorProbe>) : CatalogDialog
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceManagementScreen(
    catalog: SourceCatalogApi,
    onBack: () -> Unit,
    onOpenLicenses: () -> Unit,
    onMessage: (String) -> Unit,
    onConfirmSubscription: suspend (SubscriptionPreview) -> SourceResult<Unit> = catalog::confirmSubscription,
) {
    val sources by catalog.sources.collectAsState()
    val builtinStatus by catalog.builtinRuleLoadStatus.collectAsState()
    val builtinWarnings = builtinStatus.warnings()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<CatalogDialog?>(null) }
    var busy by remember { mutableStateOf(false) }
    var updates by remember { mutableStateOf<List<UpdateResult>?>(null) }
    var operationError by remember { mutableStateOf<SourceError?>(null) }
    var retry by remember { mutableStateOf<(() -> Unit)?>(null) }
    val dismiss: () -> Unit = {
        if (!busy) {
            dialog = null
            operationError = null
        }
    }

    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        operationError = null
        retry = { run(action) }
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                operationError = SourceError.Blocked("规则源操作失败，请重试")
            } finally {
                busy = false
            }
        }
    }

    fun <T> handle(result: SourceResult<T>, success: (T) -> Unit) {
        when (result) {
            is SourceResult.Success -> success(result.value)
            is SourceResult.Failure -> operationError = result.error
        }
    }

    fun checkUpdates() = run { updates = catalog.checkUpdates() }
    fun errorAction(error: SourceError, onRetry: () -> Unit) {
        when (error.action) {
            SourceAction.VERIFY_IN_BROWSER -> if (error is SourceError.Challenge) BrowserActivity.open(context, error.request.url)
            SourceAction.RETRY_LATER -> onRetry()
            SourceAction.MANAGE_SOURCE -> onMessage("可检查订阅、切换镜像或回滚到上一版本")
        }
    }

    Column(Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg).statusBarsPadding()) {
        SourcePageHeader("源规则管理", onBack) {
            TextButton(onClick = { dialog = CatalogDialog.Types }, enabled = !busy) { Text("类型说明") }
        }
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (builtinWarnings.isNotEmpty()) item {
                BtSectionCard {
                    Text(
                        builtinWarnings.joinToString("\n"),
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
                        onClick = { run { handle(catalog.retryBuiltinRules()) { onMessage("已重新加载内置规则") } } },
                        enabled = !busy && !builtinStatus.loading,
                    ) { Text("重试加载") }
                }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { operationError = null; dialog = CatalogDialog.Subscription }, enabled = !busy) {
                        Text("添加订阅")
                    }
                    OutlinedButton(onClick = ::checkUpdates, enabled = !busy) { Text("检查更新") }
                    TextButton(enabled = !busy, onClick = { run {
                        val report = withContext(Dispatchers.IO) {
                            sourceDiagnostics(context, catalog.builtinRuleLoadStatus.value)
                        }
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                            ?: return@run onMessage("剪贴板不可用")
                        clipboard.setPrimaryClip(ClipData.newPlainText("规则源诊断信息", report))
                        if (Build.VERSION.SDK_INT < 33) onMessage("已复制诊断信息")
                    } }) { Text("复制诊断信息") }
                    TextButton(onClick = onOpenLicenses) { Text("开源许可") }
                }
                if (builtinStatus.loading || (busy && dialog == null)) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (sources.isEmpty() && !builtinStatus.loading && builtinWarnings.isEmpty()) item {
                Text("暂无规则源，可添加订阅或检查更新", style = MaterialTheme.typography.bodyMedium)
            }
            operationError?.takeIf { dialog == null }?.let { error ->
                item { SourceErrorRow(null, error) { errorAction(error) { retry?.invoke() } } }
            }
            updates?.let { results ->
                val name = { id: String? -> sources.firstOrNull { it.rule.sourceId == id }?.name ?: id }
                if (results.isEmpty()) item { Text("没有可检查的订阅") }
                items(results) { result ->
                    when (result) {
                        is UpdateResult.Updated -> Text("${name(result.sourceId)} · 已更新至 ${result.revision}")
                        is UpdateResult.NoUpdate -> Text("${name(result.sourceId)} · 已是最新版本")
                        is UpdateResult.Failed -> SourceErrorRow(name(result.sourceId), result.error) {
                            errorAction(result.error, ::checkUpdates)
                        }
                        is UpdateResult.ManualConfirmationRequired -> BtSectionCard {
                            Text("${name(result.sourceId)} · 更新需要确认")
                            TextButton(enabled = !busy, onClick = {
                                operationError = null
                                dialog = CatalogDialog.Review(result.preview)
                            }) { Text("查看更新") }
                        }
                    }
                }
            }
            items(sources, key = { it.rule.sourceId }) { source ->
                val id = source.rule.sourceId
                SourceCard(
                    source, busy,
                    onEnabled = { value -> run {
                        handle(catalog.setEnabled(id, value)) { onMessage(if (value) "已启用" else "已停用") }
                    } },
                    onRollback = { run {
                        handle(catalog.rollback(id)) { onMessage("已回滚到上一版本") }
                    } },
                    onProbe = { run {
                        handle(catalog.probeMirrors(id)) { dialog = CatalogDialog.Probes(source.name, it) }
                    } },
                    onOverride = { operationError = null; dialog = CatalogDialog.Override(source) },
                    onSelectRuleOrigin = { origin -> run {
                        handle(catalog.selectRuleOrigin(id, origin)) { onMessage("已切换规则来源") }
                    } },
                    onError = { error -> errorAction(error) { run {
                        handle(catalog.probeMirrors(id)) { dialog = CatalogDialog.Probes(source.name, it) }
                    } } },
                )
            }
        }
    }

    val inlineError = operationError?.let { "${it.description()} · 可重试或取消" }
    when (val active = dialog) {
        null -> Unit
        CatalogDialog.Types -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("搜索源类型") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("综合磁力适合按片名或关键词搜索。番号站适合按作品编号搜索，动漫站适合查找番剧和动画。")
                    Text("BT4G 和 BTDig 是公开 DHT 搜索站点，在搜索页点站名直达，不参与内置规则的聚合搜索。")
                    Text("这两个站点的公开搜索无需登录。频繁访问可能触发人机验证或 IP 限流，可稍后重试。")
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("知道了") } },
        )
        CatalogDialog.Subscription -> AddressDialog(
            "添加规则订阅", "订阅地址", "", "预览订阅", busy, inlineError, dismiss,
        ) { address -> run {
            handle(catalog.previewSubscription(address)) { dialog = CatalogDialog.Review(it) }
        } }
        is CatalogDialog.Review -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("确认规则订阅") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (val trust = active.preview.trust) {
                        is SubscriptionTrust.Signed -> {
                            Text("发布者  ${trust.publisher}")
                            Text("公钥指纹  ${trust.publicKeyFingerprint}")
                        }
                        SubscriptionTrust.Unsigned -> Text(
                            "未签名来源。确认你信任发布者后再添加。",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    active.preview.rules.forEach { Text("${it.name} · ${it.revision}") }
                    inlineError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { run {
                    handle(onConfirmSubscription(active.preview)) {
                        dialog = null
                        updates = updates?.filterNot {
                            it is UpdateResult.ManualConfirmationRequired && it.preview == active.preview
                        }
                        onMessage("已确认订阅")
                    }
                } }) { Text(if (busy) "正在处理…" else "确认") }
            },
            dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text("取消") } },
        )
        is CatalogDialog.Override -> AddressDialog(
            "手动覆盖地址", "镜像地址（留空恢复自动）", active.source.currentMirror.orEmpty(),
            "保存", busy, inlineError, dismiss, allowBlank = true,
        ) { address -> run {
            handle(catalog.overrideOrigin(active.source.rule.sourceId, address.ifBlank { null })) {
                dialog = null
                onMessage("已保存镜像设置")
            }
        } }
        is CatalogDialog.Probes -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("${active.source} · 镜像测速") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (active.results.isEmpty()) Text("没有测速结果，请检查镜像地址")
                    active.results.forEach { probe ->
                        Text(probe.origin, style = MaterialTheme.typography.bodyMedium)
                        val status = when (probe.status) {
                            MirrorProbeStatus.OK -> "可用"
                            MirrorProbeStatus.CHALLENGE -> "需要验证"
                            MirrorProbeStatus.SIGNATURE_MISMATCH -> "站点签名不匹配"
                            MirrorProbeStatus.ERROR -> "连接失败"
                        }
                        Text("$status · 首字节 ${probe.firstByteMs?.let { "$it ms" } ?: "—"}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
        )
    }
}

private fun BuiltinRuleLoadStatus.warnings(): List<String> = buildList {
    if (rejectedFiles.isNotEmpty()) {
        add("${rejectedFiles.size} 条内置规则未能加载：")
        rejectedFiles.forEach { add("${it.fileName} · ${it.reason}") }
    }
    initializationError?.let(::add)
}

@Suppress("DEPRECATION")
private fun sourceDiagnostics(context: Context, status: BuiltinRuleLoadStatus): String = buildString {
    val version = context.packageManager.getPackageInfo(context.packageName, 0)
    appendLine("BT Player ${version.versionName}（${version.longVersionCode}）")
    if (status.loading) appendLine("正在加载内置规则")
    appendLine("成功加载 ${status.loadedFiles.size} 条内置规则")
    status.loadedFiles.forEach { appendLine(it) }
    status.warnings().forEach { appendLine(it) }
    appendLine()
    appendLine("crash.log 最近 200 行")
    val crash = try {
        CrashLog.recentLines(context.filesDir).ifBlank { "暂无崩溃记录" }
    } catch (_: java.io.IOException) {
        "无法读取崩溃记录"
    }
    append(crash)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceCard(
    source: SourceSummary,
    busy: Boolean,
    onEnabled: (Boolean) -> Unit,
    onRollback: () -> Unit,
    onProbe: () -> Unit,
    onOverride: () -> Unit,
    onSelectRuleOrigin: (SourceOriginKind) -> Unit,
    onError: (SourceError) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val rule = source.rule
    val origin = if (rule.originKind == SourceOriginKind.BUILTIN) "内置" else "订阅"
    val health = when (source.health) {
        SourceHealth.UNKNOWN -> "待检查"
        SourceHealth.OK -> "健康"
        SourceHealth.CHALLENGE -> "需要验证"
        SourceHealth.RULE_BROKEN -> "规则已失效"
        SourceHealth.ERROR -> when (source.lastError) {
            is SourceError.RateLimited -> "暂时限流"
            is SourceError.Network -> "网络异常"
            else -> "异常"
        }
    }
    BtSectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(source.name, style = MaterialTheme.typography.titleMedium)
                val summary = sourceCategoryLabels(source.capabilities, rule) + listOf(origin, rule.activeRevision, health) +
                    listOfNotNull("已切换镜像".takeIf { source.mirrorDegraded })
                Text(summary.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = rule.enabled, onCheckedChange = onEnabled, enabled = !busy)
        }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "详情与操作") }
        if (expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("源标识  ${rule.sourceId}")
                Text("上一版本  ${rule.previousRevision ?: "—"}")
                Text("当前镜像  ${source.currentMirror ?: "自动选择"}")
                Text("能力  ${source.capabilities.labels()}")
                when (val trust = source.subscriptionTrust) {
                    is SubscriptionTrust.Signed -> Text("发布者  ${trust.publisher} · ${trust.publicKeyFingerprint}")
                    SubscriptionTrust.Unsigned -> Text("未签名来源", color = MaterialTheme.colorScheme.error)
                    null -> Unit
                }
                val error = source.lastError
                if (error != null) SourceErrorRow("最近错误", error) { onError(error) } else Text("最近错误  —")
                source.provenance?.let { ProvenanceDetails(it) } ?: Text("暂无出处与许可证记录")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val context = LocalContext.current
                    source.currentMirror?.let { url ->
                        TextButton(onClick = { BrowserActivity.open(context, url) }) { Text("浏览器打开") }
                    }
                    alternativeRuleOrigin(source)?.let { target ->
                        TextButton(onClick = { onSelectRuleOrigin(target) }, enabled = !busy) {
                            Text(if (target == SourceOriginKind.BUILTIN) "切换到内置" else "切换到订阅")
                        }
                    }
                    TextButton(onClick = onRollback, enabled = !busy && rule.previousRevision != null) { Text("回滚") }
                    TextButton(onClick = onProbe, enabled = !busy) { Text("测速") }
                    TextButton(onClick = onOverride, enabled = !busy) { Text("手动覆盖地址") }
                }
            }
        }
    }
}

private fun SourceCapabilities.labels() = buildList {
    if (search) add("搜索")
    if (detail) add("详情")
    if (magnets) add("本源磁力")
    if (actorSearch) add("演员搜索")
    if (actorWorks) add("演员作品")
    if (magnetSearch) add("磁力搜索")
    if (subtitleSearch) add("字幕搜索")
}.joinToString("、").ifEmpty { "—" }

@Composable
private fun AddressDialog(
    title: String,
    label: String,
    initial: String,
    confirm: String,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    allowBlank: Boolean = false,
    onConfirm: (String) -> Unit,
) {
    var address by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(address, { address = it }, label = { Text(label) },
                    singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (allowBlank || address.isNotBlank()), onClick = { onConfirm(address.trim()) }) {
                Text(if (busy) "正在处理…" else confirm)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

@Composable
internal fun SourceLicensesScreen(sources: List<SourceSummary>, onBack: () -> Unit) {
    val assets = LocalContext.current.assets
    var requested by remember { mutableStateOf<SourceProvenance?>(null) }
    var licenseText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(requested) {
        val selection = requested ?: return@LaunchedEffect
        licenseText = withContext(Dispatchers.IO) {
            runCatching {
                val rows = Json.parseToJsonElement(assets.open("rules/licenses/index.json")
                    .bufferedReader().use { it.readText() }).jsonArray
                val matching = rows.firstOrNull { value ->
                    val row = value.jsonObject
                    row["repo"]?.jsonPrimitive?.content == selection.repo &&
                        row["commit"]?.jsonPrimitive?.content == selection.commit &&
                        row["license"]?.jsonPrimitive?.content == selection.license
                }
                val asset = matching?.jsonObject?.get("asset")?.jsonPrimitive?.content
                if (asset != null && asset.matches(Regex("[a-z0-9.-]+[.]txt"))) {
                    assets.open("rules/licenses/$asset").bufferedReader().use { it.readText() }
                } else null
            }.getOrNull() ?: "此来源的许可全文可从所列仓库查阅。"
        }
    }
    Column(Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg).statusBarsPadding()) {
        SourcePageHeader("开源许可", onBack)
        val licensed = sources.filter { it.provenance != null }
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (licensed.isEmpty()) item { Text("暂无规则来源记录") }
            items(licensed, key = { it.rule.sourceId }) { source ->
                BtSectionCard {
                    Text(source.name, style = MaterialTheme.typography.titleMedium)
                    source.provenance?.let {
                        ProvenanceDetails(it)
                        TextButton(onClick = { licenseText = null; requested = it }) { Text("查看许可全文") }
                    }
                }
            }
        }
    }
    val dismiss = { requested = null; licenseText = null }
    if (requested != null) AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(requested?.license.orEmpty()) },
        text = { Box(Modifier.verticalScroll(rememberScrollState())) { Text(licenseText ?: "正在加载…") } },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
    )
}

internal fun alternativeRuleOrigin(source: SourceSummary): SourceOriginKind? =
    source.availableRuleOrigins.firstOrNull { it != source.rule.originKind }

internal fun sourceCategoryLabels(
    capabilities: SourceCapabilities,
    rule: SourceRuleSummary? = null,
): List<String> = buildList {
    if (capabilities.search || capabilities.detail || capabilities.actorSearch || capabilities.actorWorks) add("资料站")
    if (capabilities.magnetSearch) {
        // A subscription can replace a builtin with the same ID and different content.
        val builtin = rule?.takeIf { it.originKind == SourceOriginKind.BUILTIN }?.sourceId
        add(when (builtin) {
            "btplayer/knaben", "jackett/1337x", "jackett/thepiratebay", "jackett/torrentkitty" -> "综合磁力"
            "jackett/sukebeinyaasi", "jackett/u3c3", "jackett/xxxclub" -> "番号"
            "jackett/dmhy", "jackett/mikan", "jackett/nyaasi" -> "动漫"
            else -> "磁力站"
        })
    }
    if (capabilities.subtitleSearch) add("字幕源")
}

@Composable
private fun ProvenanceDetails(provenance: SourceProvenance) {
    Text("许可证  ${provenance.license}", style = MaterialTheme.typography.bodySmall)
    Text("仓库  ${provenance.repo}", style = MaterialTheme.typography.bodySmall)
    Text("Commit  ${provenance.commit}", style = MaterialTheme.typography.bodySmall)
}
