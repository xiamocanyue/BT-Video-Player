package com.btplayer.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.btplayer.app.BtPlayerApp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.PlaybackHistoryItem
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.MediaRef
import com.btplayer.app.core.model.TorrentEngineDiagnostics
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.core.storage.HashNormalizer
import com.btplayer.app.data.db.PlaybackHistoryEntity
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.domain.FeedPage
import com.btplayer.app.domain.HistoryTorrentPlayback
import com.btplayer.app.domain.SubscriptionPreview
import com.btplayer.app.engine.source.normalizeWorkCode
import com.btplayer.app.engine.source.searchWorkCode
import com.btplayer.app.engine.source.clearSourceCovers
import com.btplayer.app.engine.source.SubtitleLibrary
import com.btplayer.app.ui.detail.MediaLookup
import com.btplayer.app.ui.detail.MediaRouteViewModel
import com.btplayer.app.ui.detail.ActorRouteViewModel
import com.btplayer.app.ui.detail.RouteHandoffs
import com.btplayer.app.ui.home.ParseAction
import com.btplayer.app.ui.home.BatchMagnetRow
import com.btplayer.app.ui.home.MagnetInput
import com.btplayer.app.ui.home.defaultSelectFiles
import com.btplayer.app.ui.home.extractMagnetInputs
import com.btplayer.app.domain.PreviewState
import com.btplayer.app.domain.StorageCleanupSummary
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.domain.TorrentInput
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.ui.detail.MediaExportHelper
import com.btplayer.app.ui.detail.isDetailVideo
import com.btplayer.app.ui.search.DiscoverPager
import com.btplayer.app.ui.search.MagnetPager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

internal sealed interface PendingParse {
    class Torrent(val input: TorrentInput, val action: ParseAction?) : PendingParse
    class Text(val rawText: String) : PendingParse
}

class BtPlayerViewModel(application: Application) : AndroidViewModel(application) {
    private val container = (application as BtPlayerApp).container
    internal val subtitleProviders get() = container.subtitleSearch.providers
    internal val subtitleLibrary by lazy {
        SubtitleLibrary(container.storage, container.torrents, container.subtitleCharsetHelper)
    }

    internal suspend fun saveSubtitleAppearance(style: SubtitleAppearance) {
        container.settings.update { it.copy(subtitleAppearance = style) }
    }

