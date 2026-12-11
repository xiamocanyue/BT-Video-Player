package com.btplayer.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.btplayer.app.BtPlayerApp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.FollowedActorItem
import com.btplayer.app.core.model.PlaybackHistoryItem
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.SharePayload
import com.btplayer.app.core.model.TorrentEngineDiagnostics
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.core.storage.HashNormalizer
import com.btplayer.app.data.db.FollowedActorEntity
import com.btplayer.app.data.db.PlaybackHistoryEntity
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.domain.HistoryTorrentPlayback
import com.btplayer.app.domain.SubscriptionPreview
import com.btplayer.app.ui.detail.MediaRouteViewModel
import com.btplayer.app.ui.detail.ActorRouteViewModel
import com.btplayer.app.ui.detail.RouteHandoffs
import com.btplayer.app.ui.home.ParseAction
import com.btplayer.app.domain.PreviewState
import com.btplayer.app.domain.StorageCleanupSummary
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.domain.TorrentInput
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.ui.detail.MediaExportHelper
import com.btplayer.app.ui.detail.isDetailVideo
import com.btplayer.app.ui.search.DiscoverFeedTab
import com.btplayer.app.ui.search.DiscoverPager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

internal class PendingParse(val input: TorrentInput, val action: ParseAction?)

class BtPlayerViewModel(application: Application) : AndroidViewModel(application) {
    private val container = (application as BtPlayerApp).container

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

    val followedActors: StateFlow<List<FollowedActorItem>> = container.followedActors.observeAll()
        .map { entities -> entities.map(::toActorItem) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    internal val sourceCatalog = container.sourceCatalog

    val previewState: StateFlow<PreviewState> = container.previewEngine.state

    private val _storageSummary = MutableStateFlow<StorageCleanupSummary?>(null)
    val storageSummary: StateFlow<StorageCleanupSummary?> = _storageSummary.asStateFlow()

    private val _filesCache = MutableStateFlow<Map<String, List<TorrentFileProgressItem>>>(emptyMap())
    val filesCache: StateFlow<Map<String, List<TorrentFileProgressItem>>> = _filesCache.asStateFlow()

    private val _parseState = MutableStateFlow<TorrentParseState?>(null)
    val parseState: StateFlow<TorrentParseState?> = _parseState.asStateFlow()

    private val _pendingParse = MutableStateFlow<PendingParse?>(null)
    internal val pendingParse = _pendingParse.asStateFlow()
    private val _requestedParseAction = MutableStateFlow<ParseAction?>(null)
    internal val requestedParseAction = _requestedParseAction.asStateFlow()

    private val _initialMagnetText = MutableStateFlow("")
    val initialMagnetText: StateFlow<String> = _initialMagnetText.asStateFlow()

    private val _selectedDiscoverTab = MutableStateFlow(DiscoverFeedTab.DAILY)
    val selectedDiscoverTab: StateFlow<DiscoverFeedTab> = _selectedDiscoverTab.asStateFlow()

    private val _discoverQuery = MutableStateFlow<String?>(null)
    val discoverQuery = _discoverQuery.asStateFlow()
    internal val discoverPager = DiscoverPager(viewModelScope) { page ->
        val query = _discoverQuery.value
        if (query == null) container.discover.feed(_selectedDiscoverTab.value.kind, page)
        else container.discover.search(query, page)
    }
    private val mediaRoutes = RouteHandoffs<SharePayload.SourceMedia>()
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
        _pendingParse.value = PendingParse(input, action)
    }

    internal fun startPendingParse(pending: PendingParse) {
        if (!_pendingParse.compareAndSet(pending, null)) return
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

    fun resetParse() {
        _requestedParseAction.value = null
        parseJob?.cancel()
        parseJob = null
        _parseState.value = null
    }

    fun startParseMagnet(rawText: String) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            emitMessage("请输入磁力链接")
            return
        }
        val uri = Uri.parse(trimmed)
        _requestedParseAction.value = null
        startParse(TorrentInput.Magnet(uri))
    }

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
        startParse(input)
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

    private fun startParse(input: TorrentInput) {
        lastParseInput = input
        parseJob?.cancel()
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

    fun selectDiscoverTab(tab: DiscoverFeedTab) {
        if (_selectedDiscoverTab.value == tab && _discoverQuery.value == null) return
        _selectedDiscoverTab.value = tab
        _discoverQuery.value = null
        refreshDiscover()
    }

    fun submitDiscoverSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.startsWith("magnet:?", ignoreCase = true)) {
            receiveTorrent(TorrentInput.Magnet(Uri.parse(trimmed)))
            return
        }
        _discoverQuery.value = trimmed.takeIf { it.isNotEmpty() }
        refreshDiscover()
    }

    fun refreshDiscover() {
        discoverPager.refresh()
    }

    internal fun ensureDiscover(sourceVersions: List<Pair<String, String>>) {
        if (lastSourceVersions == sourceVersions) return
        lastSourceVersions = sourceVersions
        refreshDiscover()
    }

    // Keep source-specific references in memory and pass only an opaque key to Navigation.
    internal fun mediaRouteKey(item: DiscoverFeedItem): String {
        val ref = SharePayload.SourceMedia(item.sourceId, item.stableMediaId)
        return UUID.randomUUID().toString().also { mediaRoutes.put(it, ref) }
    }

    internal fun actorRouteKey(actor: ActorCandidate): String =
        UUID.randomUUID().toString().also { actorRoutes.put(it, actor) }

    internal fun mediaRoute(key: String?) = MediaRouteViewModel(mediaRoutes.take(key), container.discover)
    internal fun actorRoute(key: String?) = ActorRouteViewModel(actorRoutes.take(key), container.discover)
    internal suspend fun confirmSourceSubscription(preview: SubscriptionPreview) =
        viewModelScope.async { sourceCatalog.confirmSubscription(preview) }.await()

    fun refreshFollowedActors() {
        emitMessage("关注演员刷新将在 Phase 3 接入")
    }

    fun unfollowActor(actor: FollowedActorItem) {
        viewModelScope.launch {
            runAction("已取消关注 ${actor.displayName}") {
                container.followedActors.unfollow(actor.sourceId, actor.actorKey)
            }
        }
    }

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
            entity.sourceId != null && entity.stableMediaId != null ->
                PlaybackTarget.Online(entity.sourceId, entity.stableMediaId)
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

    private fun toActorItem(entity: FollowedActorEntity): FollowedActorItem = FollowedActorItem(
        sourceId = entity.sourceId,
        actorKey = entity.actorKey,
        displayName = entity.displayName,
        profileRef = entity.profileRef,
        avatarRef = entity.avatarRef,
        lastSeenReleaseId = entity.lastSeenReleaseId,
        latestObservedReleaseId = entity.latestObservedReleaseId,
        lastCheckedAt = entity.lastCheckedAt,
    )
}