    val settings: StateFlow<AppSettings> = container.settings.settings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppSettings(),
    )

    val cards: StateFlow<List<TorrentCardUiModel>> = container.coordinator.cards
    val engineDiagnostics: StateFlow<TorrentEngineDiagnostics> = container.coordinator.engineDiagnostics

    val history: StateFlow<List<PlaybackHistoryItem>> = container.torrents.observeHistory()
        .map { entities -> entities.mapNotNull(::toHistoryItem) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    internal val sourceCatalog = container.sourceCatalog

    val previewState: StateFlow<PreviewState> = container.previewEngine.state

    private val _storageSummary = MutableStateFlow<StorageCleanupSummary?>(null)
    val storageSummary: StateFlow<StorageCleanupSummary?> = _storageSummary.asStateFlow()

    private val _filesCache = MutableStateFlow<Map<String, List<TorrentFileProgressItem>>>(emptyMap())
    val filesCache: StateFlow<Map<String, List<TorrentFileProgressItem>>> = _filesCache.asStateFlow()

    private val _parseState = MutableStateFlow<TorrentParseState?>(null)
    val parseState: StateFlow<TorrentParseState?> = _parseState.asStateFlow()
    private val _batchMagnets = MutableStateFlow<List<BatchMagnetRow>>(emptyList())
    internal val batchMagnets = _batchMagnets.asStateFlow()
    private val _parseTemporaryTitle = MutableStateFlow<String?>(null)
    internal val parseTemporaryTitle = _parseTemporaryTitle.asStateFlow()

    private val _pendingParse = MutableStateFlow<PendingParse?>(null)
    internal val pendingParse = _pendingParse.asStateFlow()
    private val _requestedParseAction = MutableStateFlow<ParseAction?>(null)
    internal val requestedParseAction = _requestedParseAction.asStateFlow()

    private val _initialMagnetText = MutableStateFlow("")
    val initialMagnetText: StateFlow<String> = _initialMagnetText.asStateFlow()

    private val _discoverQuery = MutableStateFlow<String?>(null)
    val discoverQuery = _discoverQuery.asStateFlow()
    private val _literalKeywordSearch = MutableStateFlow(false)
    val literalKeywordSearch = _literalKeywordSearch.asStateFlow()
    internal val keywordMagnets = MagnetPager(viewModelScope, container.discover)
    private var relatedSearch = false
    internal val discoverPager = DiscoverPager(viewModelScope) { page ->
        val query = _discoverQuery.value
        when {
            query == null -> flowOf(FeedPage(emptyList()))
            relatedSearch -> container.discover.searchRelated(query, page)
            else -> container.discover.search(query, page)
        }
    }
    internal val recentSourceSearches = container.settings.recentSourceSearches
    private val mediaRoutes = RouteHandoffs<MediaLookup>()
    private val actorRoutes = RouteHandoffs<ActorCandidate>()
    private var lastSourceVersions: List<Pair<String, String>>? = null

    private val _readdingHistoryMediaKey = MutableStateFlow<String?>(null)
    val readdingHistoryMediaKey: StateFlow<String?> = _readdingHistoryMediaKey.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = _messages.asSharedFlow()

    private var parseJob: Job? = null
    private var lastParseInput: TorrentInput? = null

    init {
        viewModelScope.launch {
            runCatching { container.settings.migrateDefaultsIfNeeded() }
        }
        refreshStorageSummary()
    }

    fun receiveTorrent(input: TorrentInput) {
        receiveTorrent(input, null)
    }

    internal fun receiveTorrent(input: TorrentInput, action: ParseAction?) {
        _pendingParse.value = PendingParse.Torrent(input, action)
    }

    internal fun receiveMagnetText(text: String) {
        _pendingParse.value = PendingParse.Text(text)
    }

    internal fun startPendingParse(pending: PendingParse) {
        if (!_pendingParse.compareAndSet(pending, null)) return
        if (pending is PendingParse.Text) {
            _initialMagnetText.value = pending.rawText
            startParseMagnet(pending.rawText)
            return
        }
        check(pending is PendingParse.Torrent)
        val input = pending.input
        _requestedParseAction.value = pending.action
        _initialMagnetText.value = (input as? TorrentInput.Magnet)?.uri?.toString().orEmpty()
        startParse(input)
    }

    internal fun consumeParseAction(): Boolean {
        val action = _requestedParseAction.value ?: return false
        return _requestedParseAction.compareAndSet(action, null)
    }

    fun leaveParse() {
        resetParse()
        _initialMagnetText.value = ""
    }

    private val batchItemJobs = java.util.IdentityHashMap<MagnetInput, Job>()

    fun resetParse() {
        _requestedParseAction.value = null
        parseJob?.cancel()
        parseJob = null
        batchItemJobs.values.forEach { it.cancel() }
        batchItemJobs.clear()
        _parseState.value = null
        _batchMagnets.value = emptyList()
        _parseTemporaryTitle.value = null
    }

    fun startParseMagnet(rawText: String) {
        if (rawText.isBlank()) {
            emitMessage("请输入磁力链接")
            return
        }
        val inputs = extractMagnetInputs(rawText)
        if (inputs.isEmpty()) {
            emitMessage("未识别到有效磁力")
            return
        }
        _requestedParseAction.value = null
        if (inputs.size > 1) {
            _initialMagnetText.value = rawText
            startBatchParse(inputs)
        } else {
            val input = inputs.single()
            startParse(TorrentInput.Magnet(Uri.parse(input.uri)), input.temporaryTitle)
        }
    }

    private fun startBatchParse(inputs: List<MagnetInput>) {
        resetParse()
        lastParseInput = null
        val batchConcurrency = Semaphore(4)
        _batchMagnets.value = inputs.map { BatchMagnetRow(it) }
        parseJob = viewModelScope.launch {
            coroutineScope {
                for (input in inputs) {
                    launch {
                        batchConcurrency.withPermit {
                            collectBatchItem(input)
                        }
                    }
                }
            }
        }
    }

    internal fun retryBatchItem(input: MagnetInput) {
        if (_batchMagnets.value.none { it.input === input }) return
        batchItemJobs.remove(input)?.cancel()
        batchItemJobs[input] = viewModelScope.launch {
            try {
                collectBatchItem(input)
            } finally {
                batchItemJobs.remove(input)
            }
        }
    }

    private suspend fun collectBatchItem(input: MagnetInput) {
        fun publish(row: BatchMagnetRow) {
            val rows = _batchMagnets.value
            val index = rows.indexOfFirst { it.input === input }
            if (index < 0) return
            val readyId = (row.state as? TorrentParseState.Ready)?.torrentId
            if (readyId != null && rows.any { it.input !== input && (it.state as? TorrentParseState.Ready)?.torrentId == readyId }) {
                _batchMagnets.value = rows.filterNot { it.input === input }
                return
            }
            _batchMagnets.value = rows.toMutableList().apply { this[index] = row }
        }
        publish(BatchMagnetRow(input))
        var terminal = false
        try {
            container.coordinator.parse(TorrentInput.Magnet(Uri.parse(input.uri))).collect { state ->
                terminal = state is TorrentParseState.Ready || state is TorrentParseState.Failed
                publish(BatchMagnetRow(input, state))
            }
            if (!terminal) publish(BatchMagnetRow(input, failed = true))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            publish(BatchMagnetRow(input, failed = true))
        }
    }

    internal fun stopBatchItem(input: MagnetInput, torrentId: String?) {
        batchItemJobs.remove(input)?.cancel()
        if (torrentId != null) {
            viewModelScope.launch {
                runCatching { container.coordinator.stopParse(torrentId) }
            }
        }
        val rows = _batchMagnets.value
        val index = rows.indexOfFirst { it.input === input }
        if (index >= 0) {
            val existing = rows[index].state
            val diag = when (existing) {
                is TorrentParseState.Resolving -> existing.diagnostics
                is TorrentParseState.Failed -> existing.diagnostics
                is TorrentParseState.Ready -> existing.diagnostics
                null -> null
            }
            val stoppedState = diag?.let {
                TorrentParseState.Failed(EngineError("STOPPED", "已停止解析"), it)
            }
            _batchMagnets.value = rows.toMutableList().apply {
                this[index] = BatchMagnetRow(input, stoppedState, failed = stoppedState == null)
            }
        }
    }

    internal suspend fun pinBatch(selections: List<Pair<String, Set<Int>>>): Boolean = viewModelScope.async {
        val added = hashSetOf<String>()
        for ((torrentId, selectedIndices) in selections) {
            if (selectedIndices.isNotEmpty() && pinSelectedFiles(torrentId, selectedIndices)) {
                added += torrentId
            }
        }
        _batchMagnets.value = _batchMagnets.value.filterNot { (it.state as? TorrentParseState.Ready)?.torrentId in added }
        added.size == selections.size
    }.await()

    fun startParseTorrentDocument(uri: Uri) {
        _requestedParseAction.value = null
        startParse(TorrentInput.TorrentDocument(uri))
    }

    fun retryLastParse() {
        val input = lastParseInput
        if (input == null) {
            emitMessage("请先输入磁力链接或选择 .torrent 文件")
            return
        }
        startParse(input, _parseTemporaryTitle.value)
    }

    fun stopCurrentParse() {
        val resolving = _parseState.value as? TorrentParseState.Resolving
        val torrentId = resolving?.diagnostics?.torrentId
        if (torrentId != null) {
            viewModelScope.launch {
                runCatching { container.coordinator.stopParse(torrentId) }
            }
        } else {
            resetParse()
        }
    }

    private fun startParse(input: TorrentInput, temporaryTitle: String? = null) {
        lastParseInput = input
        parseJob?.cancel()
        _batchMagnets.value = emptyList()
        _parseTemporaryTitle.value = temporaryTitle
        _parseState.value = null
        parseJob = viewModelScope.launch {
            try {
                container.coordinator.parse(input).collect { state ->
                    _parseState.value = state
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                emitMessage(e.message ?: "解析失败")
            }
        }
    }

    fun pinDownload(torrentId: String, selectedIndices: Set<Int>) {
        viewModelScope.launch { pinSelectedFiles(torrentId, selectedIndices) }
    }

    suspend fun pinSelectedFiles(torrentId: String, selectedIndices: Set<Int>): Boolean {
        if (selectedIndices.isEmpty()) {
            emitMessage("请至少选择一个文件")
            return false
        }
        return runAction("已加入首页下载书架") {
            container.coordinator.pinDownload(torrentId, selectedIndices)
            refreshStorageSummary()
        }
    }

    fun pauseAllDownloads() {
        viewModelScope.launch { runAction("已暂停全部下载") { container.coordinator.pauseAllDownloads() } }
    }

    fun resumeAllDownloads() {
        viewModelScope.launch { runAction("已恢复全部下载") { container.coordinator.resumeAllDownloads() } }
    }

    suspend fun listFiles(torrentId: String): List<TorrentFileProgressItem> {
        val result = container.coordinator.listFiles(torrentId)
        _filesCache.value = _filesCache.value + (torrentId to result)
        return result
    }

    fun exportAllCompletedToDownloads(taskTitle: String, files: List<TorrentFileProgressItem>) {
        val ready = files.mapNotNull { item ->
            val path = item.localFilePath?.takeIf { item.selectedForDownload && item.isComplete } ?: return@mapNotNull null
            val source = File(path).takeIf { it.isFile && it.length() > 0L } ?: return@mapNotNull null
            source to item.relativePath.substringAfterLast('/')
        }
        if (ready.isEmpty()) {
            emitMessage("暂无已下载完成的文件可导出")
            return
        }
        viewModelScope.launch {
            emitMessage("正在导出 ${ready.size} 个文件到手机 Download/BTPlayer/ ...")
            val result = withContext(Dispatchers.IO) {
                MediaExportHelper.exportBatchToDownloads(getApplication(), taskTitle, ready)
            }
            val msg = if (result.failedCount == 0) {
                "已导出 ${result.exportedCount} 个文件到 ${result.targetRelativeDir}"
            } else {
                "已导出 ${result.exportedCount} 个，失败 ${result.failedCount} 个（目标：${result.targetRelativeDir}）"
            }
            emitMessage(msg)
        }
    }

    fun exportSingleFileToDownloads(taskTitle: String, item: TorrentFileProgressItem) {
        val source = item.localFilePath?.takeIf { item.isComplete }?.let(::File)
            ?.takeIf { it.isFile && it.length() > 0L }
        if (source == null) {
            emitMessage("该文件尚未下载完成")
            return
        }
        val name = item.relativePath.substringAfterLast('/')
        viewModelScope.launch {
            try {
                val dest = withContext(Dispatchers.IO) {
                    MediaExportHelper.exportFileToDownloads(getApplication(), source, taskTitle, name)
                }
                emitMessage("已导出到手机 $dest")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                emitMessage(e.message ?: "导出失败")
            }
        }
    }

    fun saveImageToGallery(taskTitle: String, localPath: String?, displayName: String) {
        val source = localPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        if (source == null) {
            emitMessage("图片尚未下载完成")
            return
        }
        viewModelScope.launch {
            try {
                val dest = withContext(Dispatchers.IO) {
                    MediaExportHelper.saveImageToGallery(getApplication(), source, taskTitle, displayName)
                }
                emitMessage("已保存到相册 $dest")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                emitMessage(e.message ?: "保存图片失败")
            }
        }
    }

    fun pinSingleFileDownload(torrentId: String, fileIndex: Int) {
        viewModelScope.launch {
            runAction("已加入首页下载书架") {
                container.torrentEngine.pinSingleFileDownload(TorrentFileRef(torrentId, fileIndex))
                refreshStorageSummary()
            }
        }
    }

    fun setFileSelected(
        torrentId: String,
        fileIndex: Int,
        selected: Boolean,
        onUpdated: () -> Unit = {},
    ) {
        val hint = if (selected) "已加入下载" else "已更新文件下载选择"
        viewModelScope.launch {
            val ok = runAction(hint) {
                container.coordinator.setFileSelected(torrentId, fileIndex, selected)
                listFiles(torrentId)
                refreshStorageSummary()
            }
            if (ok) onUpdated()
        }
    }

    suspend fun readdFromHistory(item: PlaybackHistoryItem): HistoryTorrentPlayback? {
        val key = item.mediaKey.encoded
        if (!_readdingHistoryMediaKey.compareAndSet(null, key)) {
            emitMessage("正在恢复另一条历史记录，请稍候")
            return null
        }
        return try {
            emitMessage("正在重新解析历史种子并准备续播…")
            val playback = container.coordinator.readdFromHistory(key)
            refreshStorageSummary()
            playback
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            emitMessage(e.message ?: "无法重新添加历史种子")
            null
        } finally {
            _readdingHistoryMediaKey.compareAndSet(key, null)
        }
    }

    fun toggleRunIntent(card: TorrentCardUiModel) {
        val next = if (card.userRunIntent == UserRunIntent.RUN) UserRunIntent.PAUSE else UserRunIntent.RUN
        val hint = if (next == UserRunIntent.RUN) "已恢复下载" else "下载已暂停（正在播放时仍会按需取片）"
        viewModelScope.launch {
            runAction(hint) {
                container.coordinator.setRunIntent(card.torrentId, next)
            }
        }
    }

    fun stopNetwork(card: TorrentCardUiModel) {
        viewModelScope.launch {
            runAction("已停止联网，仅从本地已校验分片读取") {
                container.coordinator.setNetworkStopped(card.torrentId, true)
            }
        }
    }

    fun cleanVideoData(card: TorrentCardUiModel) {
        viewModelScope.launch {
            runAction("已清理下载文件，观看历史与恢复入口已保留") {
                container.coordinator.cleanVideoData(card.torrentId)
                _filesCache.value = _filesCache.value - card.torrentId
                refreshStorageSummary()
            }
        }
    }

    fun redownloadTask(card: TorrentCardUiModel) {
        viewModelScope.launch {
            runAction("已恢复下载任务") {
                container.coordinator.setRunIntent(card.torrentId, UserRunIntent.RUN)
                refreshStorageSummary()
            }
        }
    }

    fun deleteHistory(item: PlaybackHistoryItem) {
        viewModelScope.launch {
            runAction("已删除该条观看历史") {
                container.torrents.deleteHistory(item.mediaKey.encoded)
            }
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            runAction("已清空全部观看历史") {
                container.torrents.clearAllHistory()
            }
        }
    }

    fun forgetTorrent(card: TorrentCardUiModel) {
        viewModelScope.launch {
            runAction("已删除任务") {
                container.coordinator.forgetTorrent(card.torrentId)
                _filesCache.value = _filesCache.value - card.torrentId
                refreshStorageSummary()
            }
        }
    }

    suspend fun resolvePrimaryFileIndex(torrentId: String): Int? =
        listFiles(torrentId).filter { isDetailVideo(it.relativePath) }
            .maxWithOrNull(compareBy<TorrentFileProgressItem> { it.selectedForDownload }.thenBy { it.sizeBytes })
            ?.fileIndex

    suspend fun resolveResumePositionMs(mediaKey: PlaybackMediaKey): Long {
        return container.torrents.findHistory(mediaKey.encoded)?.positionMs ?: 0L
    }

    fun startPreview(torrentId: String, fileIndex: Int, relaxBudget: Boolean = false) {
        viewModelScope.launch {
            try {
                container.previewEngine.start(TorrentFileRef(torrentId, fileIndex), relaxBudget = relaxBudget)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                emitMessage(e.message ?: "启动预览失败")
            }
        }
    }

    fun cancelPreview() {
        viewModelScope.launch {
            runCatching { container.previewEngine.cancel() }
        }
    }

    suspend fun buildSafeShareText(torrentId: String): String? {
        val record = container.torrents.find(torrentId) ?: return null
        if (record.isPrivate == true) {
            emitMessage("私有种子默认禁止分享带凭据地址")
            return null
        }
        val aliases = container.torrents.aliases(torrentId)
            .map { TorrentHashAlias(it.hashKind, it.hashBytes) }
        if (aliases.isEmpty()) {
            emitMessage("当前任务尚无完整哈希，无法生成分享短磁力")
            return null
        }
        val shortMagnet = HashNormalizer.shortMagnet(aliases)
        val header = listOfNotNull(record.code, record.title.takeIf { it.isNotBlank() }).joinToString(" · ")
        return if (header.isNotBlank()) "$header\n$shortMagnet" else shortMagnet
    }

    fun submitDiscoverSearch(query: String): String? {
        val trimmed = query.trim()
        val links = extractMagnetInputs(trimmed)
        if (links.isNotEmpty() || trimmed.contains("magnet:?", ignoreCase = true)) {
            if (links.isNotEmpty()) receiveMagnetText(trimmed)
            else emitMessage("未识别到有效磁力")
            return null
        }
        if (trimmed.length > 512) {
            emitMessage("搜索关键词不能超过 512 个字符")
            return null
        }
        _literalKeywordSearch.value = false
        relatedSearch = false
        _discoverQuery.value = trimmed.takeIf { it.isNotEmpty() }
        if (trimmed.isNotBlank()) viewModelScope.launch { container.settings.rememberSourceSearch(trimmed) }
        refreshSearch()
        return searchWorkCode(trimmed)
    }

    fun searchLiteralKeyword(query: String) = searchAsKeyword(query, related = false)

    internal fun searchRelated(query: String) = searchAsKeyword(query, related = true)

    // Source-provided names and tags are plain text. Never dispatch them as links or magnets.
    private fun searchAsKeyword(query: String, related: Boolean) {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.length > 512) return
        relatedSearch = related
        _literalKeywordSearch.value = !related
        _discoverQuery.value = trimmed
        viewModelScope.launch { container.settings.rememberSourceSearch(trimmed) }
        refreshSearch()
    }

    internal fun clearSourceSearchHistory() {
        viewModelScope.launch { container.settings.clearSourceSearchHistory() }
    }

    internal fun clearDiscoverSearch() {
        relatedSearch = false
        _discoverQuery.value = null
        _literalKeywordSearch.value = false
        discoverPager.clear()
        keywordMagnets.start(null)
    }

    fun refreshSearch() {
        discoverPager.refresh()
        val query = _discoverQuery.value
        val literal = _literalKeywordSearch.value || relatedSearch
        keywordMagnets.start(query?.takeIf { literal || searchWorkCode(it) == null }, literal = literal)
    }

    internal fun ensureSearch(sourceVersions: List<Pair<String, String>>) {
        if (lastSourceVersions == sourceVersions) return
        lastSourceVersions = sourceVersions
        refreshSearch()
    }

    // Keep source-specific references in memory and pass only an opaque key to Navigation.
    internal fun mediaRouteKey(item: DiscoverFeedItem): String {
        val lookup = MediaLookup(MediaRef(item.sourceId, item.stableMediaId), item.code?.let(::normalizeWorkCode))
        return UUID.randomUUID().toString().also { mediaRoutes.put(it, lookup) }
    }

    internal fun codeRouteKey(code: String, rawQuery: String? = null): String =
        UUID.randomUUID().toString().also { mediaRoutes.put(it, MediaLookup(null, code, rawQuery)) }

    internal fun actorRouteKey(actor: ActorCandidate): String =
        UUID.randomUUID().toString().also { actorRoutes.put(it, actor) }

    internal fun mediaRoute(key: String?) = MediaRouteViewModel(mediaRoutes.take(key), container.discover)
    internal fun actorRoute(key: String?) = ActorRouteViewModel(actorRoutes.take(key), container.discover)
    internal suspend fun confirmSourceSubscription(preview: SubscriptionPreview) =
        viewModelScope.async { sourceCatalog.confirmSubscription(preview) }.await()

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            try {
                container.settings.update(transform)
            } catch (e: Exception) {
                emitMessage(e.message ?: "设置参数无效")
            }
        }
    }

    fun refreshStorageSummary() {
        viewModelScope.launch {
            runCatching {
                val volumes = container.torrents.findVolumeIds()
                _storageSummary.value = container.storage.cleanupSummary(volumes)
            }
        }
    }

    fun clearAllPinnedPayloads() {
        clearPayloads(RetentionIntent.PINNED)
    }

    private fun clearPayloads(retention: RetentionIntent) {
        val ids = cards.value.filter {
            // V7-34 A1: parse-only records are not download tasks; cleaning one would turn it into a restorable task.
            it.retention == retention && it.inDownloadList &&
                it.lifecycle !in setOf(TorrentLifecycle.DELETED, TorrentLifecycle.DELETING)
        }.map { it.torrentId }
        viewModelScope.launch {
            var cleared = 0
            for (id in ids) {
                try {
                    container.coordinator.cleanVideoData(id)
                    cleared++
                } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                    // Report the missing confirmation in the batch result.
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The remaining tasks can still be cleaned.
                }
            }
            refreshStorageSummary()
            val pending = ids.size - cleared
            emitMessage(if (pending == 0) "已清理 ${cleared} 个任务的本地文件" else "已清理 ${cleared} 个任务，${pending} 个未确认完成")
        }
    }

    fun clearPreviewAndCoverCache() {
        viewModelScope.launch {
            runAction("已清理预览图与封面缓存") {
                // V7-34 A11: the coordinator keeps referenced covers and the previews of existing torrents.
                container.coordinator.clearPreviewAndCoverCache()
                withContext(Dispatchers.IO) { container.coverImageLoader.clearSourceCovers() }
                refreshStorageSummary()
            }
        }
    }

    fun clearShareExports() {
        viewModelScope.launch {
            runAction("已清理分享临时导出文件") {
                val dirs = container.storage.cacheDirectories()
                withContext(Dispatchers.IO) {
                    deleteDirectoryContents(dirs.shareExports)
                }
                refreshStorageSummary()
            }
        }
    }

    fun emitMessage(text: String) {
        _messages.tryEmit(text)
    }

    private suspend fun runAction(successMessage: String, block: suspend () -> Unit): Boolean =
        try {
            block()
            emitMessage(successMessage)
            true
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            emitMessage("操作超时，尚未确认完成")
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            emitMessage(e.message ?: "操作失败")
            false
        }

    private suspend fun com.btplayer.app.data.db.TorrentRepository.findVolumeIds(): Set<String> {
        return cards.value.mapNotNull { find(it.torrentId)?.storageVolumeId }.toSet()
    }

    private fun deleteDirectoryContents(dir: File) {
        dir.listFiles()?.forEach { child ->
            if (child.name == ".nomedia") return@forEach
            child.deleteRecursively()
        }
    }

    private fun toHistoryItem(entity: PlaybackHistoryEntity): PlaybackHistoryItem? {
        val target = when {
            entity.torrentId != null && entity.fileIndex != null ->
                PlaybackTarget.Torrent(TorrentFileRef(entity.torrentId, entity.fileIndex))
            entity.localUri != null -> {
                val key = PlaybackMediaKey.parse(entity.mediaKey) as? PlaybackMediaKey.Local ?: return null
                PlaybackTarget.Local(key.importId, Uri.parse(entity.localUri))
            }
            else -> return null
        }
        return PlaybackHistoryItem(
            target = target,
            positionMs = entity.positionMs,
            durationMs = entity.durationMs,
            title = entity.title,
            coverPath = entity.coverPath,
            updatedAt = entity.updatedAt,
        )
    }

}
