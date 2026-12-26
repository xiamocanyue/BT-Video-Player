package com.btplayer.app.engine.bt

import android.app.ActivityManager
import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.DownloadCounters
import com.btplayer.app.core.model.DownloadDiagnostics
import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.core.model.PieceWaitReport
import com.btplayer.app.core.model.PieceWaitResult
import com.btplayer.app.core.model.TargetPieceDiagnostics
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.ParseDiagnostics
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.RuntimeTransferStats
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.engine.preview.PosterCover
import com.btplayer.app.engine.preview.PreviewFrameCache
import com.btplayer.app.engine.preview.PreviewSlotPlan
import com.btplayer.app.engine.player.ContainerMediaIndex
import com.btplayer.app.engine.player.ContainerSeekIndex
import com.btplayer.app.engine.player.IndexedContainer
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.TorrentEngineDiagnostics
import com.btplayer.app.core.model.TorrentFocusReason
import com.btplayer.app.core.model.TorrentPauseReason
import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.core.network.NetworkPolicyMonitor
import com.btplayer.app.core.network.PublicTrackerCatalog
import com.btplayer.app.core.network.TorrentPrivacy
import com.btplayer.app.core.storage.HashNormalizer
import com.btplayer.app.core.storage.MagnetPeer
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.core.storage.TorrentDirectories
import com.btplayer.app.data.db.HybridMergeResult
import com.btplayer.app.data.db.TorrentEntity
import com.btplayer.app.data.db.TorrentRepository
import com.btplayer.app.data.db.VerifiedTorrentMetadata
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.data.settings.AppSettingsStore
import com.btplayer.app.data.storage.AtomicSnapshot
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.HistoryTorrentPlayback
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.domain.TorrentCoordinatorApi
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.domain.TorrentInput
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.torrent.TorrentForegroundService
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.PieceIndexBitfield
import org.libtorrent4j.StorageMode
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.swig.file_storage
import org.libtorrent4j.swig.client_data_t
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.int_byte_pair
import org.libtorrent4j.swig.int_byte_pair_vector
import org.libtorrent4j.swig.libtorrent

data class DownloadActivity(
    val activeTasks: Int = 0,
    val bytesPerSecond: Long = 0,
    val percent: Int? = null,
    val waitingTasks: Int = 0,
    val waitingForWifi: Int = 0,
)

internal const val PREVIEW_TIMEOUT_MS = 300_000L
internal class BatchResumeFailure(count: Int) : IOException("有 $count 个任务未能恢复，请检查任务状态")

internal class PreviewBlockedByPlayback : PieceUnavailable("BT 流式播放中，请在播放结束后重试预览。")

internal data class CompletedPayload(val file: File, val ref: TorrentReadRef, val pieceLengthBytes: Long)
internal data class FilePieceSnapshot(
    val fileOffset: Long,
    val fileSize: Long,
    val pieceLength: Int,
    val firstPiece: Int,
    val verified: BooleanArray,
) {
    fun isVerified(piece: Int): Boolean {
        val idx = piece - firstPiece
        return idx in verified.indices && verified[idx]
    }
}

internal data class PreviewBufferState(
    val pieceLengthBytes: Long,
    val fileOffsetInPiece: Long,
    val readyOffsets: Set<Long>,
    val headTailReady: Boolean,
    val waitingForPlan: Boolean,
    val budgetExhausted: Boolean,
    val progressRevision: Long,
    val startupReady: Int,
    val startupTotal: Int,
    val bytesPerSecond: Long,
    val chargedBytes: Long,
    val missingPiece: Int?,
    val expandedStartupBytes: Long?,
    val verifiedPieces: Set<Int> = emptySet(),
    val fileOffsetBytes: Long = 0L,
)

/** Every handle and every native mutation belongs to this mailbox. */
class TorrentCoordinator internal constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val repo: TorrentRepository,
    internal val settingsStore: AppSettingsStore,
    private val storage: StorageManager,
    private val snapshots: AtomicSnapshot,
    private val network: NetworkPolicyMonitor,
    private val trackers: PublicTrackerCatalog,
    private val resumeStore: ResumeDataStore,
    private val newScheduler: (Int) -> PieceScheduler,
) : TorrentCoordinatorApi {
    private val app = context.applicationContext
    private val cache = PublicMetadataCacheClient(OkHttpClient())
    private val mailbox = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val dhtSnapshots = Channel<ByteArray>(Channel.CONFLATED)
    private val sequence = AtomicLong()
    private val pool = PiecePool()
    private val downloadLog = DownloadLogSampler()
    private val bandwidthCoordinator = BandwidthCoordinator()
    private val mediaIndexCache = java.util.concurrent.ConcurrentHashMap<MediaIndexCacheKey, ContainerMediaIndex>()
    private val native by lazy {
        NativeTorrentSession(pool, ::snapshotLimit) { event -> post { receive(event) } }
    }
    private val tasks = mutableMapOf<String, Task>()
    private val refs = mutableMapOf<Long, Reference>()
    private val pending = mutableSetOf<PieceWaiter>()
    private val cleanup = mutableMapOf<String, Cleanup>()
    private val cachedRangeWatches = mutableMapOf<TorrentFileRef, CachedRangeWatch>()
    private val stopped = mutableSetOf<String>()
    private val errors = mutableMapOf<String, EngineError>()
    private val storageBlocks = mutableSetOf<String>()
    // All state used by the first observer callback must exist before init launches the mailbox.
    private val cardState = TorrentCardState()
    override val cards: StateFlow<List<TorrentCardUiModel>> = cardState.cards
    private val mutableDiagnostics = MutableStateFlow(TorrentEngineDiagnostics())
    override val engineDiagnostics: StateFlow<TorrentEngineDiagnostics> = mutableDiagnostics
    private val mutableDownload = MutableStateFlow(DownloadActivity())
    val downloadActivity: StateFlow<DownloadActivity> = mutableDownload
    val pieceReader = PieceReader(this)

    private var records = emptyList<TorrentEntity>()
    private var settings: AppSettings? = null
    private var initialized = false
    private var started = false
    private var serviceActive = false
    private val foregroundLimit = AtomicBoolean()
    private var binding: NetworkBinding? = null
    private var listenPort = 0
    private var listenPortRetries = 0
    private var lastMaintenance = 0L
    private var lastSnapshot = 0L

    init {
        scope.launch(Dispatchers.IO) {
            for (bytes in dhtSnapshots) {
                try {
                    resumeStore.writeDht(bytes) { NativeTorrentSession.decodeDht(it) != null }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DiagnosticLog.w("BtTorrent", "DHT snapshot write failed · ${DiagnosticLog.errorSummary(error)}")
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            // Only this single consumer coroutine touches it, so it needs no synchronisation.
            var lastFailureLogMs = 0L
            for (work in mailbox) {
                try {
                    work()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A command reports its own failure. A background tick must leave the mailbox alive.
                    // Fire-and-forget posts (e.g. postPlaybackSeek) have no caller to report to, so leave a rate-limited trace.
                    val now = System.currentTimeMillis()
                    if (now - lastFailureLogMs >= 30_000L) {
                        lastFailureLogMs = now
                        DiagnosticLog.w("BtTorrent", "Mailbox action failed · ${DiagnosticLog.errorSummary(error)}")
                    }
                }
            }
        }
        scope.launch {
            repo.observeTorrents().collect {
                post {
                    // Read inside the mailbox so a queued Room emission cannot undo a newer write.
                    records = repo.observeTorrents().first()
                    publishCards()
                }
            }
        }
        scope.launch {
            settingsStore.settings.collect { value -> post { settings = value; applyPolicy() } }
        }
        scope.launch {
            network.state.collect { post { applyPolicy() } }
        }
        post { ensureInitialized() }
        scope.launch { runCatching { reconcileOnStartup() } }
        scope.launch {
            while (true) {
                delay(200)
                call {
                    try {
                        tick()
                    } catch (_: Exception) {
                        // A temporarily unavailable volume must not stop future polling.
                    }
                }
            }
        }
    }

    override fun parse(input: TorrentInput) = flow {
        val watchId = sequence.incrementAndGet()
        val request = try {
            when (input) {
            is TorrentInput.Magnet -> {
                val magnet = HashNormalizer.parseMagnet(input.uri.toString())
                ParseRequest(magnet.aliases, magnet.trackers, null, magnet.webSeeds, magnet.peerHints)
            }
            is TorrentInput.TorrentDocument -> {
                val bytes = withContext(Dispatchers.IO) {
                    require(input.uri.scheme == "content" || input.uri.scheme == "file")
                    app.contentResolver.openInputStream(input.uri)?.use { it.readBoundedTorrent() }
                        ?: throw IOException("Torrent document is unavailable")
                }
                ParseRequest(emptyList(), emptyList(), bytes)
            }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emit(TorrentParseState.Failed(EngineError("INVALID_TORRENT_INPUT", "无法读取磁力或种子文件"),
                ParseDiagnostics(0, null, 0, 0, 0)))
            return@flow
        }
        try {
            val watch = try {
                call { beginParse(request, watchId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emit(TorrentParseState.Failed(EngineError("TORRENT_OPEN_FAILED", "无法打开或验证种子"),
                    ParseDiagnostics(0, null, 0, 0, 0)))
                return@flow
            }
            watch.state.takeWhile { state ->
                val output = if (state is TorrentParseState.Ready && !watch.verified.containsAll(request.aliases)) {
                    TorrentParseState.Failed(EngineError("HASH_MISMATCH", "种子元数据与输入哈希不一致"), state.diagnostics)
                } else state
                emit(output)
                output is TorrentParseState.Resolving
            }.collect()
        } finally {
            post {
                tasks.values.firstOrNull { watchId in it.watchers }?.let {
                    it.watchers.remove(watchId)
                    if (!it.wantsMetadata()) {
                        it.backgroundSearch = false
                        it.cacheJob?.cancel()
                    }
                    applyTask(it)
                }
            }
        }
    }

    override suspend fun stopParse(torrentId: String) = call {
        val task = tasks[torrentId] ?: return@call
        if (task.files.isNotEmpty() || task.parse.state.value !is TorrentParseState.Resolving) return@call
        task.resumeAfterMetadata = false
        failParse(task, "METADATA_STOPPED", "已停止搜索种子元数据")
        applyTask(task)
        publishCards()
    }

    override suspend fun pinDownload(torrentId: String, selectedFileIndices: Set<Int>) =
        pinFiles(torrentId) { selectedFileIndices.toSet() }

    suspend fun pinSingleFileDownload(file: TorrentFileRef) = pinFiles(file.torrentId) { task ->
        task.selected + file.fileIndex + pinnableCompanions(task, file.fileIndex)
    }

    private suspend fun pinFiles(torrentId: String, select: suspend (Task) -> Set<Int>) = call {
        ensureInitialized()
        val task = readyTask(torrentId, reopenIntent = UserRunIntent.RUN)
        val selected = select(task)
        check(repo.pinDownload(task.identity, selected, time()))
        stopped.remove(torrentId)
        refreshRecord(torrentId)
        task.selected = selected
        refreshFileProgress(task)
        refreshFilePriorities(task, force = true)
        applyTask(task)
        if (task.verifiedSelectedBytes() > 0) requestSnapshot(task)
        applyPolicy()
        requestForeground()
        publishCards()
    }

    fun onAppBackgrounded() = post {
        pool.trimIdle(backgrounded = true)
        if (!initialized) return@post
        DiagnosticLog.i("BtTorrent", "App backgrounded; requesting resume snapshots")
        for (task in tasks.values) {
            refreshFileProgress(task, trackCompletions = false)
            requestSnapshot(task, flush = true)
        }
    }

    suspend fun completedPayloadFile(file: TorrentFileRef): File? = call {
        val task = findCompletedTask(file) ?: return@call null
        completedPayloadFile(task, file.fileIndex)
    }

    /** Verification and acquisition share one mailbox turn, so cleanup can't race them. */
    internal suspend fun acquireCompletedPayload(
        file: TorrentFileRef, playback: Boolean = false, onRevoke: () -> Unit,
    ): CompletedPayload? {
        val id = sequence.incrementAndGet()
        try {
            return call {
                val task = findCompletedTask(file) ?: return@call null
                val path = completedPayloadFile(task, file.fileIndex) ?: return@call null
                if (playback) pinOnPlayback(task, file.fileIndex)
                val sizeBytes = task.files[file.fileIndex].layout.sizeBytes
                val ref = TorrentReadRef(file, sizeBytes, id, task.generation, Job(), release = ::releaseRef)
                registerRef(task, ref, preview = false, onRevoke, playback)
                if (playback) applyTask(task)
                CompletedPayload(path, ref, task.pieceLength.toLong())
            }
        } catch (failure: Throwable) {
            releaseRef(id)
            throw failure
        }
    }

    /** An ignored file can still be fully present in libtorrent's part file via shared pieces. */
    internal suspend fun acquirePartFile(file: TorrentFileRef, maxBytes: Int): Pair<String, TorrentReadRef>? {
        val id = sequence.incrementAndGet()
        try {
            return call {
                val task = activeTask(file.torrentId) ?: return@call null
                val entry = task.files.getOrNull(file.fileIndex) ?: return@call null
                val layout = entry.layout
                if (layout.isPadding || layout.sizeBytes !in 1L..maxBytes.toLong() ||
                    task.handle.filePriority(file.fileIndex) != Priority.IGNORE
                ) return@call null
                val first = pieceAt(task, entry, 0L)
                val last = pieceAt(task, entry, layout.sizeBytes - 1)
                val complete = withPieceSnapshot(task) { bits ->
                    last < bits.size() && (first..last).all { bits.getBit(it) }
                }
                if (!complete) return@call null
                if (!restoredPartsAvailable(task, entry)) throw PieceUnavailable("Incomplete restored part file")
                val ref = TorrentReadRef(file, layout.sizeBytes, id, task.generation, Job(), release = ::releaseRef)
                registerRef(task, ref, preview = false, onRevoke = {})
                layout.relativePath.substringAfterLast('/') to ref
            }
        } catch (error: Throwable) {
            releaseRef(id)
            throw error
        }
    }

    private suspend fun findCompletedTask(file: TorrentFileRef): Task? {
        ensureInitialized()
        if (file.torrentId in cleanup || repo.find(file.torrentId)?.lifecycle != TorrentLifecycle.READY) return null
        return try {
            readyTask(file.torrentId)
        } catch (_: IOException) {
            null
        }
    }

    private fun completedPayloadFile(task: Task, fileIndex: Int): File? {
        val layout = task.files.getOrNull(fileIndex)?.layout?.takeUnless { it.isPadding } ?: return null
        refreshFileProgress(task)
        val verified = task.verifiedBytes(layout)
        if (verified != layout.sizeBytes) return null
        return readablePayload(task, layout, verified)?.let(::File)
    }

    override suspend fun setFileSelected(torrentId: String, fileIndex: Int, selected: Boolean) = call {
        ensureInitialized()
        val task = readyTask(torrentId, reopenIntent = if (selected) UserRunIntent.RUN else null)
        require(task.files.getOrNull(fileIndex)?.layout?.isPadding == false)
        val next = changeFileSelection(task.selected, fileIndex, selected)
        if (next == null) {
            setRunIntentInMailbox(torrentId, UserRunIntent.PAUSE)
        } else if (next != task.selected) {
            // V7-34 A2: same rule as pinOnPlayback. The first selection starts running; later changes keep the user's intent.
            val firstDownload = task.record.retention == RetentionIntent.EPHEMERAL || task.selected.isEmpty()
            val intent = if (firstDownload) UserRunIntent.RUN else task.record.userRunIntent
            check(repo.pinDownload(task.identity, next, time(), intent))
            refreshRecord(torrentId)
            task.selected = next
            if (firstDownload) stopped.remove(torrentId)
            refreshFilePriorities(task, force = true)
            applyPolicy()
            requestSnapshot(task)
            if (intent == UserRunIntent.RUN) requestForeground()
            publishCards()
        }
    }

    override suspend fun setRunIntent(torrentId: String, intent: UserRunIntent) =
        call { setRunIntentInMailbox(torrentId, intent) }

    private suspend fun setRunIntentInMailbox(torrentId: String, intent: UserRunIntent, batch: Boolean = false) {
        ensureInitialized()
        val record = repo.find(torrentId) ?: return
        if (record.lifecycle == TorrentLifecycle.DELETING) return
        if (intent == UserRunIntent.RUN) stopped.remove(torrentId)
        if (record.lifecycle != TorrentLifecycle.DELETED) {
            repo.setRunIntent(record.storageIdentity(), intent, time())
            refreshRecord(torrentId)
        }
        if (intent == UserRunIntent.RUN && (record.lifecycle == TorrentLifecycle.DELETED ||
                record.retention == RetentionIntent.PINNED ||
                tasks[torrentId]?.resumeAfterMetadata == true)
        ) {
            try {
                val task = readyTask(torrentId, reopenIntent = UserRunIntent.RUN)
                ensureDownloadSelection(task)
            } catch (_: CachedMetadataUnavailable) {
                val aliases = storedAliases(torrentId)
                require(aliases.isNotEmpty())
                beginParse(ParseRequest(aliases, emptyList(), null), watchId = null, resumeAfterMetadata = true)
            }
        }
        refreshRecord(torrentId)
        tasks[torrentId]?.let {
            if (intent == UserRunIntent.RUN) it.fileRecovery.manualRun() else it.fileRecovery.cancel()
            if (intent == UserRunIntent.RUN && errors[torrentId]?.code == "NATIVE_TORRENT" && it.handle.isValid) {
                val status = it.handle.status(NativeTorrentSession.STATUS_FLAGS)
                val error = status.errorCode().value
                if (error != 0) it.handle.swig().clear_error()
                if (needsNativeRestart(status.flags().and_(TorrentFlags.PAUSED).non_zero(), error)) {
                    it.running = false
                }
                clearNativeErrorIfRecovered(it, refreshStatus = true)
            }
            applyTask(it)
            requestSnapshot(it, flush = intent == UserRunIntent.PAUSE)
        }
        if (!batch) {
            applyPolicy()
            if (intent == UserRunIntent.RUN) requestForeground()
        }
    }

    override suspend fun listFiles(torrentId: String): List<TorrentFileProgressItem> = call {
        ensureInitialized()
        val record = repo.find(torrentId) ?: return@call emptyList()
        val task = if (record.lifecycle == TorrentLifecycle.READY && torrentId !in cleanup) {
            try {
                readyTask(torrentId)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        } else null
        task?.let { refreshFileProgress(it) }
        repo.files(torrentId).filterNot { it.isPadding }.map { row ->
            val file = row.layout()
            // The native have-bit covers the video too. It cannot attest to a lost subtitle slot.
            val available = task?.takeUnless { file.fileIndex in it.unavailableSubtitles }
            val verified = available?.verifiedBytes(file) ?: 0L
            val complete = available?.fileProgress?.getOrNull(file.fileIndex) != null && verified == file.sizeBytes
            TorrentFileProgressItem(
                file.fileIndex, file.relativePath, file.sizeBytes, file.isPadding, row.selectedForDownload,
                available?.downloadedBytes(file) ?: 0L, available?.let { readablePayload(it, file, verified) }, complete,
            )
        }
    }

    override suspend fun setNetworkStopped(torrentId: String, stopped: Boolean) = call {
        if (stopped) this.stopped.add(torrentId) else this.stopped.remove(torrentId)
        tasks[torrentId]?.let {
            if (stopped) it.cacheJob?.cancel()
            applyTask(it)
            requestSnapshot(it, flush = stopped)
        }
        publishCards()
    }

    override suspend fun cleanVideoData(torrentId: String) {
        withTimeout(30_000) { call { requestCleanup(torrentId, forget = false) }.await() }
    }

    override suspend fun forgetTorrent(torrentId: String) {
        withTimeout(30_000) { call { requestCleanup(torrentId, forget = true) }.await() }
    }

    suspend fun reconcileOnStartup() = call { ensureInitialized() }

    suspend fun foregroundStarted() = call {
        serviceActive = true
        try {
            ensureInitialized()
            applyPolicy()
        } catch (error: Exception) {
            serviceActive = false
            throw error
        }
    }

    fun foregroundEnded(limit: Boolean) {
        if (limit) foregroundLimit.set(true)
        val snapshotDeadline = System.nanoTime() + 1_500_000_000
        post {
            serviceActive = false
            applyPolicy()
            for (task in tasks.values) {
                if (limit && System.nanoTime() - snapshotDeadline >= 0) break
                runCatching { requestSnapshot(task, coalesce = !limit) }
            }
            if (!limit && started && binding?.allowed == true) saveDht()
        }
    }

    override suspend fun pauseAllDownloads() = call {
        ensureInitialized()
        for (record in repo.observeTorrents().first()) {
            if (record.retention == RetentionIntent.PINNED && record.userRunIntent == UserRunIntent.RUN) {
                if (repo.setRunIntent(record.storageIdentity(), UserRunIntent.PAUSE, time())) {
                    refreshRecord(record.torrentId)
                    tasks[record.torrentId]?.let {
                        applyTask(it)
                        requestSnapshot(it, flush = true)
                    }
                }
            }
        }
        publishCards()
    }

    override suspend fun resumeAllDownloads() = call {
        if (foregroundLimit.get() && !appInForeground()) return@call
        ensureInitialized()
        var resumed = 0
        var failed = 0
        for (record in repo.observeTorrents().first()) {
            if (record.retention != RetentionIntent.PINNED || record.lifecycle != TorrentLifecycle.READY) continue
            try {
                if (repo.files(record.torrentId).none { it.selectedForDownload }) continue
                setRunIntentInMailbox(record.torrentId, UserRunIntent.RUN, batch = true)
                resumed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed++
                DiagnosticLog.w("BtTorrent", "Resume failed · ${DiagnosticLog.errorSummary(error)}")
            }
        }
        applyPolicy()
        if (resumed > 0) requestForeground()
        if (failed > 0) throw BatchResumeFailure(failed)
    }

    suspend fun stopAllNetworking() = call {
        stopped.addAll(tasks.keys)
        tasks.values.forEach { it.cacheJob?.cancel(); applyTask(it); requestSnapshot(it, flush = true) }
        for (record in repo.observeTorrents().first()) {
            if (record.retention == RetentionIntent.PINNED &&
                repo.setRunIntent(record.storageIdentity(), UserRunIntent.PAUSE, time())
            ) {
                refreshRecord(record.torrentId)
                tasks[record.torrentId]?.let {
                    applyTask(it)
                }
            }
        }
        if (started && binding?.allowed == true) saveDht()
        publishCards()
    }

    /** An independent reference for a playback session or a single HTTP response. */
    suspend fun acquireReadRef(file: TorrentFileRef, onRevoke: () -> Unit = {}): TorrentReadRef =
        acquire(file, null, null, onRevoke)

    suspend fun openPlaybackSession(file: TorrentFileRef, onRevoke: () -> Unit = {}): TorrentReadRef =
        acquire(file, null, null, onRevoke, playback = true)

    suspend fun hintPlaybackSeek(
        file: TorrentFileRef, estimatedByteOffset: Long?, generation: Long = 0, indexedKeyframe: Boolean = false,
    ) = call {
        val task = activeTask(file.torrentId) ?: return@call
        val layout = task.files.getOrNull(file.fileIndex)?.takeIf { it.layout.sizeBytes > 0 } ?: return@call
        val piece = pieceAt(task, layout, (estimatedByteOffset ?: 0).coerceIn(0, layout.layout.sizeBytes - 1))
        for (owner in refs.values) {
            if (!owner.playback || owner.ref.file != file || owner.ref.generation != task.generation ||
                !owner.ref.lifetime.isActive
            ) continue
            task.scheduler?.hintPlayback(owner.ref.id, piece, generation, indexedKeyframe)
        }
        applyTask(task)
    }

    /**
     * Non-suspending equivalent of [tracePlaybackSeek] followed by [hintPlaybackSeek]. It only enqueues, so a caller
     * that posts it before issuing the player seek is guaranteed (the mailbox is FIFO) that the hint is processed
     * before any read caused by that seek. A null [estimatedByteOffset] records the trace but sends no hint.
     */
    internal fun postPlaybackSeek(
        file: TorrentFileRef, generation: Long, targetMs: Long, estimatedByteOffset: Long?,
        indexedKeyframe: Boolean = false,
    ) {
        post {
            refs.values.filter { it.playback && it.ref.file == file }.forEach {
                it.seekTrace = PlaybackSeekTrace(generation, targetMs)
            }
            if (estimatedByteOffset == null) return@post
            val task = activeTask(file.torrentId) ?: return@post
            val layout = task.files.getOrNull(file.fileIndex)?.takeIf { it.layout.sizeBytes > 0 } ?: return@post
            val piece = pieceAt(task, layout, estimatedByteOffset.coerceIn(0, layout.layout.sizeBytes - 1))
            for (owner in refs.values) {
                if (!owner.playback || owner.ref.file != file || owner.ref.generation != task.generation ||
                    !owner.ref.lifetime.isActive
                ) continue
                task.scheduler?.hintPlayback(owner.ref.id, piece, generation, indexedKeyframe)
            }
            applyTask(task)
        }
    }

    internal suspend fun verifiedPlaybackBytes(file: TorrentFileRef, offset: Long, count: Int): ByteArray {
        val ref = call {
            refs.values.firstOrNull { it.playback && it.ref.file == file && it.ref.lifetime.isActive }?.ref
        } ?: throw PieceUnavailable("Playback reference closed", PieceFailure.CANCELLED)
        return verifiedBytes(ref, offset, count)
    }

    /** Ref-bound verified read usable by both preview and playback index parsing without coupling to playback refs. */
    internal suspend fun verifiedBytesForRef(ref: TorrentReadRef, offset: Long, count: Int): ByteArray {
        val active = call {
            val live = activeTask(ref.file.torrentId)
            live != null && live.generation == ref.generation && ref.id in refs && ref.lifetime.isActive
        }
        if (!active) throw PieceUnavailable("Read reference closed", PieceFailure.CANCELLED)
        return verifiedBytes(ref, offset, count)
    }

    private suspend fun mediaIndexCacheKey(ref: TorrentReadRef): MediaIndexCacheKey? = call {
        val task = activeTask(ref.file.torrentId)?.takeIf { it.generation == ref.generation } ?: return@call null
        MediaIndexCacheKey(
            torrentId = ref.file.torrentId,
            fileIndex = ref.file.fileIndex,
            storageGeneration = task.record.storageGeneration,
            fileSize = ref.sizeBytes,
            indexVersion = ContainerSeekIndex.INDEX_VERSION,
        )
    }

    /** Loads or reuses a parsed [ContainerMediaIndex] off the mailbox & main thread, cached by task/file/gen/size/version. */
    internal suspend fun loadOrCachedMediaIndex(ref: TorrentReadRef, extension: String): ContainerMediaIndex? {
        val key = mediaIndexCacheKey(ref) ?: return null
        mediaIndexCache[key]?.let { return it }
        val parsed = withContext(Dispatchers.IO) {
            ContainerSeekIndex(ref.sizeBytes) { offset, count ->
                verifiedBytesForRef(ref, offset, count)
            }.loadMedia(extension)
        } ?: return null
        mediaIndexCache[key] = parsed
        return parsed
    }

    internal suspend fun loadOrCachedMediaIndexForPlayback(file: TorrentFileRef, extension: String): ContainerMediaIndex? {
        val ref = call {
            refs.values.firstOrNull { it.playback && it.ref.file == file && it.ref.lifetime.isActive }?.ref
        } ?: throw PieceUnavailable("Playback reference closed", PieceFailure.CANCELLED)
        return loadOrCachedMediaIndex(ref, extension)
    }

    internal fun postPlaybackPlan(file: TorrentFileRef, generation: Long, epoch: Long, plan: DualTrackPlan?) {
        post {
            val task = activeTask(file.torrentId) ?: return@post
            for (owner in refs.values) {
                if (!owner.playback || owner.ref.file != file || owner.ref.generation != task.generation ||
                    !owner.ref.lifetime.isActive
                ) continue
                if (plan == null) {
                    task.scheduler?.clearPlaybackPlan(owner.ref.id)
                } else {
                    owner.playbackPaused = plan.paused
                    task.scheduler?.updatePlaybackPlan(owner.ref.id, plan)
                }
            }
            applyTask(task)
            applyBandwidthCoordination()
        }
    }

    @JvmOverloads
    internal fun reportPlaybackMetrics(
        file: TorrentFileRef,
        paused: Boolean,
        continuousPlayableMs: Long?,
        blockedOnMissingPiece: Boolean,
        verifiedToEnd: Boolean = false,
    ) {
        post {
            var changed = false
            var reschedule = false
            val task = activeTask(file.torrentId) ?: return@post
            for (owner in refs.values) {
                if (!owner.playback || owner.ref.file != file || owner.ref.generation != task.generation ||
                    !owner.ref.lifetime.isActive
                ) continue
                if (owner.playbackPaused != paused ||
                    owner.continuousPlayableMs != continuousPlayableMs ||
                    owner.verifiedToEnd != verifiedToEnd ||
                    owner.blockedOnMissingPiece != blockedOnMissingPiece
                ) {
                    owner.playbackPaused = paused
                    if (paused) activeTask(file.torrentId)?.let { current ->
                        val scheduler = current.scheduler
                        if (scheduler?.tailPiece != null) {
                            scheduler.stopTailRecovery()
                            applyWindow(current, false)
                        }
                    }
                    owner.continuousPlayableMs = continuousPlayableMs
                    owner.blockedOnMissingPiece = blockedOnMissingPiece
                    owner.verifiedToEnd = verifiedToEnd
                    changed = true
                }
                if (task.scheduler?.updatePlaybackPressure(owner.ref.id, paused, continuousPlayableMs,
                        blockedOnMissingPiece) == true
                ) reschedule = true
            }
            if (reschedule) applyWindow(task, false)
            if (changed) applyBandwidthCoordination()
        }
    }

    internal suspend fun filePieceBitmapSnapshot(file: TorrentFileRef): FilePieceSnapshot? = call {
        val task = activeTask(file.torrentId) ?: return@call null
        val entry = task.files.getOrNull(file.fileIndex)?.takeIf { !it.layout.isPadding && it.layout.sizeBytes > 0L }
            ?: return@call null
        val first = pieceAt(task, entry, 0L)
        val last = pieceAt(task, entry, entry.layout.sizeBytes - 1L)
        val count = (last - first + 1).coerceAtLeast(0)
        val bits = BooleanArray(count)
        withPieceSnapshot(task) { snapshot ->
            val avail = snapshot.size()
            if (avail > last && snapshot.isAllSet) {
                bits.fill(true)
            } else {
                for (i in 0 until count) {
                    val p = first + i
                    bits[i] = p < avail && snapshot.getBit(p)
                }
            }
        }
        FilePieceSnapshot(entry.offset, entry.layout.sizeBytes, task.pieceLength, first, bits)
    }

    internal suspend fun pieceTrackRole(file: TorrentFileRef, piece: Int): PieceTrackRole = call {
        activeTask(file.torrentId)?.scheduler?.roleForPiece(piece) ?: PieceTrackRole.UNKNOWN
    }

    internal fun recordRangeEvent(
        torrentId: String,
        localWait: Boolean = false,
        readFailure: Boolean = false,
        slotFull: Boolean = false,
        seekCancelled: Boolean = false,
    ) {
        post {
            val task = tasks[torrentId] ?: return@post
            if (localWait) task.localWaitCount++
            if (readFailure) task.readFailureCount++
            if (slotFull) task.slotFullCount++
            if (seekCancelled) task.seekCancellationCount++
        }
    }

    private suspend fun verifiedBytes(ref: TorrentReadRef, offset: Long, count: Int): ByteArray {
        require(count > 0 && offset in 0..ref.sizeBytes - count)
        val result = ByteArray(count)
        var read = 0
        while (read < count) {
            read += pieceReader.withPiece(ref, offset + read, (count - read).toLong(), PieceUse.VERIFIED_ONLY) {
                it.copyInto(result, read)
            }
        }
        return result
    }

    internal suspend fun tracePlaybackSeek(file: TorrentFileRef, generation: Long, targetMs: Long) = call {
        refs.values.filter { it.playback && it.ref.file == file }.forEach {
            it.seekTrace = PlaybackSeekTrace(generation, targetMs)
        }
    }

    suspend fun fileCachedRanges(file: TorrentFileRef): List<CachedRangeSegment> = call {
        val task = activeTask(file.torrentId) ?: return@call emptyList()
        withPieceSnapshot(task) { cachedRanges(task, file.fileIndex, it) }
    }

    override fun observeFileCachedRanges(file: TorrentFileRef): Flow<List<CachedRangeSegment>> = flow {
        val id = sequence.incrementAndGet()
        try {
            val watch = call {
                cachedRangeWatches.getOrPut(file) { CachedRangeWatch() }.also {
                    if (it.collectors.isEmpty()) refreshCachedRanges(file.torrentId)
                    it.collectors.add(id)
                }
            }
            emitAll(watch.state)
        } finally {
            post {
                cachedRangeWatches[file]?.let { watch ->
                    watch.collectors.remove(id)
                    if (watch.collectors.isEmpty()) cachedRangeWatches.remove(file)
                }
            }
        }
    }

    private fun refreshCachedRanges(torrentId: String) {
        val watches = cachedRangeWatches.filterKeys { it.torrentId == torrentId }
        if (watches.isEmpty()) return
        val task = activeTask(torrentId)
        if (task == null) {
            watches.values.forEach { it.state.value = emptyList() }
            return
        }
        withPieceSnapshot(task) { pieces ->
            for ((file, watch) in watches) watch.state.value = cachedRanges(task, file.fileIndex, pieces)
        }
        task.cachedRangesDirty = false
    }

    private inline fun <T> withPieceSnapshot(task: Task, action: (PieceIndexBitfield) -> T): T {
        val snapshot = task.handle.status(TorrentHandle.QUERY_PIECES)
        return try {
            action(snapshot.pieces())
        } finally {
            snapshot.swig().delete()
        }
    }

    private fun cachedRanges(task: Task, fileIndex: Int, pieces: PieceIndexBitfield): List<CachedRangeSegment> {
        val entry = task.files.getOrNull(fileIndex)?.takeIf { !it.layout.isPadding } ?: return emptyList()
        val size = entry.layout.sizeBytes
        if (size == 0L) return emptyList()
        val first = pieceAt(task, entry, 0)
        val last = pieceAt(task, entry, size - 1)
        val available = pieces.size()
        if (available > last && pieces.isAllSet) return listOf(CachedRangeSegment(0f, 1f))
        fun offsetOf(boundary: Long): Long = (boundary * task.pieceLength - entry.offset).coerceIn(0L, size)
        fun fraction(boundary: Long): Float = (offsetOf(boundary).toDouble() / size).toFloat()
        // Runs shorter than 3 pieces or 0.2% of the file are dropped, never merged (merging would paint gaps as
        // cached). A run covering the whole file always survives. At most maxSegments of the longest runs are kept.
        val minBytes = minOf(size, maxOf(3L * task.pieceLength, size / 500))
        val maxSegments = 256
        val runs = ArrayList<Pair<CachedRangeSegment, Long>>()
        fun addRun(from: Int, until: Int, toEnd: Boolean) {
            val startOffset = offsetOf(from.toLong())
            val endOffset = if (toEnd) size else offsetOf(until.toLong())
            if (endOffset - startOffset < minBytes) return
            val end = if (toEnd) 1f else fraction(until.toLong())
            runs.add(CachedRangeSegment(fraction(from.toLong()), end) to (endOffset - startOffset))
        }
        var start = -1
        for (piece in first..last) {
            if (piece < available && pieces.getBit(piece)) {
                if (start < 0) start = piece
            } else if (start >= 0) {
                addRun(start, piece, toEnd = false)
                start = -1
            }
        }
        if (start >= 0) addRun(start, last + 1, toEnd = true)
        if (runs.size <= maxSegments) return runs.map { it.first }
        return runs.sortedByDescending { it.second }.take(maxSegments).map { it.first }.sortedBy { it.startFraction }
    }

    internal suspend fun isPinnedTask(torrentId: String): Boolean = call {
        val task = tasks[torrentId]
        (task?.record ?: repo.find(torrentId))?.retention == RetentionIntent.PINNED &&
            (task?.selected?.isNotEmpty() ?: repo.files(torrentId).any { it.selectedForDownload })
    }

    internal suspend fun previewFileInfo(file: TorrentFileRef): Pair<File?, String> {
        val (aliases, layout) = call {
            val layout = repo.files(file.torrentId).firstOrNull {
                it.fileIndex == file.fileIndex && !it.isPadding
            } ?: return@call null
            storedAliases(file.torrentId) to layout
        } ?: throw IOException("Preview file is unavailable")
        return PreviewFrameCache.directory(storage, aliases, file.fileIndex, layout.sizeBytes) to layout.relativePath
    }

    suspend fun readPiece(ref: TorrentReadRef, offset: Long, length: Long, consume: suspend (PieceSlice) -> Unit): Int =
        pieceReader.withPiece(ref, offset, length, consume = consume)

    internal suspend fun acquireResponseRef(session: TorrentReadRef, onRevoke: () -> Unit): TorrentReadRef =
        acquire(session.file, null, session, onRevoke)

    /** M3 owns the returned reference until its native AVIO job has exited. */
    suspend fun acquirePreview(
        file: TorrentFileRef,
        maxBytes: Long? = 32L * 1024 * 1024,
        timeoutMs: Long = PREVIEW_TIMEOUT_MS,
        onRevoke: () -> Unit = {},
    ): TorrentReadRef {
        require((maxBytes == null || maxBytes > 0) && timeoutMs in 1..PREVIEW_TIMEOUT_MS)
        return acquire(file, maxBytes to timeoutMs, null, onRevoke)
    }

    suspend fun openPreviewSession(
        file: TorrentFileRef,
        maxBytes: Long? = 32L * 1024 * 1024,
        timeoutMs: Long = PREVIEW_TIMEOUT_MS,
        onRevoke: () -> Unit = {},
    ): TorrentReadRef = acquirePreview(file, maxBytes, timeoutMs, onRevoke)

    internal suspend fun previewChargedBytes(ref: TorrentReadRef): Long = call {
        tasks[ref.file.torrentId]?.takeIf { it.generation == ref.generation }
            ?.scheduler?.previewChargedBytes(ref.probeBudgetId) ?: 0L
    }

    internal suspend fun previewBudgetExhausted(ref: TorrentReadRef): Boolean = call {
        tasks[ref.file.torrentId]?.takeIf { it.generation == ref.generation }
            ?.scheduler?.previewBudgetExhausted(ref.probeBudgetId) == true
    }

    /** Null offsets request the startup windows. Non-null offsets request frame samples. */
    internal suspend fun planPreview(ref: TorrentReadRef, offsets: List<Long>?) = call {
        val task = previewTask(ref)
        val file = task.files[ref.file.fileIndex]
        if (ref.sizeBytes == 0L) throw PieceUnavailable("Preview file is empty")
        val last = pieceAt(task, file, ref.sizeBytes - 1)
        // V7-34: the main piece of every sample point comes first; the +1 neighbours queue behind all main pieces.
        val owner = refs.getValue(ref.id)
        owner.primingPreview = offsets == null
        val pieces = offsets?.let { points ->
            val main = points.map { pieceAt(task, file, it) }
            (main + main.filter { it < last }.map { it + 1 }).distinct()
        } ?: owner.startupPieces.flatMap { it.filterNot(task.handle::havePiece) }
        val expanded = task.scheduler?.planPreview(
            ref.id, pieces.associateWith { pieceSize(task, it) }, headTail = offsets == null,
        )
        if (offsets == null) owner.expandedStartupBytes = expanded
        applyTask(task)
        expanded
    }

    /** Slot-aware preview planning using exact keyframe pieces (or fallback slots). */
    internal suspend fun planPreviewSlots(ref: TorrentReadRef, slots: List<PreviewSlotPlan>) = call {
        val task = previewTask(ref)
        val owner = refs.getValue(ref.id)
        owner.primingPreview = false
        task.scheduler?.planPreviewSlots(ref.id, slots) { pieceSize(task, it) }
        applyTask(task)
    }

    internal suspend fun previewBufferState(
        ref: TorrentReadRef,
        offsets: Collection<Long> = emptyList(),
        pieces: Collection<Int> = emptyList(),
    ): PreviewBufferState = call {
        val task = previewTask(ref)
        val file = task.files[ref.file.fileIndex]
        val scheduler = requireNotNull(task.scheduler)
        val owner = refs.getValue(ref.id)
        val missing = scheduler.firstPreviewGap(ref.id, task.handle::havePiece)
        val previous = owner.previewPlanWait
        if (missing != previous?.report?.piece) {
            val now = System.nanoTime()
            if (previous != null) task.lastPieceWait = previous.at(now).copy(result = PieceWaitResult.READY)
            owner.previewPlanWait = missing?.let {
                TimedPieceWait(PieceWaitReport(ref.file.fileIndex, it, 0, PieceWaitResult.WAITING, PieceTrackRole.PREVIEW), now)
            }
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs >= owner.nextProgressMs) {
            owner.nextProgressMs = nowMs + 1_000
            val targets = scheduler.previewTargets(ref.id)
            val partial = mutableMapOf<Int, Int>()
            if (targets.isNotEmpty()) {
                val queue = org.libtorrent4j.swig.partial_piece_info_vector()
                try {
                    task.handle.swig().get_download_queue(queue)
                    for (piece in queue) {
                        val index = piece.piece_index
                        if (index in targets) partial[index] = piece.finished + piece.writing
                    }
                } finally {
                    queue.delete()
                }
            }
            owner.progress.update(targets, task.handle::havePiece, partial)
        }
        val total = owner.startupPieces.sumOf { it.last - it.first + 1 }
        val ready = if (owner.primingPreview) {
            owner.startupPieces.sumOf { it.count(task.handle::havePiece) }
        } else total
        val verifiedPieces = pieces.filterTo(mutableSetOf()) {
            it in 0 until task.pieceCount && task.handle.havePiece(it)
        }
        PreviewBufferState(
            task.pieceLength.toLong(),
            file.offset % task.pieceLength,
            offsets.filterTo(mutableSetOf()) { task.handle.havePiece(pieceAt(task, file, it)) },
            !owner.indexProbePending && ready == total,
            scheduler.previewWaitingForPlan(ref.id),
            scheduler.previewBudgetExhausted(ref.id),
            owner.progress.revision,
            ready,
            total,
            task.status?.downloadPayloadRate()?.toLong() ?: 0L,
            scheduler.previewChargedBytes(ref.id),
            missing,
            owner.expandedStartupBytes,
            verifiedPieces = verifiedPieces,
            fileOffsetBytes = file.offset,
        )
    }

    private fun activeTask(torrentId: String): Task? = tasks[torrentId]?.takeIf {
        !it.deleteRequested && !it.removalPosted && it.handle.isValid && it.pieceLength > 0
    }

    private fun previewTask(ref: TorrentReadRef): Task = activeTask(ref.file.torrentId)?.takeIf {
        ref.lifetime.isActive && it.generation == ref.generation && refs[ref.id]?.preview == true
    } ?: throw PieceUnavailable("Preview reference was closed", PieceFailure.CANCELLED)

    private fun pieceAt(task: Task, file: NativeFile, offset: Long) =
        PieceLocation.map(file.offset, offset, task.pieceLength).index

    private class MissingIndexHeader(val bytes: LongRange) : IOException()

    private fun startIndexProbe(task: Task, file: NativeFile, ref: TorrentReadRef, use: PieceUse) {
        val extension = extension(file.layout)
        val hint = IndexedContainer.fromExtension(extension)
        val initial = videoStartupRanges(file.offset, ref.sizeBytes, task.pieceLength)
        val owner = refs.getValue(ref.id)
        DiagnosticLog.i("BtIndex", "Opening use=$use container=${hint ?: "UNKNOWN"} index=unknown pieces=$initial")
        owner.startupPieces = initial
        if (owner.playback) task.scheduler?.updatePlaybackStartup(ref.id, initial)
        if (ref.sizeBytes < 8) return
        owner.indexProbePending = true
        val job = scope.launch(Dispatchers.IO) {
            val stopNs = ref.previewDeadlineNs ?: (System.nanoTime() + PREVIEW_TIMEOUT_MS * 1_000_000)
            val probes = mutableSetOf<LongRange>()
            var container = hint
            suspend fun read(offset: Long, count: Int): ByteArray {
                val available = call {
                    val live = activeTask(ref.file.torrentId)
                    if (live !== task || ref.id !in refs || !ref.lifetime.isActive) throw CancellationException()
                    val pieces = pieceAt(task, file, offset)..pieceAt(task, file, offset + count - 1)
                    pieces.all(task.handle::havePiece)
                }
                if (!available) throw MissingIndexHeader(offset until offset + count)
                return verifiedBytes(ref, offset, count)
            }
            try {
                val parser = ContainerSeekIndex(ref.sizeBytes, ::read)
                var headerRead = false
                while (currentCoroutineContext().isActive && System.nanoTime() - stopNs < 0) {
                    try {
                        if (!headerRead) {
                            container = IndexedContainer.fromHeader(read(0, 8)) ?: hint
                            headerRead = true
                        }
                        val index = container?.let { parser.locate(it) }
                        updateStartupPieces(task, file, ref, use, container, index, null)
                        break
                    } catch (missing: MissingIndexHeader) {
                        if (probes.add(missing.bytes)) {
                            if (probes.size > 16) break
                            updateStartupPieces(task, file, ref, use, container, null, missing.bytes)
                        }
                        delay(500)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        DiagnosticLog.d("BtIndex", "Index unavailable use=$use container=${container ?: "UNKNOWN"}")
                        break
                    }
                }
            } finally {
                post { refs[ref.id]?.indexProbePending = false }
            }
        }
        val stop = ref.lifetime.invokeOnCompletion { job.cancel() }
        job.invokeOnCompletion { stop.dispose() }
        ref.indexProbe = job
    }

    private suspend fun updateStartupPieces(
        task: Task, file: NativeFile, ref: TorrentReadRef, use: PieceUse,
        container: IndexedContainer?, index: LongRange?, probe: LongRange?,
    ) = call {
        val owner = refs[ref.id] ?: return@call
        if (activeTask(ref.file.torrentId) !== task || !ref.lifetime.isActive) return@call
        val ranges = videoStartupRanges(file.offset, ref.sizeBytes, task.pieceLength, index, probe, container)
        val position = when {
            index == null -> "unknown"
            index.first < ref.sizeBytes / 2 -> "head"
            else -> "tail"
        }
        DiagnosticLog.i("BtIndex", "Index use=$use container=${container ?: "UNKNOWN"} type=${container?.indexName ?: "-"} " +
            "location=$position bytes=${index ?: "-"} pieces=$ranges")
        owner.startupPieces = ranges
        if (owner.playback) task.scheduler?.updatePlaybackStartup(ref.id, ranges)
        if (owner.primingPreview) {
            val missing = ranges.flatMap { it.filterNot(task.handle::havePiece) }
            val expanded = task.scheduler?.planPreview(ref.id, missing.associateWith { pieceSize(task, it) }, headTail = true)
            owner.expandedStartupBytes = maxOf(owner.expandedStartupBytes ?: 0, expanded ?: 0).takeIf { it > 0 }
        }
        applyTask(task)
    }

    internal fun recordPreviewTimeout(ref: TorrentReadRef, piece: Int, waitedMs: Long) = post {
        tasks[ref.file.torrentId]?.takeIf { it.generation == ref.generation }?.lastPieceWait =
            PieceWaitReport(ref.file.fileIndex, piece, waitedMs, PieceWaitResult.TIMEOUT)
    }

    internal suspend fun advanceSeek(
        ref: TorrentReadRef, generation: Long, byteOffset: Long, use: PieceUse, bitrate: Long?,
    ) = call {
        val reference = refs[ref.id] ?: throw PieceUnavailable("Read reference was closed", PieceFailure.CANCELLED)
        require(generation >= reference.seek)
        reference.seek = generation
        for (waiter in pending.filter {
            it.ref.probeBudgetId == ref.probeBudgetId && it.use == PieceUse.PLAYBACK &&
                it.seekGeneration < generation
        }) abortWaiter(waiter, "Seek superseded", PieceFailure.CANCELLED)
        val task = tasks[ref.file.torrentId]?.takeIf { it.generation == ref.generation } ?: return@call
        val piece = pieceAt(task, task.files[ref.file.fileIndex], byteOffset)
        refs[ref.probeBudgetId]?.seekTrace?.takeIf { it.generation == generation && it.remainingRanges > 0 }?.let {
            it.remainingRanges--
            DiagnosticLog.i("BtSeek", "Range generation=$generation targetMs=${it.targetMs} offset=$byteOffset " +
                "piece=$piece verified=${task.handle.havePiece(piece)} use=$use")
        }
        task.scheduler?.observePlaybackRead(ref.probeBudgetId, piece, generation, use, bitrate)
        applyTask(task)
    }

    internal suspend fun registerRead(waiter: PieceWaiter) = call {
        val task = tasks[waiter.ref.file.torrentId] ?: throw PieceUnavailable("Torrent is not active")
        val reference = refs[waiter.ref.id] ?: throw PieceUnavailable("Read reference was closed", PieceFailure.CANCELLED)
        require(task.generation == waiter.ref.generation)
        if (task.deleteRequested || !waiter.ref.lifetime.isActive) throw PieceUnavailable("Torrent is closing", PieceFailure.CANCELLED)
        if (waiter.use == PieceUse.PLAYBACK && waiter.seekGeneration != reference.seek) {
            throw PieceUnavailable("Seek superseded", PieceFailure.CANCELLED)
        }
        val file = task.files[waiter.ref.file.fileIndex]
        val scheduler = requireNotNull(task.scheduler)
        val location = PieceLocation.map(file.offset, waiter.localOffset, task.pieceLength)
        waiter.location = location
        val alreadyVerified = task.handle.havePiece(location.index)
        val boundaryFile = file.layout.fileIndex.takeIf {
            alreadyVerified && it in task.selected && task.restoredBoundaries[location.index]?.backedFiles?.contains(it) == true
        }
        waiter.key = PieceKey(task.record.torrentId, task.generation, location.index, boundaryFile)
        if (pending.size >= 48) throw PieceUnavailable("Too many Piece requests")
        if (boundaryFile == null) NativePieceCopy.requireAvailable()
        if (waiter.use == PieceUse.VERIFIED_ONLY && !alreadyVerified) {
            throw PieceUnavailable("Cover read requires a verified piece")
        }
        if (!alreadyVerified && blockReason(task.record.torrentId) != null) {
            throw PieceUnavailable("Network policy blocks missing Piece")
        }
        scheduler.demand(waiter, pieceSize(task, location.index), alreadyVerified)
        if (!alreadyVerified && waiter.use == PieceUse.PREVIEW) {
            val last = pieceAt(task, file, waiter.ref.sizeBytes - 1)
            scheduler.extendPreviewPlan(waiter.ref.probeBudgetId, location.index, last) { pieceSize(task, it) }
        }
        pending.add(waiter)
        applyTask(task)
        pumpReads()
        location.index.takeUnless { alreadyVerified }
    }

    internal fun recordPieceWait(waiter: PieceWaiter, report: PieceWaitReport) = post {
        val task = tasks[waiter.ref.file.torrentId]?.takeIf { it.generation == waiter.ref.generation } ?: return@post
        val role = if (report.role != PieceTrackRole.UNKNOWN) report.role
        else task.scheduler?.roleForPiece(report.piece) ?: when (waiter.use) {
            PieceUse.PREVIEW -> PieceTrackRole.PREVIEW
            PieceUse.PROBE -> PieceTrackRole.PROBE
            else -> PieceTrackRole.UNKNOWN
        }
        val enriched = report.copy(role = role)
        if (enriched.result == PieceWaitResult.WAITING) {
            task.pieceWaits[waiter] = TimedPieceWait(enriched, System.nanoTime())
        } else {
            task.pieceWaits.remove(waiter)
            task.lastPieceWait = enriched
        }
    }

    internal suspend fun isReadPieceUnverified(ref: TorrentReadRef, piece: Int): Boolean = call {
        val task = activeTask(ref.file.torrentId) ?: return@call false
        ref.lifetime.isActive && task.generation == ref.generation && !task.handle.havePiece(piece)
    }

    internal suspend fun releaseRead(waiter: PieceWaiter) = call {
        if (pending.remove(waiter)) {
            val task = tasks[waiter.ref.file.torrentId]
            task?.scheduler?.remove(waiter)
            val slot = pool.slots[waiter.key]
            if (slot != null) {
                slot.consumers.remove(waiter)
                pool.retainIdle(waiter.key, slot)
            }
            task?.let(::applyTask)
            pumpReads()
        }
    }

    private suspend fun acquire(
        file: TorrentFileRef,
        preview: Pair<Long?, Long>?,
        session: TorrentReadRef?,
        onRevoke: () -> Unit,
        playback: Boolean = false,
    ): TorrentReadRef = try {
        acquireOnce(file, preview, session, onRevoke, playback)
    } catch (missing: CachedMetadataUnavailable) {
        if (session != null) throw missing
        val aliases = call { storedAliases(file.torrentId) }
        if (aliases.isEmpty()) throw missing
        val magnet = TorrentInput.Magnet(Uri.parse(HashNormalizer.shortMagnet(aliases)))
        val parsed = parse(magnet).first { it !is TorrentParseState.Resolving }
        if (parsed !is TorrentParseState.Ready || parsed.torrentId != file.torrentId) {
            throw PieceUnavailable((parsed as? TorrentParseState.Failed)?.error?.message ?: "种子元数据暂不可用")
        }
        acquireOnce(file, preview, null, onRevoke, playback)
    }

    private suspend fun acquireOnce(
        file: TorrentFileRef,
        preview: Pair<Long?, Long>?,
        session: TorrentReadRef?,
        onRevoke: () -> Unit,
        playback: Boolean,
    ): TorrentReadRef {
        val id = sequence.incrementAndGet()
        try {
            return call {
                ensureInitialized()
                if (preview != null) {
                    if (tasks.values.any { it.scheduler?.hasPlaybackSession == true }) throw PreviewBlockedByPlayback()
                    if (refs.values.any { it.preview && it.ref.lifetime.isActive }) throw PieceUnavailable("Preview already active")
                }
                if (session != null && (!session.lifetime.isActive || session.id !in refs)) {
                    throw PieceUnavailable("Playback ticket expired", PieceFailure.CANCELLED)
                }
                // Clearing payload keeps the old file selection. Only playback may resume it here.
                val task = readyTask(file.torrentId, reopenIntent = if (playback) UserRunIntent.RUN else UserRunIntent.PAUSE)
                if (task.deleteRequested) throw PieceUnavailable("Torrent is closing")
                val layout = task.files.getOrNull(file.fileIndex)?.layout
                    ?.takeIf { !it.isPadding } ?: throw PieceUnavailable("File unavailable")
                if (session != null && session.generation != task.generation) throw PieceUnavailable("Playback generation changed")
                val deadline = preview?.let { System.nanoTime() + it.second * 1_000_000 } ?: session?.previewDeadlineNs
                val ref = TorrentReadRef(file, layout.sizeBytes, id, task.generation, Job(),
                    session?.probeBudgetId ?: id, deadline, task.files[file.fileIndex].offset, task.pieceLength, ::releaseRef)
                registerRef(task, ref, preview != null, onRevoke, playback)
                if (preview != null) {
                    task.scheduler?.registerPreview(id, preview.first, requireNotNull(deadline))
                    startIndexProbe(task, task.files[file.fileIndex], ref, PieceUse.PREVIEW)
                }
                if (playback && layout.sizeBytes > 0) {
                    pinOnPlayback(task, file.fileIndex)
                    val nativeFile = task.files[file.fileIndex]
                    checkNotNull(task.scheduler).openPlayback(
                        id, pieceAt(task, nativeFile, 0), pieceAt(task, nativeFile, layout.sizeBytes - 1),
                        videoBookends(nativeFile.offset, layout.sizeBytes, task.pieceLength),
                        revokePreviews = ::revokeNetworkPreviews,
                    )
                    startIndexProbe(task, nativeFile, ref, PieceUse.PLAYBACK)
                    applyTask(task)
                }
                ref
            }
        } catch (error: Throwable) {
            releaseRef(id)
            throw error
        }
    }

    // Run in the same mailbox turn as opening the playback window. Preview HTTP responses inherit
    // the owner's deadline and budget ID. Completed payloads have neither a deadline nor a network plan.
    private fun revokeNetworkPreviews() {
        val readers = refs.values.filter { it.ref.previewDeadlineNs != null }
        if (readers.isEmpty()) return
        val budgets = readers.mapTo(mutableSetOf()) { it.ref.probeBudgetId }
        for (owner in readers) {
            val ref = owner.ref
            if (owner.preview) {
                owner.previewPlanWait = null
                tasks[ref.file.torrentId]?.scheduler?.closeRef(ref.id)
            }
            if (ref.lifetime.isActive) {
                ref.lifetime.cancel()
                runCatching { owner.revoke() }
            }
        }
        pending.filter { it.ref.probeBudgetId in budgets }.forEach {
            abortWaiter(it, "Preview yielded to playback", PieceFailure.CANCELLED)
        }
        // Do not wait for decoder shutdown or asynchronous releaseRef before withdrawing deadlines.
        readers.map { it.ref.file.torrentId }.distinct().forEach { id -> tasks[id]?.let(::applyTask) }
    }

    private fun registerRef(task: Task, ref: TorrentReadRef, preview: Boolean, onRevoke: () -> Unit, playback: Boolean = false) {
        check(!task.deleteRequested && !task.removalPosted) { "Torrent is closing" }
        refs[ref.id] = Reference(ref, preview, onRevoke, playback)
    }

    private fun sameStemCompanions(task: Task, index: Int) =
        sameStemCompanions(task.files.map { it.layout }, index)

    // Promoting an ignored file exports its bytes from the part file. Check before
    // promotion as well as before a paused read, or a short slot can become a bad subtitle.
    private suspend fun pinnableCompanions(task: Task, index: Int): List<Int> =
        sameStemCompanions(task, index).filter { candidate ->
            candidate in task.selected || restoredPartsAvailable(task, task.files[candidate])
        }

    private suspend fun restoredPartsAvailable(task: Task, file: NativeFile): Boolean {
        if (file.layout.fileIndex in task.unavailableSubtitles) return false
        val restored = task.restoredBoundaries
        if (restored.isEmpty() || file.layout.sizeBytes == 0L) return true
        val first = pieceAt(task, file, 0)
        val last = pieceAt(task, file, file.layout.sizeBytes - 1)
        if (first !in restored && last !in restored) return true
        val parts = File(task.dirs.payload, ".${task.handle.infoHash().toHex()}.parts")
        return withContext(Dispatchers.IO) {
            restoredPartSlotsAvailable(parts, task.pieceCount, task.pieceLength, first..last, restored)
        }
    }

    private suspend fun pinOnPlayback(task: Task, index: Int) {
        val companions = pinnableCompanions(task, index)
        val selected = task.selected + index + companions
        val firstDownload = task.record.retention == RetentionIntent.EPHEMERAL || task.selected.isEmpty()
        val intent = if (firstDownload) UserRunIntent.RUN else task.record.userRunIntent
        if (!firstDownload && selected == task.selected) return
        check(repo.pinDownload(task.identity, selected, time(), intent))
        refreshRecord(task.record.torrentId)
        task.selected = selected
        if (firstDownload) stopped.remove(task.record.torrentId)
        applyPolicy()
        if (intent == UserRunIntent.RUN) requestForeground()
        publishCards()
    }

    private fun releaseRef(id: Long) = post {
        val owner = refs.remove(id) ?: return@post
        val ref = owner.ref
        ref.lifetime.cancel()
        val task = tasks[ref.file.torrentId] ?: return@post
        owner.previewPlanWait?.let {
            val report = it.at(System.nanoTime())
            val recent = task.lastPieceWait
            if (recent?.result != PieceWaitResult.TIMEOUT || recent.piece != report.piece) {
                task.lastPieceWait = report.copy(result = PieceWaitResult.CANCELLED)
            }
        }
        task.scheduler?.closeRef(id)
        pending.filter { it.ref.id == id }.forEach { abortWaiter(it, "Read reference closed", PieceFailure.CANCELLED) }
        applyTask(task)
        applyBandwidthCoordination()
        advanceCleanup(task.record.torrentId)
    }

    private suspend fun ensureInitialized() {
        if (initialized) return
        records = repo.observeTorrents().first()
        // Complete old deletion intents before opening any native handle.
        for (record in records.filter { it.lifecycle == TorrentLifecycle.DELETING || it.forgetRequested }) {
            requestCleanup(record.torrentId, forget = record.forgetRequested)
        }
        for (record in records.filter { it.retention == RetentionIntent.EPHEMERAL && !it.forgetRequested }) {
            val selected = try {
                readLegacySelection(record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.w("BtTorrent", "Legacy selection unavailable · ${DiagnosticLog.errorSummary(error)}")
                emptySet()
            }
            repo.migrateLegacyTorrent(record.storageIdentity(), selected, time())
            refreshRecord(record.torrentId)
        }
        // V7-34 A1: only records with a selected file belong to the download list and get a native handle.
        for (record in records.filter { it.lifecycle == TorrentLifecycle.READY }) {
            if (repo.files(record.torrentId).any { it.selectedForDownload }) cardState.rememberSelection(record.torrentId)
        }
        purgeStaleParseOnlyRecords()
        ensureSession()
        for (record in records) {
            if (record.retention == RetentionIntent.PINNED && record.lifecycle == TorrentLifecycle.READY &&
                cardState.hasSelection(record.torrentId)
            ) {
                try {
                    val task = readyTask(record.torrentId)
                    task.restoreAnnounce.onRestore(record.isPrivate, record.userRunIntent)
                    if (task.restoreAnnounce.pending && !task.downloadFinished()) {
                        val sample = task.resumePeers
                        val candidates = sample?.peers.orEmpty().map { it.toString() }.toSet()
                        if (candidates.isNotEmpty()) task.restorePeerProbe = ResumePeerProbe(candidates)
                        DiagnosticLog.i("BtTorrent", "Restore peers handle=${task.nativeId} offered=${candidates.size} " +
                            "ageMs=${sample?.let { time() - it.sampledAtMs } ?: -1L}")
                    }
                } catch (_: CachedMetadataUnavailable) {
                    errors[record.torrentId] = EngineError("BAD_METADATA", "恢复下载时将重新获取种子元数据")
                } catch (_: IOException) {
                    storageBlocks.add(record.torrentId)
                } catch (_: IllegalArgumentException) {
                    errors[record.torrentId] = EngineError("BAD_METADATA", "无法读取已保存的种子元数据")
                }
            }
        }
        initialized = true
        publishCards()
    }

    /**
     * V7-34 A1: forgets parse-only records (no selected file, no watch history, not a recoverable cleaned task) that
     * were idle for [PARSE_ONLY_RETENTION_DAYS] days. Uses the newer of updatedAt and lastAccessAt. Goes through the
     * same cleanup as [forgetTorrent] (payload, .parts, resume, metadata, task row; preview frames stay) and runs
     * before any native handle is opened.
     */
    private suspend fun purgeStaleParseOnlyRecords() {
        val cutoff = time() - PARSE_ONLY_RETENTION_DAYS * 24L * 60L * 60L * 1000L
        for (record in records.toList()) {
            val id = record.torrentId
            if (cardState.hasSelection(id) || record.forgetRequested ||
                record.lifecycle == TorrentLifecycle.DELETED || record.lifecycle == TorrentLifecycle.DELETING ||
                maxOf(record.updatedAt, record.lastAccessAt) > cutoff ||
                tasks.containsKey(id) || cleanup.containsKey(id) || refs.values.any { it.ref.file.torrentId == id }
            ) continue
            try {
                if (repo.historyForTorrent(id).isNotEmpty()) continue
                requestCleanup(id, forget = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.w("BtTorrent", "Stale parse-only cleanup failed · ${DiagnosticLog.errorSummary(error)}")
            }
        }
    }

    private suspend fun readLegacySelection(record: TorrentEntity): Set<Int> {
        if (record.lifecycle != TorrentLifecycle.READY) return emptySet()
        val meta = storage.existingTorrentMetadata(record.storageIdentity()) ?: return emptySet()
        val info = readStoredMetadata(record, meta).torrentInfo
        val saved = resumeStore.read(record.storageIdentity(), meta)?.let(::restoreResume) ?: return emptySet()
        if (saved.infoHashes.aliases().toSet() != info.infoHashes().aliases().toSet()) return emptySet()
        val files = layout(info).filter { !it.layout.isPadding && it.layout.sizeBytes > 0 }.associate {
            val lead = PieceLocation.map(it.offset, 0, info.pieceLength()).index
            val tail = PieceLocation.map(it.offset, it.layout.sizeBytes - 1, info.pieceLength()).index
            it.layout.fileIndex to (lead..tail)
        }
        val have = saved.swig().get_have_pieces()
        val verified = saved.swig().get_verified_pieces()
        return verifiedLegacySelection(files) { piece ->
            (piece < have.size() && have.get_bit(piece)) || (piece < verified.size() && verified.get_bit(piece))
        }
    }

    private suspend fun ensureSession() {
        if (started) return
        listenPort = try {
            resumeStore.readListenPort()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticLog.w("BtTorrent", "Listen port read failed · ${DiagnosticLog.errorSummary(error)}")
            null
        } ?: chooseListenPort()
        val dht = resumeStore.readDht { NativeTorrentSession.decodeDht(it) != null }
        native.start(dht)
        started = true
        applyPolicy()
    }

    private suspend fun chooseListenPort(): Int {
        val range = ResumeDataStore.LISTEN_PORT_RANGE
        val port = generateSequence { Random.nextInt(range.first, range.last + 1) }.first { it != listenPort }
        try {
            resumeStore.writeListenPort(port)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticLog.w("BtTorrent", "Listen port write failed · ${DiagnosticLog.errorSummary(error)}")
        }
        return port
    }

    private suspend fun beginParse(request: ParseRequest, watchId: Long?, resumeAfterMetadata: Boolean = false): ParseWatch {
        var aliases = request.aliases
        try {
            ensureInitialized()
            val document = request.bytes?.let(::loadTorrent)
            aliases = document?.torrentInfo?.infoHashes()?.aliases() ?: aliases
            return startParse(request, watchId, resumeAfterMetadata, document, aliases)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val matching = tasks.values.filter { task -> task.aliases.any { it in aliases } }
            val ids = matching.map { it.record.torrentId }.toSet()
            val hashes = aliases.joinToString(",") {
                val hex = it.hashBytes.joinToString("") { byte -> "%02x".format(byte) }
                "${it.hashKind}:${hex.take(12)}…${hex.takeLast(8)}"
            }
            val state = matching.joinToString(",") {
                "${it.record.lifecycle}/${it.record.retention} valid=${it.handle.isValid}" +
                    " removing=${it.removalPosted} deleting=${it.deleteRequested} watchers=${it.watchers.size}"
            }
            DiagnosticLog.w("BtTorrent", "beginParse failed infohash=[$hashes] tasks=${tasks.size} [$state]" +
                " refs=${refs.size}/${refs.values.count { it.ref.file.torrentId in ids }}" +
                " cleanup=${cleanup.size}/${ids.count { it in cleanup }} · ${DiagnosticLog.errorSummary(error)}")
            throw error
        }
    }

    private suspend fun startParse(
        request: ParseRequest, watchId: Long?, resumeAfterMetadata: Boolean,
        document: AddTorrentParams?, aliases: List<TorrentHashAlias>,
    ): ParseWatch {
        val info = document?.torrentInfo
        require(aliases.isNotEmpty())
        if (info != null) layout(info)
        val primary = aliases.first()
        // Only the metadata of an imported document can prove that two hashes belong together.
        val known = if (info != null && aliases.size > 1) aliases.mapNotNull {
            repo.findByHash(it.hashKind, it.hashBytes)
        }.maxByOrNull { it.metadataRef != null } else null
        var record = known ?: repo.findOrCreate(primary.hashKind, primary.hashBytes, StorageManager.INTERNAL_VOLUME_ID, time())
        rememberRecord(record)
        if (record.lifecycle == TorrentLifecycle.DELETING || record.torrentId in cleanup) {
            throw PieceUnavailable("Torrent is closing")
        }
        // An existing task can outlive its last preview/parse reference.
        val existing = tasks[record.torrentId] ?: tasks.values.firstOrNull { it.aliases.any { alias -> alias in aliases } }
        // Both Room aliases still point to their original tasks until the replacement commits.
        // A repeat request for the retiring peer must wait on the same parse as the survivor.
        var task = if (existing?.removalPosted == true && !existing.deleteRequested) {
            tasks.values.firstOrNull { it.conflictPeer === existing && it.replacement != null } ?: existing
        } else existing
        if (task != null) {
            record = task.record
            if (task.deleteRequested || record.torrentId in cleanup) throw PieceUnavailable("Torrent is closing")
            if (task.replacement != null) {
                task.magnetWebSeeds.addAll(request.webSeeds)
                rememberPeerHints(task, request.peerHints)
                if (watchId != null) task.watchers.add(watchId)
                if (resumeAfterMetadata) task.resumeAfterMetadata = true
                return task.parse
            }
            if (task.removalPosted || !task.handle.isValid) throw PieceUnavailable("Torrent handle is retiring")
        }
        if (task == null && record.metadataRef != null && info == null) {
            if (record.lifecycle == TorrentLifecycle.DELETED && aliases.size == 1) {
                val meta = storage.existingTorrentMetadata(record.storageIdentity())
                if (meta != null) {
                    try {
                        val cached = readStoredMetadata(record, meta, request.webSeeds).torrentInfo
                        val watch = ParseWatch()
                        watch.verified = cached.infoHashes().aliases()
                        watch.state.value = TorrentParseState.Ready(
                            record.torrentId, layout(cached).map { it.layout }, cached.isPrivate, diagnostics(null),
                        )
                        return watch
                    } catch (_: CachedMetadataUnavailable) {
                        // The deleted task has an obsolete metadata reference. Resolve it again.
                    }
                }
            }
            if (record.lifecycle == TorrentLifecycle.READY) {
                try {
                    task = readyTask(record.torrentId)
                } catch (_: CachedMetadataUnavailable) {
                    // Repair a missing verified .torrent through the normal metadata path.
                }
            }
        }
        if (task == null) {
            if (record.lifecycle == TorrentLifecycle.DELETED) {
                // The user re-imported metadata. Ensure the new generation owns subsequent payload.
                reopenRecord(record, if (resumeAfterMetadata) UserRunIntent.RUN else UserRunIntent.PAUSE)
                record = requireNotNull(repo.find(record.torrentId))
            }
            val params = document ?: AddTorrentParams.parseMagnetUri(HashNormalizer.shortMagnet(aliases))
            val privacy = info?.isPrivate ?: record.isPrivate
            val publicTrackers = if (document == null) {
                trackers.trackersFor(TorrentPrivacy.PUBLIC)
            } else emptyList()
            val explicit = request.explicitTrackers
                .filter { it.startsWith("https://") || it.startsWith("http://") || it.startsWith("udp://") }
                .distinct().take(32)
            val privateTrackers = explicit.filterNot { it in publicTrackers }
            if (document == null) {
                params.trackers = if (privacy == true) privateTrackers else (explicit + publicTrackers).distinct()
                params.trackerTiers = params.trackers.indices.toList()
                params.urlSeeds = request.webSeeds
            }
            if (record.lifecycle != TorrentLifecycle.READY) {
                check(repo.markMetadataPending(record.storageIdentity(), time()))
            }
            record = refreshRecord(record.torrentId) ?: record
            if (info == null) publishCards()
            task = addTask(record, params, aliases, privacy)
            storageBlocks.remove(record.torrentId)
            if (document == null) task.privateMagnetTrackers = privateTrackers
        }
        if (task.deleteRequested) throw PieceUnavailable("Torrent is closing")
        val restarting = task.files.isEmpty() &&
            (!task.wantsMetadata() || task.parse.state.value is TorrentParseState.Failed)
        if (request.webSeeds.isNotEmpty()) {
            if (task.files.isNotEmpty()) readStoredMetadata(task.record, task.dirs.meta, request.webSeeds)
            task.magnetWebSeeds.addAll(request.webSeeds)
            if (addMissingWebSeeds(task, request.webSeeds)) requestSnapshot(task)
        }
        rememberPeerHints(task, request.peerHints)
        if (watchId != null) task.watchers.add(watchId)
        if (resumeAfterMetadata) task.resumeAfterMetadata = true
        if (restarting) {
            if (task.parse.state.value is TorrentParseState.Failed) task.parse = ParseWatch()
            task.parseStartedNs = System.nanoTime()
            task.cacheAttempted = false
        }
        if (task.parse.state.value is TorrentParseState.Resolving) {
            task.parse.state.value = TorrentParseState.Resolving(diagnostics(task, resolving = true))
        }
        if (info != null) {
            if (task.files.isEmpty() && info.isPrivate && task.privateMagnetTrackers != null) {
                restrictPrivate(task)
                replacePendingMetadata(task, requireNotNull(request.bytes), fromCache = false)
            } else if (task.files.isEmpty() && !task.handle.status(NativeTorrentSession.STATUS_FLAGS).hasMetadata()) {
                replacePendingMetadata(task, requireNotNull(request.bytes), fromCache = false)
            } else {
                commitMetadata(task, info, requireNotNull(request.bytes))
            }
        }
        applyTask(task)
        publishCards()
        return task.parse
    }

    private suspend fun readyTask(id: String, reopenIntent: UserRunIntent? = null): Task {
        tasks[id]?.let {
            if (it.deleteRequested || it.removalPosted || !it.handle.isValid) throw PieceUnavailable("Torrent is closing")
            if (it.files.isNotEmpty()) return it
            throw CachedMetadataUnavailable()
        }
        var record = repo.find(id) ?: throw PieceUnavailable("Unknown torrent")
        if (reopenIntent != null && record.lifecycle == TorrentLifecycle.DELETED) {
            reopenRecord(record, reopenIntent)
            record = requireNotNull(repo.find(id))
        }
        if (record.lifecycle != TorrentLifecycle.READY) {
            if (record.lifecycle == TorrentLifecycle.ADDING || record.lifecycle == TorrentLifecycle.METADATA_PENDING) {
                throw CachedMetadataUnavailable()
            }
            throw PieceUnavailable("Torrent is not ready")
        }
        val dirs = storage.prepareTorrent(record.storageIdentity())
        val params = readStoredMetadata(record, dirs.meta)
        val info = requireNotNull(params.torrentInfo)
        val aliases = info.infoHashes().aliases()
        val storedFiles = repo.files(id)
        val layout = layout(info)
        require(storedFiles.map { it.layout() } == layout.map { it.layout } && record.isPrivate == info.isPrivate)
        val snapshot = resumeStore.readSnapshot(record.storageIdentity(), dirs.meta)
        val savedResume = snapshot?.bytes?.let(::restoreResume)
            ?.takeIf { it.infoHashes.aliases().toSet() == aliases.toSet() }
        val resume = savedResume?.takeUnless {
            val stale = !it.hasResumePieces() && hasPayloadData(dirs.payload)
            if (stale) DiagnosticLog.w("BtTorrent", "Discarded zero-piece resume; checking payload on disk")
            stale
        }
        val restored = resume?.apply {
            torrentInfo = info
            trackers = params.trackers
            trackerTiers = params.trackerTiers
            swig().set_renamed_files(int_string_map())
        } ?: params
        restored.urlSeeds = (params.urlSeeds + savedResume?.urlSeeds.orEmpty()).distinct()
        val selected = storedFiles.filter { it.selectedForDownload }.map { it.fileIndex }.toSet()
        val peers = if (resume != null && selected.isNotEmpty() &&
            canRestorePeers(info.isPrivate, record.userRunIntent, snapshot?.peerSampleMs ?: 0L, time())
        ) runCatching { resume.recentPeers() }.getOrDefault(emptyList()) else emptyList()
        // Capture the previous storage layout before addTask replaces the saved priorities.
        val boundaries = resume?.let { saved ->
            val priorities = saved.filePriorities()
            val have = saved.swig().get_have_pieces()
            withContext(Dispatchers.IO) {
                restoredFileBoundaries(
                    layout, info.pieceLength(), selected,
                    backed = { it < priorities.size && priorities[it] != Priority.IGNORE },
                    payloadLength = { boundaryPayloadLength(dirs.payload, it) },
                    verified = { it < have.size() && have.get_bit(it) },
                )
            }
        }.orEmpty()
        // Only the initial disk check uses the restored storage. Keep the full selection for installLayout.
        val storageFiles = resumeStorageFiles(layout, info.pieceLength(), selected, boundaries)
        val task = addTask(record, restored, aliases, info.isPrivate, dirs, storageFiles, peers)
        task.restoredBoundaries = boundaries
        if (peers.isNotEmpty()) task.resumePeers = ResumePeerSample(peers, requireNotNull(snapshot).peerSampleMs)
        installLayout(task, info, layout, selected)
        // Playback may already have pinned these subtitles before a paused snapshot.
        // Check them while the handle is still paused, before RUN can export a short slot.
        task.unavailableSubtitles = unavailableRestoredSubtitles(selected, storageFiles) {
            restoredPartsAvailable(task, layout[it])
        }
        refreshFileProgress(task, trackCompletions = false)
        if (resume?.hasResumePieces() == true) task.snapshotSavedBytes = task.fileProgress.sum()
        storageBlocks.remove(id)
        if (errors[id]?.code == "BAD_METADATA") errors.remove(id)
        applyTask(task)
        publishImageCover(task)
        return task
    }

    private suspend fun ensureDownloadSelection(task: Task) {
        if (task.selected.isNotEmpty() && task.record.retention == RetentionIntent.PINNED) return
        val selected = task.selected.ifEmpty {
            task.files.filterNot { it.layout.isPadding }.map { it.layout.fileIndex }.toSet()
        }
        check(repo.pinDownload(task.identity, selected, time()))
        task.selected = selected
        refreshRecord(task.record.torrentId)
    }

    private suspend fun reopenRecord(record: TorrentEntity, intent: UserRunIntent) {
        invalidateMediaIndexCache(record.torrentId)
        val next = record.storageIdentity()
        repairMarker(next)
        check(repo.prepareRedownload(next, time(), intent) != null)
        refreshRecord(record.torrentId)
    }

    private fun invalidateMediaIndexCache(torrentId: String) {
        mediaIndexCache.keys.removeIf { it.torrentId == torrentId }
    }

    private suspend fun repairMarker(identity: TorrentStorageIdentity) {
        val old = storage.readMarker(identity.volumeId, identity.torrentId)
        if (old != null && old != identity) storage.advanceGeneration(old, identity)
    }

    private suspend fun addTask(
        record: TorrentEntity,
        params: AddTorrentParams,
        aliases: List<TorrentHashAlias>,
        privateTorrent: Boolean?,
        existingDirs: TorrentDirectories? = null,
        selectedFiles: Set<Int> = emptySet(),
        resumePeers: List<TcpEndpoint> = emptyList(),
    ): Task {
        ensureSession()
        val dirs = existingDirs ?: storage.prepareTorrent(record.storageIdentity())
        params.savePath = dirs.payload.path
        params.storageMode = StorageMode.STORAGE_MODE_SPARSE
        params.flags = TorrentFlags.PAUSED.or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            .or_(TorrentFlags.DUPLICATE_IS_ERROR).or_(TorrentFlags.APPLY_IP_FILTER)
        if (privateTorrent == true) params.flags = params.flags.or_(privacyFlags)
        params.trackerTiers = trackerTiersFor(privateTorrent, params.trackers.size, params.trackerTiers)
        // Native handles start paused. Only the validated resume path supplies initial peers.
        params.peers(if (privateTorrent == false) resumePeers else emptyList())
        val generation = sequence.incrementAndGet()
        params.swig().setUserdata(client_data_t(generation))
        params.piecePriorities(emptyArray())
        params.torrentInfo?.let { metadata ->
            val files = layout(metadata)
            params.filePriorities(Array(files.size) { index ->
                if (index in selectedFiles) baselinePriority(files[index].layout) else Priority.IGNORE
            })
        }
        val handle = native.add(params, privateTorrent == true)
        return Task(record, handle, generation, dirs, aliases).also {
            tasks[record.torrentId] = it
            handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        }
    }

    private suspend fun replacePendingMetadata(
        task: Task, bytes: ByteArray, fromCache: Boolean, expectedPeer: Task? = null,
    ) {
        check(task.files.isEmpty() && !task.deleteRequested && !task.removalPosted)
        val info = requireNotNull(loadTorrent(bytes).torrentInfo)
        val verified = info.infoHashes().aliases()
        val other = hybridReplacementPeer(verified, task, tasks.values, Task::aliases)
        check(expectedPeer == null || other === expectedPeer)
        if (other != null) {
            // A document or cache hit can arrive before libtorrent reports a conflict. The new
            // handle needs both hashes free, so waiting until commitMetadata is too late.
            layout(info)
            check(!other.deleteRequested && !other.removalPosted)
            for (candidate in listOf(task, other)) {
                val record = requireNotNull(repo.find(candidate.record.torrentId))
                check(record.storageIdentity() == candidate.identity && canRetirePending(record))
            }
            if (info.isPrivate) restrictPrivate(other)
            task.conflictPeer = other
            native.remove(other.handle)
            other.removalPosted = true
        }
        task.replacement = MetadataReplacement(bytes, fromCache)
        native.remove(task.handle)
        task.removalPosted = true
    }

    private suspend fun canRetirePending(record: TorrentEntity): Boolean {
        val id = record.torrentId
        return record.lifecycle in setOf(TorrentLifecycle.ADDING, TorrentLifecycle.METADATA_PENDING) &&
            record.metadataRef == null && tasks[id]?.files.isNullOrEmpty() &&
            refs.values.none { it.ref.file.torrentId == id } &&
            repo.files(id).isEmpty() && repo.historyForTorrent(id).isEmpty()
    }

    private suspend fun finishReplacement(old: Task) {
        val replacement = old.replacement ?: return
        if (!old.nativeClosed() || old.conflictPeer?.nativeClosed() == false) return
        try {
            val params = loadTorrent(replacement.bytes)
            val info = requireNotNull(params.torrentInfo)
            val webSeeds = old.magnetWebSeeds + old.conflictPeer?.magnetWebSeeds.orEmpty()
            mergeWebSeeds(params, webSeeds)
            val task = addTask(old.record, params, old.aliases, info.isPrivate, old.dirs)
            task.magnetWebSeeds.addAll(webSeeds)
            if (!info.isPrivate) {
                rememberPeerHints(task, old.peerHints + old.conflictPeer?.peerHints.orEmpty())
            }
            task.parse = old.parse
            task.parseStartedNs = old.parseStartedNs
            task.trackerFailures = old.trackerFailures
            task.trackerSuccesses = old.trackerSuccesses
            task.resumeAfterMetadata = old.resumeAfterMetadata
            task.backgroundSearch = old.backgroundSearch
            task.watchers.addAll(old.watchers)
            commitMetadata(task, info, replacement.bytes, replacement.fromCache)
        } catch (_: Exception) {
            val current = tasks[old.record.torrentId] ?: old
            failParse(current, "INVALID_METADATA", "无法接入已验证元数据")
            if (current === old) tasks.remove(old.record.torrentId)
            old.conflictPeer?.let { peer ->
                failParse(peer, "HYBRID_CONFLICT", "无法安全归并种子身份")
                if (!peer.deleteRequested && peer.nativeClosed()) tasks.remove(peer.record.torrentId, peer)
            }
        } finally {
            old.replacement = null
        }
    }

    private suspend fun commitMetadata(task: Task, info: TorrentInfo, bytes: ByteArray, fromCache: Boolean = false) {
        val verified = info.infoHashes().aliases()
        val params = loadTorrent(bytes)
        val actual = params.torrentInfo.infoHashes().aliases()
        require(actual.toSet() == verified.toSet() && verified.containsAll(task.aliases))
        val files = layout(info)
        val metadata = VerifiedTorrentMetadata("verified.torrent", info.name(), info.pieceLength(), info.isPrivate, files.map { it.layout })
        // mergeHybrid binds missing aliases atomically. Creating a second PINNED row here
        // would make every new hybrid look like a conflict with an existing download.
        val matching = verified.mapNotNull {
            repo.findByHash(it.hashKind, it.hashBytes)
        }.distinctBy { it.torrentId }
        val other = matching.singleOrNull { it.torrentId != task.record.torrentId }
        if (other != null && !canRetirePending(other)) {
            throw PieceUnavailable("Hybrid matches another task with active data")
        }
        val retiring = other?.let { tasks[it.torrentId] }
        if (retiring != null) {
            // Post removal before binding both aliases. The tick retries once native teardown is complete.
            if (!retiring.removalPosted) {
                native.remove(retiring.handle)
                retiring.removalPosted = true
            }
            if (!retiring.nativeClosed()) {
                task.deferredMetadata = bytes
                return
            }
            task.magnetWebSeeds.addAll(retiring.magnetWebSeeds)
            if (!info.isPrivate) rememberPeerHints(task, retiring.peerHints)
        }
        val body = if (mergeWebSeeds(params, task.magnetWebSeeds)) encodeTorrentMetadata(params) else bytes
        writeMetadataFile(File(task.dirs.meta, metadata.storageRef), body, verified.toSet())
        addMissingWebSeeds(task, task.magnetWebSeeds)
        val v1 = verified.firstOrNull { it.hashKind == HashKind.V1 }
        val v2 = verified.firstOrNull { it.hashKind == HashKind.V2 }
        if (v1 != null && v2 != null) {
            val result = repo.mergeHybrid(task.identity, other?.storageIdentity(), v1.hashBytes, v2.hashBytes, metadata, time())
            if (result is HybridMergeResult.Conflict) throw PieceUnavailable(result.reason)
        } else {
            check(repo.commitMetadata(task.identity, metadata, time()))
        }
        refreshRecord(task.record.torrentId)
        other?.let { refreshRecord(it.torrentId) }
        val selected = repo.files(task.record.torrentId).filter { it.selectedForDownload }.map { it.fileIndex }.toSet()
        task.aliases = verified
        task.fromCache = fromCache
        installLayout(task, info, files, selected)
        if (task.resumeAfterMetadata && task.record.userRunIntent == UserRunIntent.RUN) {
            ensureDownloadSelection(task)
            task.resumeAfterMetadata = false
        }
        if (errors[task.record.torrentId]?.code == "BAD_METADATA") errors.remove(task.record.torrentId)
        retiring?.let {
            tasks.remove(it.record.torrentId)
            task.watchers.addAll(it.watchers)
            it.parse.verified = verified
            it.parse.state.value = task.parse.state.value
            it.cacheJob?.cancel()
        }
        applyTask(task)
        publishCards()
    }

    private fun installLayout(task: Task, info: TorrentInfo, files: List<NativeFile>, selected: Set<Int>) {
        task.files = files
        task.cachedRangesDirty = true
        val videoStems = files.map { it.layout }.filter { extension(it) in videoExtensions }
            .mapTo(hashSetOf()) { it.relativePath.substringBeforeLast('.').lowercase() }
        task.images = files.map { it.layout }.filter {
            !it.isPadding && it.sizeBytes > 0 &&
                extension(it) in coverExtensions
        }.sortedBy { file ->
            val stem = file.relativePath.substringBeforeLast('.').lowercase()
            when {
                listOf("cover", "poster", "folder", "thumb", "fanart").any { it in stem.substringAfterLast('/') } -> 0
                stem in videoStems -> 1
                else -> 2
            }
        }
        task.pieceLength = info.pieceLength()
        task.pieceCount = info.numPieces()
        task.totalEngineBytes = info.totalSize()
        task.selected = selected
        task.privateMagnetTrackers = null
        task.backgroundSearch = false
        if (task.scheduler == null) task.scheduler = newScheduler(task.pieceLength)
        if (info.isPrivate) {
            task.peerHints.clear()
            task.handle.setFlags(privacyFlags)
        } else {
            task.handle.unsetFlags(privacyFlags)
            val existing = task.handle.trackers().mapTo(mutableSetOf()) { it.url() }
            trackers.trackersFor(TorrentPrivacy.PUBLIC)
                .filter { existing.add(it) }.forEach { task.handle.addTracker(AnnounceEntry(it)) }
        }
        task.parse.verified = task.aliases
        task.parse.state.value = TorrentParseState.Ready(
            task.record.torrentId, files.map { it.layout }, info.isPrivate, diagnostics(task),
        )
    }

    private fun restrictPrivate(task: Task) {
        task.peerHints.clear()
        task.handle.setFlags(privacyFlags)
        task.handle.replaceTrackers(emptyList())
        // After the public trackers are gone; the re-added private handle is counted again in native.add.
        native.markPrivate(task.handle)
        task.handle.pause()
        task.running = false
        task.handle.swig().clear_peers()
        task.cacheJob?.cancel()
    }

    private fun refreshFileProgress(task: Task, trackCompletions: Boolean = true, exact: Boolean = true) {
        if (task.files.isEmpty() || task.deleteRequested || task.removalPosted || !task.handle.isValid) return
        val previous = task.fileProgress
        task.fileProgress = task.handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
        if (exact) task.fileProgressExact = task.handle.fileProgress()
        task.lastProgressRefreshMs = SystemClock.elapsedRealtime()
        if (trackCompletions && task.files.any {
                val file = it.layout
                !file.isPadding && file.sizeBytes > 0 &&
                    (previous.getOrNull(file.fileIndex) ?: 0L) < file.sizeBytes &&
                    task.verifiedBytes(file) == file.sizeBytes
            }
        ) requestSnapshot(task)
    }

    private fun hasPayloadData(root: File): Boolean {
        if (!root.isDirectory) return false
        return Files.walk(root.toPath()).use { paths ->
            paths.anyMatch { Files.isRegularFile(it, NOFOLLOW_LINKS) && Files.size(it) > 0L }
        }
    }

    private fun readablePayload(task: Task, file: TorrentFileLayout, downloaded: Long): String? {
        if (downloaded <= 0) return null
        return try {
            val root = task.dirs.payload.toPath().toRealPath()
            val path = root.resolve(file.relativePath).toRealPath()
            if (!path.startsWith(root) || !Files.isRegularFile(path) || !Files.isReadable(path)) return null
            path.toString().takeIf { Files.size(path) >= downloaded }
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun publishImageCover(task: Task) {
        if (task.deleteRequested || task.removalPosted) return
        // V7-34 A11: a cover whose file vanished (cache cleanup, manual delete) counts as missing and is rebuilt.
        if (task.record.coverPath != null && !clearCoverIfMissing(task)) return
        if (task.coverJob?.isActive == true) return
        val image = task.images.firstNotNullOfOrNull { file ->
            val downloaded = task.verifiedBytes(file)
            if (downloaded == file.sizeBytes) readablePayload(task, file, downloaded)?.let { file to File(it) } else null
        }
        // V7-34 A10: wait only while an image is complete or still worth downloading; otherwise fall back to a video frame.
        if (image == null && imageCoverPending(task)) return
        val video = if (image == null) task.files.firstOrNull {
            it.layout.fileIndex in task.selected && extension(it.layout) in videoExtensions
        } ?: task.files.firstOrNull { !it.layout.isPadding && extension(it.layout) in videoExtensions } else null
        if (video != null && video.layout.sizeBytes > 0) {
            val size = video.layout.sizeBytes
            // V7-34 A8: a video smaller than 16 MiB must still be able to reach its own minimum.
            val minimum = minOf(size, maxOf(16L * 1024 * 1024, (size - 1) / 10 + 1))
            if (task.verifiedBytes(video.layout) >= minimum) {
                val prefix = verifiedPrefix(task, video)
                val attempted = task.coverAttemptPrefix
                val now = SystemClock.elapsedRealtime()
                val backedOff = attempted != 0L && now - task.coverAttemptAtMs < coverRetryDelayMs(task.coverFailures)
                if (prefix >= minimum && !backedOff) {
                    val complete = prefix == size
                    val retry = when {
                        attempted == 0L -> true
                        complete -> prefix != attempted
                        // V7-34 A7: the sampler already read past the verified prefix, so prefix growth alone cannot
                        // help. Retry once when the tail piece is verified, then again when the file is complete.
                        task.coverExceededPrefix -> !task.coverTailTried &&
                            task.handle.havePiece(pieceAt(task, video, size - 1))
                        else -> prefix - attempted >= maxOf(task.pieceLength.toLong(), 16L * 1024 * 1024, size / 20)
                    }
                    if (retry) {
                        task.coverAttemptPrefix = prefix
                        task.coverAttemptAtMs = now
                        val tailFrom = if (task.coverExceededPrefix && !complete) {
                            task.coverTailTried = true
                            verifiedTailStart(task, video)
                        } else null
                        scheduleCover(task, video.layout, prefix = prefix, tailFrom = tailFrom)
                        return
                    }
                }
            }
            if (!task.coverCacheChecked) {
                task.coverCacheChecked = true
                scheduleCover(task, video.layout)
            }
        } else if (image != null) {
            scheduleCover(task, image.first, image = image.second)
        }
    }

    internal suspend fun previewFramesSaved(file: TorrentFileRef) = call {
        val task = activeTask(file.torrentId) ?: return@call
        if (task.record.coverPath != null || imageCoverPending(task) || task.coverJob?.isActive == true) return@call
        val layout = task.files.getOrNull(file.fileIndex)?.layout ?: return@call
        scheduleCover(task, layout)
    }

    /**
     * V7-34 A11: true only when the stored cover file is gone and the database field was cleared, so the caller can
     * rebuild it right away. Checked at most every 30 s per task and skipped while the volume is unavailable.
     */
    private suspend fun clearCoverIfMissing(task: Task): Boolean {
        val path = task.record.coverPath ?: return false
        val id = task.record.torrentId
        if (id in storageBlocks) return false
        val now = SystemClock.elapsedRealtime()
        if (task.coverExistsCheckedAtMs != 0L && now - task.coverExistsCheckedAtMs < 30_000L) return false
        task.coverExistsCheckedAtMs = now
        if (File(path).isFile) return false
        if (!repo.clearMissingCover(task.identity, path, time())) return false
        task.coverCacheChecked = false
        task.coverAttemptPrefix = 0L
        task.coverAttemptAtMs = 0L
        task.coverFailures = 0
        task.coverExceededPrefix = false
        task.coverTailTried = false
        refreshRecord(id)
        publishCards()
        return true
    }

    override suspend fun clearPreviewAndCoverCache() {
        withTimeout(60_000) { call { clearOrphanedCaches() } }
    }

    /**
     * V7-34 A11 (item 6): runs in the mailbox. Keeps every cover a torrent or history row references (archived
     * history-cover.* included) and every preview directory of an existing torrent; a cover written during the sweep
     * is either already referenced or rebuilt later by [clearCoverIfMissing].
     */
    private suspend fun clearOrphanedCaches() {
        ensureInitialized()
        val dirs = storage.cacheDirectories()
        val referenced = repo.referencedCoverPaths()
            .mapTo(hashSetOf()) { File(it).toPath().toAbsolutePath().normalize().toString() }
        val keptPreviews = hashSetOf<String>()
        for (record in repo.observeTorrents().first()) {
            keptPreviews.add(requireNotNull(storage.previewDirectory(TorrentFileRef(record.torrentId, 0)).parentFile).name)
            PreviewFrameCache.torrentDirectory(storage, storedAliases(record.torrentId))?.let { keptPreviews.add(it.name) }
        }
        withContext(Dispatchers.IO) { deleteUnreferencedCovers(dirs.covers, referenced) }
        val orphanedPreviews = withContext(Dispatchers.IO) {
            dirs.previews.listFiles()?.filter { it.name !in keptPreviews }.orEmpty()
        }
        for (entry in orphanedPreviews) deleteTree(entry)
    }

    private fun deleteUnreferencedCovers(root: File, referenced: Set<String>) {
        val rootPath = root.toPath()
        if (!Files.isDirectory(rootPath, NOFOLLOW_LINKS)) return
        val freshTemp = System.currentTimeMillis() - 10 * 60_000L
        Files.walk(rootPath).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { path ->
                if (path == rootPath) return@forEach
                val file = path.toFile()
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    if (file.list()?.isEmpty() == true) Files.delete(path)
                } else if (path.toAbsolutePath().normalize().toString() !in referenced &&
                    !(file.name.endsWith(".tmp") && file.lastModified() > freshTemp)
                ) {
                    Files.delete(path)
                }
            }
        }
    }

    /** V7-34 A9: resumes from the last confirmed piece instead of rescanning from the file start every tick. */
    private fun verifiedPrefix(task: Task, file: NativeFile): Long {
        val first = pieceAt(task, file, 0)
        val last = pieceAt(task, file, file.layout.sizeBytes - 1)
        var piece = maxOf(first, task.prefixScan[file.layout.fileIndex] ?: first)
        while (piece <= last && task.handle.havePiece(piece)) piece++
        task.prefixScan[file.layout.fileIndex] = piece
        if (piece > last) return file.layout.sizeBytes
        return (piece.toLong() * task.pieceLength - file.offset).coerceAtLeast(0)
    }

    /** Start offset of the contiguous verified run that ends at the file's last piece, or null if the tail is missing. */
    private fun verifiedTailStart(task: Task, file: NativeFile): Long? {
        val first = pieceAt(task, file, 0)
        var piece = pieceAt(task, file, file.layout.sizeBytes - 1)
        if (!task.handle.havePiece(piece)) return null
        while (piece > first && task.handle.havePiece(piece - 1)) piece--
        return (piece.toLong() * task.pieceLength - file.offset).coerceAtLeast(0)
    }

    /** 30 s shl failures, capped at 10 minutes. */
    private fun coverRetryDelayMs(failures: Int): Long = (30_000L shl failures.coerceIn(0, 5)).coerceAtMost(10 * 60_000L)

    /** An automatic cover image must be small and span few pieces, otherwise it costs more than a video frame. */
    private fun coverImageFits(task: Task, layout: TorrentFileLayout): Boolean {
        if (layout.sizeBytes <= 0 || layout.sizeBytes > 2L * 1024 * 1024) return false
        val file = task.files.getOrNull(layout.fileIndex) ?: return false
        val span = pieceAt(task, file, layout.sizeBytes - 1) - pieceAt(task, file, 0) + 1
        return span.toLong() * task.pieceLength <= 4L * 1024 * 1024
    }

    /** True while an image cover is complete or still worth waiting for; false means fall back to a video frame. */
    private fun imageCoverPending(task: Task): Boolean =
        task.images.any { task.verifiedBytes(it) == it.sizeBytes } || automaticCoverFile(task) != null

    private suspend fun recordCoverFailure(task: Task, exceededPrefix: Boolean) {
        try {
            call {
                if (activeTask(task.record.torrentId) === task) {
                    task.coverFailures = minOf(task.coverFailures + 1, 16)
                    if (exceededPrefix) task.coverExceededPrefix = true
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The task is closing; there is nothing left to back off.
        }
    }

    private fun scheduleCover(
        task: Task, layout: TorrentFileLayout, image: File? = null, prefix: Long = 0L, tailFrom: Long? = null,
    ) {
        val id = task.record.torrentId
        val exceeded = java.util.concurrent.atomic.AtomicBoolean(false)
        val file = TorrentFileRef(id, layout.fileIndex)
        val aliases = task.aliases.toList()
        val ref = TorrentReadRef(file, layout.sizeBytes, sequence.incrementAndGet(), task.generation, Job(), release = ::releaseRef)
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val directory = storage.coverDirectory(PlaybackMediaKey.Bt(id, layout.fileIndex))
                val output = if (image != null) {
                    PosterCover.save(directory, extension(layout)) { image.copyTo(it, overwrite = true) }
                } else {
                    val preview = PreviewFrameCache.directory(storage, aliases, layout.fileIndex, layout.sizeBytes)
                    val bitmap = PosterCover.fromPreview(preview)
                        ?: PosterCover.fromVerifiedPrefix(pieceReader, ref, prefix, tailFrom ?: Long.MAX_VALUE) { exceeded.set(true) }
                    if (bitmap == null) {
                        // A cache-only attempt (prefix == 0) is not a decode failure and must not extend the backoff.
                        if (prefix > 0) recordCoverFailure(task, exceeded.get())
                        return@launch
                    }
                    try {
                        PosterCover.save(directory, "jpg") { target ->
                            target.outputStream().use {
                                if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 84, it)) {
                                    throw IOException("Cannot save video cover")
                                }
                            }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                call {
                    if (activeTask(id) === task && repo.setMissingCover(task.identity, output.absolutePath, time())) {
                        task.coverFailures = 0
                        refreshRecord(id)
                        requestSnapshot(task)
                        applyTask(task)
                        publishCards()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.i("BtTorrent", "Cover pending · ${DiagnosticLog.errorSummary(error)}")
                if (prefix > 0) recordCoverFailure(task, exceeded.get())
            } finally {
                ref.close()
            }
        }
        registerRef(task, ref, preview = false, onRevoke = { job.cancel() })
        job.invokeOnCompletion { ref.close() }
        task.coverJob = job
        job.start()
    }

    private fun layout(info: TorrentInfo): List<NativeFile> {
        require(info.pieceLength() in 1..32 * 1024 * 1024 && info.numFiles() > 0)
        val storage = info.files()
        val paths = mutableSetOf<String>()
        return (0 until info.numFiles()).map { index ->
            require(!storage.fileAbsolutePath(index))
            require(!storage.swig().file_flags(index).and_(file_storage.flag_symlink).non_zero())
            val path = storage.filePath(index)
            val padding = storage.padFileAt(index)
            require(padding || paths.add(path)) { "Duplicate torrent file path" }
            NativeFile(TorrentFileLayout(index, path, storage.fileSize(index), padding), storage.fileOffset(index))
        }
    }

    private suspend fun storedAliases(id: String): List<TorrentHashAlias> =
        repo.aliases(id).map { TorrentHashAlias(it.hashKind, it.hashBytes) }

    private suspend fun readStoredMetadata(
        record: TorrentEntity, meta: File, webSeeds: Collection<String> = emptyList(),
    ): AddTorrentParams {
        val saved = record.metadataRef?.takeIf { it == "verified.torrent" } ?: throw CachedMetadataUnavailable()
        val aliases = storedAliases(record.torrentId).toSet()
        val file = File(meta, saved)
        val params = loadTorrent(readMetadataFile(file, aliases))
        // Save configuration even when there are no verified pieces for a resume snapshot.
        if (mergeWebSeeds(params, webSeeds)) writeMetadataFile(file, encodeTorrentMetadata(params), aliases)
        return params
    }

    private fun mergeWebSeeds(params: AddTorrentParams, seeds: Collection<String>): Boolean {
        if (seeds.isEmpty()) return false
        val existing = params.urlSeeds
        val merged = (existing + seeds).distinct()
        if (merged == existing) return false
        params.urlSeeds = merged
        return true
    }

    private fun encodeTorrentMetadata(params: AddTorrentParams): ByteArray {
        val buffer = libtorrent.write_torrent_file_buf_ex(params.swig())
        return try {
            require(buffer.size in 1..MAX_TORRENT_BYTES)
            Vectors.byte_vector2bytes(buffer)
        } finally {
            buffer.delete()
        }
    }

    private fun addMissingWebSeeds(task: Task, seeds: Collection<String>): Boolean {
        if (seeds.isEmpty()) return false
        val existing = task.handle.urlSeeds().toHashSet()
        val missing = seeds.filter { existing.add(it) }
        missing.forEach(task.handle::addUrlSeed)
        return missing.isNotEmpty()
    }

    private suspend fun writeMetadataFile(file: File, bytes: ByteArray, aliases: Set<TorrentHashAlias>) =
        withContext(Dispatchers.IO) {
            snapshots.write(file, bytes, MAX_TORRENT_BYTES) {
                runCatching { loadTorrent(it).torrentInfo.infoHashes().aliases().toSet() == aliases }.getOrDefault(false)
            }
        }

    private suspend fun readMetadataFile(file: File, aliases: Set<TorrentHashAlias>): ByteArray = withContext(Dispatchers.IO) {
        snapshots.read(file, MAX_TORRENT_BYTES) {
            runCatching { loadTorrent(it).torrentInfo.infoHashes().aliases().toSet() == aliases }.getOrDefault(false)
        } ?: throw CachedMetadataUnavailable()
    }

    private fun refreshFilePriorities(task: Task, force: Boolean = false) {
        if (task.files.isEmpty()) return
        val downloading = task.record.retention == RetentionIntent.PINNED &&
            task.record.userRunIntent == UserRunIntent.RUN
        val playing = refs.values.filter {
            it.playback && it.ref.generation == task.generation && it.ref.lifetime.isActive
        }.mapTo(mutableSetOf()) { it.ref.file.fileIndex }
        val coverFile = automaticCoverFile(task)
        val selection = FilePrioritySelection(
            task.selected, playing, downloading, coverFile?.fileIndex, task.unavailableSubtitles,
        )
        val change = selection.changeFrom(task.fileSelection, force)
        if (change == FilePrioritySelection.Change.NONE) return
        // V7-34: same-stem subtitles pinned for playback and the automatic cover image must not be capped below playback pieces.
        val companionFiles = mutableSetOf<Int>()
        if (downloading) {
            playing.forEach { companionFiles.addAll(sameStemCompanions(task, it)) }
            coverFile?.let { companionFiles.add(it.fileIndex) }
        }
        val baseline = Array(task.pieceCount) { Priority.IGNORE }
        val fileBaseline = Array(task.pieceCount) { Priority.IGNORE }
        val bookends = mutableSetOf<Int>()
        val playbackPieces = mutableSetOf<Int>()
        val companionPieces = mutableSetOf<Int>()
        for (index in selection.storage) {
            val file = task.files[index]
            if (file.layout.sizeBytes == 0L || file.layout.isPadding) continue
            val priority = baselinePriority(file.layout)
            val pieces = pieceAt(task, file, 0)..pieceAt(task, file, file.layout.sizeBytes - 1)
            fileBaseline.raiseFilePieces(pieces, priority)
            if (index !in selection.wanted) continue
            baseline.raiseFilePieces(pieces, priority)
            if (index in playing) {
                playbackPieces.addAll(pieces)
            } else if (index in companionFiles) {
                companionPieces.addAll(pieces)
            }
            if (extension(file.layout) in videoExtensions) {
                videoBookends(file.offset, file.layout.sizeBytes, task.pieceLength).forEach { bookends.addAll(it) }
            }
        }
        task.priorityPlan = PiecePriorityPlan(
            baseline, bookends, playbackPieces, fileBaseline, task.priorityPlan, companionPieces,
        )
        // A native file update resets piece priorities and requires another replay on FILE_PRIO.
        if (change == FilePrioritySelection.Change.FILES_AND_PIECES) {
            task.handle.prioritizeFiles(Array(task.files.size) {
                if (it in selection.storage) baselinePriority(task.files[it].layout) else Priority.IGNORE
            })
        }
        task.fileSelection = selection
        applyWindow(task, true)
    }

    /** V7-34 A10: the first image of at most 2 MiB that spans at most 4 MiB of pieces and is not complete yet. */
    private fun automaticCoverFile(task: Task): TorrentFileLayout? =
        task.images.firstOrNull { coverImageFits(task, it) }?.takeIf {
            task.selected.isNotEmpty() && task.record.coverPath == null && task.verifiedBytes(it) < it.sizeBytes
        }

    private fun applyTask(task: Task) {
        if (task.removalPosted || !task.handle.isValid) return
        val allowed = blockReason(task.record.torrentId) == null && !task.deleteRequested
        refreshFilePriorities(task)
        applyWindow(task, false)
        val needed = if (task.files.isEmpty()) task.wantsMetadata() &&
            task.parse.state.value is TorrentParseState.Resolving else {
            val wantsDownload = task.record.retention == RetentionIntent.PINNED &&
                task.record.userRunIntent == UserRunIntent.RUN && task.selected.isNotEmpty()
            val missingDemand = task.scheduler?.hasMissingDemand == true
            missingDemand || task.scheduler?.hasPlaybackSession == true ||
                (wantsDownload && (automaticCoverFile(task) != null ||
                    !(settings?.stopSeedingOnComplete == true && task.downloadFinished())))
        }
        if (task.record.userRunIntent != UserRunIntent.RUN || task.selected.isEmpty()) {
            task.restoreAnnounce.cancel()
            task.restorePeerProbe = null
        }
        val running = allowed && needed
        if (running != task.running) {
            task.running = running
            if (running) task.handle.resume() else task.handle.pause()
        }
        if (allowed) connectPeerHints(task)
    }

    private fun rememberPeerHints(task: Task, peers: Collection<MagnetPeer>) {
        if (task.record.isPrivate == true) return
        for (peer in peers) {
            if (task.peerHints.size >= HashNormalizer.MAX_PEER_HINTS) break
            task.peerHints.add(peer)
        }
    }

    private fun connectPeerHints(task: Task) {
        if (task.record.isPrivate == true || task.peerHints.isEmpty() || task.resolvingPeerHints) return
        val network = binding?.activeNetwork
        val peers = task.peerHints.toList()
        task.resolvingPeerHints = true
        scope.launch(Dispatchers.IO) {
            val endpoints = peers.mapNotNull { peer ->
                try {
                    val address = if (network != null) network.getByName(peer.host) else InetAddress.getByName(peer.host)
                    address.hostAddress?.let { it to peer.port }
                } catch (_: Exception) {
                    null
                }
            }
            post {
                task.resolvingPeerHints = false
                val id = task.record.torrentId
                if (tasks[id] !== task || task.record.isPrivate == true || task.deleteRequested || task.removalPosted ||
                    !task.handle.isValid || blockReason(id) != null || binding?.activeNetwork != network
                ) return@post
                task.peerHints.removeAll(peers.toSet())
                for ((address, port) in endpoints) {
                    try {
                        val endpoint = TcpEndpoint(address, port).swig()
                        try {
                            task.handle.swig().connect_peer(endpoint)
                        } finally {
                            endpoint.delete()
                        }
                    } catch (error: Exception) {
                        DiagnosticLog.w("BtTorrent", "Could not add a magnet peer endpoint (${error.javaClass.simpleName})")
                    }
                }
            }
        }
    }

    private fun applyWindow(task: Task, force: Boolean) {
        val scheduler = task.scheduler ?: return
        val plan = task.priorityPlan ?: return
        val allowed = blockReason(task.record.torrentId) == null && !task.deleteRequested
        fun schedule(verified: (Int) -> Boolean, lastMissing: Int = Int.MAX_VALUE) = scheduler.apply(
            allowed, force, verified,
            applyPriorities = { focused, urgent, replay ->
                plan.applyChanges(task.nativeId, native.playbackSeeds, focused, urgent, replay, scheduler.restrictToPlayback) {
                    applyPiecePriorityChanges(task, it)
                }
            },
            update = { index, deadline ->
                if (deadline == null) task.handle.resetPieceDeadline(index)
                else task.handle.setPieceDeadline(index, deadline)
            },
            lastMissingPiece = lastMissing,
        )
        if (allowed && scheduler.hasPlaybackSession) {
            withPieceSnapshot(task) { bits ->
                val size = bits.size()
                val scanEnd = playbackScanEnd(task.pieceCount, size, size > 0 && bits.isAllSet)
                schedule({ piece -> piece < size && bits.getBit(piece) }, scanEnd)
            }
        } else schedule(task.handle::havePiece)
    }

    private fun applyPiecePriorityChanges(task: Task, changes: Map<Int, Priority>) {
        val plan = task.priorityPlan ?: return
        val only = task.scheduler?.tailPiece
        val transition = if (only == null) plan.tailTransition(null) else withPieceSnapshot(task) { bits ->
            val size = bits.size()
            plan.tailTransition(only, bits.count()) { it < size && bits.getBit(it) }
        }
        transition?.let { priorities ->
            // Completing the sole wanted piece momentarily makes this torrent look finished.
            native.playbackSeeds.applyPriorities(task.nativeId, only != null) {
                task.handle.prioritizePieces(priorities)
            }
            return
        }
        if (changes.isEmpty()) return
        val patch = int_byte_pair_vector()
        val entry = int_byte_pair()
        try {
            patch.reserve(changes.size)
            for ((piece, priority) in changes) {
                entry.first = piece
                entry.second = priority.swig()
                patch.add(entry)
            }
            task.handle.swig().prioritize_pieces_ex(patch)
        } finally {
            entry.delete()
            patch.delete()
        }
    }

    private fun applyPolicy() {
        if (!started) return
        val policy = network.state.value
        val prefs = settings
        val allowed = prefs != null && (serviceActive || appInForeground()) && !foregroundLimit.get() &&
            policy.isConnected && !(prefs.wifiOnlyDownload && !policy.hasWifi)
        val next = NetworkBinding(
            allowed, rate(prefs?.uploadLimitKbps ?: NativeTorrentSession.DEFAULT_UPLOAD_KBPS),
            rate(prefs?.downloadLimitKbps), policy.activeNetwork,
        )
        val previous = binding
        val networkChanged = previous?.activeNetwork != next.activeNetwork
        val reopen = next.allowed && previous != null && networkChanged
        if (next != binding) {
            if (networkChanged) {
                tasks.values.forEach {
                    if (it.cacheJob?.isActive == true) it.cacheAttempted = false
                    it.cacheJob?.cancel()
                }
            }
            if (previous?.allowed == true && !allowed) {
                // Take the route-table snapshot before disabling DHT destroys its live state.
                saveDht()
            }
            if (networkChanged || previous?.allowed != next.allowed) listenPortRetries = 0
            binding = next
            native.configure(next.allowed, next.upload, next.download, listenPort, reopen)
        }
        for (task in tasks.values) {
            if (blockReason(task.record.torrentId) != null) task.cacheJob?.cancel()
            applyTask(task)
        }
        applyBandwidthCoordination()
        if (reopen) reannounceActiveTasks()
        for (waiter in pending.toList()) {
            val task = tasks[waiter.ref.file.torrentId] ?: continue
            if (!waiter.result.isCompleted && blockReason(task.record.torrentId) != null &&
                !task.handle.havePiece(waiter.key.index)
            ) abortWaiter(waiter, "Network policy blocks missing Piece")
        }
        publishCards()
    }

    private fun applyBandwidthCoordination() {
        val enabled = settings?.enablePlaybackBandwidthCoordination != false && binding?.allowed == true
        val nowMs = SystemClock.elapsedRealtime()
        val playbacks = refs.values.filter { it.playback && it.ref.lifetime.isActive }.map { owner ->
            val torrentId = owner.ref.file.torrentId
            val task = tasks[torrentId]
            val blocked = owner.blockedOnMissingPiece ||
                (task != null && task.pieceWaits.keys.any { it.ref.probeBudgetId == owner.ref.id })
            val verifiedFile = owner.ref.sizeBytes > 0L &&
                task?.fileProgress?.getOrNull(owner.ref.file.fileIndex) == owner.ref.sizeBytes
            BandwidthCoordinator.PlaybackDemandSnapshot(
                torrentId = torrentId,
                activeStreaming = task?.scheduler?.hasPlaybackSession == true,
                paused = owner.playbackPaused,
                continuousPlayableMs = owner.continuousPlayableMs,
                blockedOnMissingPiece = blocked,
                verifiedToEnd = verifiedFile || owner.verifiedToEnd,
            )
        }
        val accessors = tasks.values.filter { !it.deleteRequested && !it.removalPosted && it.handle.isValid }.map { task ->
            BandwidthCoordinator.TaskLimitAccessor(
                torrentId = task.record.torrentId,
                running = task.running,
                readLimitBps = { runCatching { task.handle.getDownloadLimit() }.getOrDefault(0) },
                writeLimitBps = { limit -> runCatching { task.handle.setDownloadLimit(limit) } },
            )
        }
        val status = bandwidthCoordinator.evaluate(enabled, nowMs, playbacks, accessors)
        for (task in tasks.values) {
            val prevActive = task.backgroundThrottleActive
            val prevLimit = task.backgroundThrottleLimitBps
            val lim = status.throttledTaskLimits[task.record.torrentId]
            task.backgroundThrottleActive = lim != null
            task.backgroundThrottleLimitBps = lim
            if (prevActive != task.backgroundThrottleActive || prevLimit != lim) {
                val playableMs = playbacks.firstOrNull { it.activeStreaming }?.continuousPlayableMs
                DiagnosticLog.i("BtTorrent", "Bandwidth throttle handle=${task.nativeId} " +
                    "active=${lim != null} limitBps=${lim ?: 0} prevLimitBps=${prevLimit ?: 0} " +
                    "playableMs=${playableMs ?: -1} enabled=$enabled")
            }
        }
    }

    private fun reannounceActiveTasks() {
        for (task in tasks.values) {
            if (!task.running || task.deleteRequested || task.removalPosted || !task.handle.isValid) continue
            reannounce(task)
        }
    }

    private fun reannounce(task: Task) {
        // A socket or listener change already prompts discovery, including during startup.
        task.restoreAnnounce.cancel()
        task.handle.forceReannounce()
        if (task.record.isPrivate != true) task.handle.forceDHTAnnounce()
    }

    private fun sampleRestoredPeers(task: Task) {
        val probe = task.restorePeerProbe ?: return
        val status = task.status ?: return
        if (task.downloadFinished() || task.record.isPrivate != false) {
            task.restorePeerProbe = null
            return
        }
        if (!task.running || status.state() != TorrentStatus.State.DOWNLOADING) return
        val elapsed = probe.dueAt(SystemClock.elapsedRealtime()) ?: return
        if (probe.finished) task.restorePeerProbe = null
        val summary = runCatching { probe.measure(task.handle).summary() }.getOrDefault("sample=unavailable")
        DiagnosticLog.i("BtTorrent", "Restore peers handle=${task.nativeId} elapsedMs=$elapsed " +
            "pool=${status.listPeers()} totalPeers=${status.numPeers()} $summary")
    }

    private fun announceRestoredDownload(task: Task) {
        if (!task.restoreAnnounce.pending) return
        val status = task.status ?: return
        if (task.restoreAnnounce.takeIfReady(
                running = task.running,
                downloading = status.state() == TorrentStatus.State.DOWNLOADING,
                finished = task.downloadFinished(),
                peers = status.numPeers(),
            )
        ) {
            reannounce(task)
            DiagnosticLog.i("BtTorrent", "Restored public download requested tracker and DHT announce")
        }
    }

    private fun blockReason(id: String): RunBlockReason? = when {
        id in storageBlocks -> RunBlockReason.STORAGE_UNAVAILABLE
        foregroundLimit.get() -> RunBlockReason.FOREGROUND_LIMIT
        id in stopped -> RunBlockReason.NETWORK_STOPPED
        binding?.allowed == true -> null
        settings?.wifiOnlyDownload == true && network.state.value.let { it.isConnected && !it.hasWifi } ->
            RunBlockReason.WIFI_REQUIRED
        else -> RunBlockReason.NETWORK_STOPPED
    }

    private fun appInForeground(): Boolean = ActivityManager.RunningAppProcessInfo().let {
        ActivityManager.getMyMemoryState(it)
        it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun requestForeground() {
        if (!serviceActive && appInForeground() && TorrentForegroundService.start(app) &&
            foregroundLimit.getAndSet(false)
        ) applyPolicy()
    }

    private fun pumpReads() {
        val ordered = pending.filter { !it.result.isCompleted }.sortedBy { it.use == PieceUse.PREVIEW }
        for (waiter in ordered) {
            val task = tasks[waiter.key.torrentId] ?: continue
            if (task.generation != waiter.key.generation || task.deleteRequested || task.removalPosted ||
                !task.handle.isValid || !waiter.ref.lifetime.isActive
            ) continue
            if (waiter.use == PieceUse.PREVIEW && !pool.canAttachPreview(waiter.key)) continue
            val existing = pool.slots[waiter.key]
            if (!task.handle.havePiece(waiter.key.index)) {
                if (existing != null && existing.actualSize != null && existing.consumers.isEmpty()) {
                    pool.release(waiter.key, existing)
                }
                continue
            }
            if (existing != null) {
                existing.consumers.add(waiter)
                existing.actualSize?.let { deliver(waiter, existing, it) }
                continue
            }
            val nativeKey = NativeReadKey(task.nativeId, waiter.key.index)
            val slot = try {
                pool.reserve(waiter.key, nativeKey, pieceSize(task, waiter.key.index), waiter.use)
            } catch (error: PieceUnavailable) {
                DiagnosticLog.w("BtTorrent", DiagnosticLog.errorSummary(error))
                abortWaiter(waiter, requireNotNull(error.message))
                continue
            } ?: continue
            slot.consumers.add(waiter)
            val fileIndex = waiter.key.boundaryFile
            if (fileIndex != null) {
                readRestoredBoundary(task, waiter.key, slot, task.files[fileIndex])
                continue
            }
            try {
                task.handle.readPiece(waiter.key.index)
            } catch (failure: Exception) {
                pool.release(waiter.key, slot)
                waiter.result.completeExceptionally(PieceUnavailable("Native Piece request failed"))
            }
        }
    }

    private fun readRestoredBoundary(task: Task, key: PieceKey, slot: PiecePool.Slot, file: NativeFile) {
        val start = key.index.toLong() * task.pieceLength
        scope.launch(Dispatchers.IO) {
            val success = try {
                readFileBoundary(task.dirs.payload, file, start, slot.bytes)
                true
            } catch (failure: IOException) {
                false
            } catch (failure: SecurityException) {
                false
            }
            post {
                if (pool.slots[key] !== slot) return@post
                val valid = success && tasks[key.torrentId] === task && !task.removalPosted && !task.deleteRequested &&
                    task.handle.isValid && task.handle.havePiece(key.index)
                slot.actualSize = if (valid) slot.bytes.size else 0
                for (reader in slot.consumers) {
                    if (valid && reader.ref.lifetime.isActive) deliver(reader, slot, slot.bytes.size)
                    else abortWaiter(reader, "Verified file boundary read failed")
                }
                pool.retainIdle(key, slot)
                pumpReads()
            }
        }
    }

    private fun deliver(waiter: PieceWaiter, slot: PiecePool.Slot, size: Int) {
        try {
            val count = waiter.location.readLength(waiter.length, waiter.ref.sizeBytes - waiter.localOffset, size)
            waiter.result.complete(PieceSlice(slot.bytes, waiter.location.offset, count))
        } catch (error: PieceUnavailable) {
            waiter.result.completeExceptionally(error)
        }
    }

    private fun abortWaiter(waiter: PieceWaiter, message: String, reason: PieceFailure = PieceFailure.UNAVAILABLE) {
        if (waiter.result.completeExceptionally(PieceUnavailable(message, reason))) {
            tasks[waiter.ref.file.torrentId]?.scheduler?.remove(waiter)
        }
    }

    private fun pieceSize(task: Task, index: Int): Int =
        minOf(task.pieceLength.toLong(), task.totalEngineBytes - index.toLong() * task.pieceLength)
            .also { require(it > 0) }.toInt()

    private suspend fun receive(event: NativeEvent) {
        if (event is NativeEvent.ListenPortBusy) {
            val current = binding?.takeIf { it.allowed } ?: return
            if (listenPort == 0 || event.port != listenPort) return
            if (++listenPortRetries >= 8) {
                listenPort = 0
                DiagnosticLog.w("BtTorrent", "BT listener port occupied eight times; using a system-assigned port for this session")
            } else {
                val previous = listenPort
                listenPort = chooseListenPort()
                DiagnosticLog.i("BtTorrent", "BT port $previous occupied; retrying on $listenPort")
            }
            native.configure(true, current.upload, current.download, listenPort)
            reannounceActiveTasks()
            return
        }
        if (event is NativeEvent.Removed) {
            val task = tasks.values.firstOrNull { it.generation == event.generation } ?: return
            task.removalConfirmed = true
            for ((key, slot) in pool.slots.toMap()) {
                if (key.generation == task.generation && slot.consumers.isEmpty()) pool.release(key, slot)
            }
            advanceCleanup(task.record.torrentId)
            return
        }
        if (event is NativeEvent.Signal && event.type == AlertType.PIECE_FINISHED) native.acknowledgeFinishedPiece(event.handleId)
        val task = tasks.values.firstOrNull { it.nativeId == event.handleId } ?: return
        when (event) {
            is NativeEvent.Read -> {
                val key = PieceKey(task.record.torrentId, task.generation, event.piece)
                val slot = pool.slots[key] ?: return
                slot.actualSize = event.size
                if (event.size == 0) {
                    slot.consumers.forEach { abortWaiter(it, "Verified Piece read failed") }
                } else {
                    slot.consumers.forEach { deliver(it, slot, event.size) }
                }
                pool.retainIdle(key, slot)
                pumpReads()
            }
            is NativeEvent.Resume -> {
                task.resumePending = false
                try {
                    if (event.bytes != null && !task.deleteRequested && !task.removalPosted) {
                        resumeStore.write(task.identity, task.dirs.meta, event.bytes, task.peerSampleMs)
                        task.snapshotSavedBytes = task.snapshotPendingBytes
                        DiagnosticLog.i("BtTorrent", "Resume saved verifiedBytes=${task.snapshotPendingBytes}")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    DiagnosticLog.w("BtTorrent", "Resume write failed · ${DiagnosticLog.errorSummary(failure)}")
                } finally {
                    task.queuedSnapshot?.let { requestSnapshot(task, flush = it == SnapshotMode.FLUSH) }
                }
            }
            is NativeEvent.Conflict -> resolveNativeConflict(task, event)
            is NativeEvent.Removed -> Unit
            is NativeEvent.ListenPortBusy -> Unit
            is NativeEvent.Signal -> when (event.type) {
                AlertType.TRACKER_REPLY -> task.trackerSuccesses++
                AlertType.TRACKER_ERROR -> task.trackerFailures++
                AlertType.PIECE_FINISHED -> {
                    task.cachedRangesDirty = true
                    pumpReads()
                    if (SystemClock.elapsedRealtime() - task.lastProgressRefreshMs >= 250L ||
                        errors[task.record.torrentId]?.code == "NATIVE_TORRENT"
                    ) {
                        refreshFileProgress(task, exact = false)
                        publishImageCover(task)
                    }
                    applyTask(task)
                    if (clearNativeErrorIfRecovered(task, refreshStatus = true)) publishCards()
                }
                AlertType.TORRENT_FINISHED -> {
                    task.cachedRangesDirty = true
                    if (task.deleteRequested || task.removalPosted || !task.handle.isValid) return
                    task.status = task.handle.status(NativeTorrentSession.STATUS_FLAGS)
                    refreshFileProgress(task, trackCompletions = false)
                    clearNativeErrorIfRecovered(task)
                    requestSnapshot(task, flush = true)
                    publishImageCover(task)
                    applyTask(task)
                    publishCards()
                }
                AlertType.TORRENT_CHECKED, AlertType.HASH_FAILED -> {
                    task.cachedRangesDirty = true
                    task.prefixScan.clear()
                    invalidateMediaIndexCache(task.record.torrentId)
                    task.scheduler?.invalidatePlaybackGaps()
                }
                AlertType.FILE_PRIO -> if (!task.removalPosted && !task.deleteRequested) applyWindow(task, true)
                AlertType.METADATA_RECEIVED -> obtainMetadata(task)
                AlertType.TORRENT_ERROR, AlertType.FILE_ERROR -> {
                    // One failed read may signal both errors once per block. Throttle logging only.
                    if (task.errorLog.allow(event.type.name, event.detail, event.filename, SystemClock.elapsedRealtime())) {
                        val file = event.filename?.let { name ->
                            val index = task.files.indexOfFirst {
                                name == it.layout.relativePath || name.endsWith("/${it.layout.relativePath}")
                            }
                            " fileIndex=$index"
                        }.orEmpty()
                        DiagnosticLog.w("BtTorrent", "Engine signalled ${event.type}: ${event.detail ?: "no native detail"}$file")
                    }
                    val id = task.record.torrentId
                    val fileError = event.type == AlertType.FILE_ERROR
                    task.fileRecovery.signal(fileError, event.errorValue, SystemClock.elapsedRealtime())
                    // A following TORRENT_ERROR often repeats the same file failure.
                    if (fileError || errors[id]?.code != "NATIVE_TORRENT") {
                        val message = when {
                            !fileError -> "种子任务发生错误"
                            event.errorValue == 28 -> "存储空间不足，请清理空间后继续下载"
                            event.errorValue == 13 -> "无法访问下载文件，请检查存储权限"
                            else -> "读写文件失败，请检查存储后暂停再继续下载"
                        }
                        errors[id] = EngineError("NATIVE_TORRENT", message)
                    }
                    publishCards()
                }
                else -> Unit
            }
        }
    }

    private fun retryPlaybackFileError(task: Task) {
        val recovery = task.fileRecovery
        val now = SystemClock.elapsedRealtime()
        if (!recovery.due(now)) return
        val id = task.record.torrentId
        val status = task.status ?: return
        val allowed = task.running && task.record.userRunIntent == UserRunIntent.RUN &&
            task.record.retention == RetentionIntent.PINNED && task.selected.isNotEmpty() && !task.downloadFinished() &&
            errors[id]?.code == "NATIVE_TORRENT" && blockReason(id) == null &&
            Files.isDirectory(task.dirs.payload.toPath(), NOFOLLOW_LINKS)
        val sessions = refs.values.filter { it.playback && it.ref.generation == task.generation && it.ref.lifetime.isActive }
        val playback = when {
            sessions.isEmpty() -> RecoveryPlayback.ABSENT
            sessions.any { !it.playbackPaused } -> RecoveryPlayback.ACTIVE
            else -> RecoveryPlayback.PAUSED
        }
        val error = status.errorCode().value
        val nativePaused = status.flags().and_(TorrentFlags.PAUSED).non_zero()
        if (!recovery.take(now, allowed, nativePaused, error, playback)) return
        DiagnosticLog.i("BtTorrent", "Retry playback file access handle=${task.nativeId} attempt=${recovery.attempts}")
        if (error != 0) task.handle.swig().clear_error()
        // The native handle can pause itself while the coordinator still considers it running.
        // Reapply the active deadlines, then let normal policy decide whether to resume.
        task.running = false
        applyWindow(task, true)
    }

    private fun clearNativeErrorIfRecovered(task: Task, refreshStatus: Boolean = false): Boolean {
        val id = task.record.torrentId
        if (errors[id]?.code != "NATIVE_TORRENT" || task.deleteRequested || !task.handle.isValid) return false
        if (refreshStatus) task.status = task.handle.status(NativeTorrentSession.STATUS_FLAGS)
        val status = task.status ?: return false
        if (status.errorCode().isError || (!task.downloadFinished() &&
                (status.downloadPayloadRate() <= 0 || status.flags().and_(TorrentFlags.PAUSED).non_zero()))
        ) return false
        task.fileRecovery.cancel()
        errors.remove(id)
        return true
    }

    private suspend fun resolveNativeConflict(task: Task, event: NativeEvent.Conflict) {
        if (task.removalPosted) return
        val other = tasks.values.firstOrNull { it.nativeId == event.otherId }
        if (other?.removalPosted == true) return
        try {
            check(other != null && !task.deleteRequested && !other.deleteRequested)
            check(task.files.isEmpty() && other.files.isEmpty())
            var bytes = requireNotNull(event.bytes)
            val params = loadTorrent(bytes)
            val info = requireNotNull(params.torrentInfo)
            val aliases = info.infoHashes().aliases()
            require(aliases.containsAll(task.aliases + other.aliases))
            layout(info)
            if (info.isPrivate) {
                restrictPrivate(task)
                params.trackers = (task.privateMagnetTrackers.orEmpty() + other.privateMagnetTrackers.orEmpty()).distinct()
                params.trackerTiers = params.trackers.indices.toList()
                bytes = Vectors.byte_vector2bytes(libtorrent.write_torrent_file_buf_ex(params.swig()))
            }
            replacePendingMetadata(task, bytes, fromCache = false, expectedPeer = other)
        } catch (_: Exception) {
            failParse(task, "HYBRID_CONFLICT", "发现混合种子身份冲突，已保留任务供核对")
            other?.let { failParse(it, "HYBRID_CONFLICT", "发现混合种子身份冲突，已保留任务供核对") }
        }
    }

    private suspend fun obtainMetadata(task: Task) {
        if (task.files.isNotEmpty() || task.deleteRequested || task.removalPosted) return
        try {
            val info = requireNotNull(task.handle.torrentFile())
            val privateTrackers = if (info.isPrivate) task.privateMagnetTrackers else null
            if (privateTrackers != null) restrictPrivate(task)
            val params = AddTorrentParams(task.handle.swig().get_resume_data(TorrentHandle.SAVE_INFO_DICT))
            if (privateTrackers != null) {
                params.trackers = privateTrackers
                params.trackerTiers = privateTrackers.indices.toList()
            }
            val bytes = Vectors.byte_vector2bytes(libtorrent.write_torrent_file_buf_ex(params.swig()))
            if (privateTrackers != null) {
                // Late replies to public announces belong to the retiring handle.
                replacePendingMetadata(task, bytes, fromCache = false)
            } else {
                commitMetadata(task, info, bytes)
            }
        } catch (_: Exception) {
            failParse(task, "INVALID_METADATA", "无法验证或保存种子元数据")
        }
    }

    private fun snapshotLimit(handleId: Long): BandwidthCoordinator.TemporaryLimit? {
        val task = tasks.values.firstOrNull { it.nativeId == handleId } ?: return null
        return bandwidthCoordinator.activeOverride(task.record.torrentId)
    }

    private fun requestSnapshot(task: Task, coalesce: Boolean = true, flush: Boolean = false) {
        if (task.files.isEmpty() || task.deleteRequested || task.removalPosted || !task.handle.isValid) return
        val eligible = task.record.isPrivate == false && task.record.userRunIntent == UserRunIntent.RUN &&
            task.record.torrentId !in stopped && task.selected.isNotEmpty() && !task.downloadFinished()
        // A queued pause must invalidate the cache even if RUN arrives before the native callback.
        if (!eligible) task.resumePeers = null
        if (task.fileProgress.none { it > 0L }) return
        if (task.resumePending) {
            if (coalesce && (flush || task.queuedSnapshot == null)) {
                task.queuedSnapshot = if (flush) SnapshotMode.FLUSH else SnapshotMode.REGULAR
            }
        } else {
            task.queuedSnapshot = null
            val observed = if (eligible && task.running) {
                runCatching { task.handle.sampleResumePeers() }.getOrDefault(emptyList())
            } else null
            task.resumePeers = nextPeerSample(task.resumePeers, observed, time())
            val peers = task.resumePeers?.peers.orEmpty()
            task.peerSampleMs = task.resumePeers?.sampledAtMs ?: 0L
            val flushParts = needsPartFileFlush(task.files, task.fileSelection?.storage.orEmpty())
            native.saveResumeData(task.handle, resumeStore.maxPayloadBytes(task.identity), flush || flushParts, peers)
            task.resumePending = true
            task.snapshotPendingBytes = task.fileProgress.sum()
            task.lastSnapshotRequestMs = SystemClock.elapsedRealtime()
        }
    }

    private fun saveDht() {
        try {
            dhtSnapshots.trySend(native.dhtSnapshot())
        } catch (error: Exception) {
            DiagnosticLog.w("BtTorrent", "DHT snapshot read failed · ${DiagnosticLog.errorSummary(error)}")
        }
    }

    private suspend fun requestCleanup(id: String, forget: Boolean): CompletableDeferred<Unit> {
        cleanup[id]?.let {
            if (forget && !it.forget) {
                check(repo.markDeleting(it.identity, time(), forget = true))
                it.forget = true
            }
            return it.finished
        }
        val record = repo.find(id) ?: return CompletableDeferred(Unit)
        val forgetTask = forget || record.forgetRequested
        if (record.lifecycle != TorrentLifecycle.DELETED || forgetTask) {
            check(repo.markDeleting(record.storageIdentity(), time(), forget = forgetTask))
        }
        refreshRecord(id)
        val request = Cleanup(record.storageIdentity(), record.lifecycle == TorrentLifecycle.DELETED, forgetTask)
        cleanup[id] = request
        tasks[id]?.let {
            it.deleteRequested = true
            it.cacheJob?.cancel()
            failParse(it, "TASK_REMOVED", "任务正在清理")
            // Invoke the owner before draining. Active HTTP responses and preview jobs close their own refs.
            for (reference in refs.values.filter { ref -> ref.ref.file.torrentId == id }) {
                reference.ref.lifetime.cancel()
                runCatching { reference.revoke() }
            }
            pending.filter { waiter -> waiter.ref.file.torrentId == id }.forEach { waiter ->
                abortWaiter(waiter, "Torrent is closing", PieceFailure.CANCELLED)
            }
            applyTask(it)
        }
        advanceCleanup(id)
        refreshCachedRanges(id)
        publishCards()
        return request.finished
    }

    private suspend fun advanceCleanup(id: String) {
        val request = cleanup[id] ?: return
        if (refs.values.any { it.ref.file.torrentId == id } || pending.any { it.ref.file.torrentId == id }) return
        val task = tasks[id]
        try {
            if (task != null) {
                if (!task.removalPosted) {
                    native.remove(task.handle)
                    task.removalPosted = true
                    return
                }
                if (!task.nativeClosed()) return
                for ((key, slot) in pool.slots.toMap()) {
                    if (key.torrentId == id && key.generation == task.generation) pool.release(key, slot)
                }
                bandwidthCoordinator.onTaskRemoved(id)
                invalidateMediaIndexCache(id)
                tasks.remove(id)
                applyBandwidthCoordination()
            }
            if (request.forget || !request.alreadyDeleted) archiveHistoryBeforeCleanup(request.identity)
            if (!request.forget) {
                val preview = PreviewFrameCache.torrentDirectory(storage, storedAliases(id))
                if (preview != null) deleteTree(preview)
                deleteTree(requireNotNull(storage.previewDirectory(TorrentFileRef(id, 0)).parentFile))
            }
            val identity = if (request.alreadyDeleted) request.identity else {
                val cover = repo.find(id)?.coverPath
                val removedCover = cover?.takeIf { storage.isPayloadPath(request.identity, File(it)) }
                storage.deletePayload(request.identity)
                requireNotNull(repo.markDeletedKeepIdentity(request.identity, time(), removedCover))
            }
            repairMarker(identity)
            if (request.forget) {
                storage.btSubtitleWrites.withLock {
                    if (storage.readMarker(identity.volumeId, id) != null) {
                        val dirs = storage.prepareTorrent(identity)
                        deleteTree(dirs.root)
                    }
                }
                check(repo.forget(identity))
                errors.remove(id)
                storageBlocks.remove(id)
                stopped.remove(id)
            }
            refreshRecord(id)
            cleanup.remove(id)
            request.finished.complete(Unit)
            publishCards()
        } catch (error: Exception) {
            cleanup.remove(id)
            errors[id] = EngineError("CLEANUP_FAILED", "清理未完成，可在存储卷可用后重试")
            request.finished.completeExceptionally(error)
        }
    }

    private suspend fun archiveHistoryBeforeCleanup(identity: TorrentStorageIdentity) {
        val id = identity.torrentId
        val history = repo.historyForTorrent(id)
        if (history.isEmpty()) return
        val magnet = storedAliases(id).takeIf { it.isNotEmpty() }?.let(HashNormalizer::shortMagnet)
        val archived = mutableMapOf<String, String?>()
        for (entry in history) {
            val source = entry.coverPath?.let(::File) ?: continue
            if (!storage.isPayloadPath(identity, source)) continue
            val dir = storage.coverDirectory(PlaybackMediaKey.Bt(id, requireNotNull(entry.fileIndex)))
            archived[entry.mediaKey] = withContext(Dispatchers.IO) {
                if (!source.isFile) return@withContext null
                Files.createDirectories(dir.toPath())
                val suffix = source.extension.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "img"
                val destination = File(dir, "history-cover.$suffix").toPath()
                val temp = Files.createTempFile(dir.toPath(), ".history-cover-", ".tmp")
                try {
                    Files.copy(source.toPath(), temp, REPLACE_EXISTING)
                    Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                    destination.toString()
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
        }
        repo.archiveTorrentHistory(id, magnet, archived)
    }

    override suspend fun readdFromHistory(mediaKey: String): HistoryTorrentPlayback {
        val entry = repo.findHistory(mediaKey) ?: throw IOException("找不到观看历史")
        val id = requireNotNull(entry.torrentId)
        val index = requireNotNull(entry.fileIndex)
        // V7-34 A3 (low): a private torrent cannot be rebuilt from its info hash alone.
        if (repo.find(id)?.isPrivate == true) throw IOException("私有种子需重新导入 .torrent")
        val magnet = entry.torrentMagnet ?: storedAliases(id).takeIf { it.isNotEmpty() }
            ?.let(HashNormalizer::shortMagnet) ?: throw IOException("观看历史没有可恢复的种子哈希")
        val result = parse(TorrentInput.Magnet(Uri.parse(magnet))).first { it !is TorrentParseState.Resolving }
        val ready = result as? TorrentParseState.Ready
            ?: throw IOException((result as TorrentParseState.Failed).error.message ?: "无法恢复历史种子")
        if (ready.files.none { it.fileIndex == index && !it.isPadding }) throw IOException("种子中找不到历史视频")
        // V7-34 A3: re-key this torrent's history under the new id in one transaction. A second click finds nothing left to move.
        repo.moveHistoryToTorrent(id, ready.torrentId)
        return HistoryTorrentPlayback(TorrentFileRef(ready.torrentId, index), entry.positionMs)
    }

    private suspend fun deleteTree(root: File) = withContext(Dispatchers.IO) {
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) return@withContext
        Files.walk(root.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }

    private suspend fun tick() {
        if (!initialized) return
        val now = time()
        for (task in tasks.values.toList()) {
            if (task.replacement != null && !task.deleteRequested) finishReplacement(task)
            if (task.deleteRequested || task.removalPosted) continue
            if (task.deferredMetadata != null) {
                val bytes = requireNotNull(task.deferredMetadata)
                task.deferredMetadata = null
                try {
                    commitMetadata(task, loadTorrent(bytes).torrentInfo, bytes, task.fromCache)
                } catch (_: Exception) {
                    failParse(task, "HYBRID_CONFLICT", "无法安全归并种子身份")
                }
            }
        }
        cleanup.keys.toList().forEach { advanceCleanup(it) }
        pumpReads()
        val nowNs = System.nanoTime()
        for (task in tasks.values) {
            if (task.scheduler?.focusGraceExpired(nowNs) == true) applyTask(task)
        }
        cachedRangeWatches.keys.map { it.torrentId }.distinct().forEach { id ->
            if (tasks[id]?.cachedRangesDirty == true) refreshCachedRanges(id)
        }
        if (now - lastMaintenance < 1_000) return
        lastMaintenance = now
        pool.trimIdle()
        applyPolicy()
        for (task in tasks.values.toList()) {
            if (task.deleteRequested || task.removalPosted || !task.handle.isValid) continue
            task.status = task.handle.status(NativeTorrentSession.STATUS_FLAGS)
            task.zeroSpeedSinceNs = if ((task.status?.downloadPayloadRate() ?: 0) > 0) null
                else task.zeroSpeedSinceNs ?: nowNs
            if (task.files.isEmpty() && task.wantsMetadata() && task.parse.state.value is TorrentParseState.Resolving) {
                if (task.status?.hasMetadata() == true && task.deferredMetadata == null) obtainMetadata(task)
                if (task.parse.state.value is TorrentParseState.Resolving) updateParse(task)
            }
            if (task.files.isNotEmpty() && (task.running || task.selected.isNotEmpty() || task.images.isNotEmpty())) {
                refreshFileProgress(task)
                publishImageCover(task)
            }
            clearNativeErrorIfRecovered(task)
            retryPlaybackFileError(task)
            if (task.running && !task.resumePending &&
                SystemClock.elapsedRealtime() - task.lastSnapshotRequestMs >= SNAPSHOT_INTERVAL_MS &&
                task.fileProgress.sum() > task.snapshotSavedBytes
            ) requestSnapshot(task)
            applyTask(task)
            announceRestoredDownload(task)
            sampleRestoredPeers(task)
            sampleTargetDiagnostics(task, nowNs)
        }
        applyBandwidthCoordination()
        if (now - lastSnapshot >= 60_000) {
            lastSnapshot = now
            if (binding?.allowed == true) saveDht()
        }
        val measurable = tasks.values.filter { it.pieceCount > 0 && !it.deleteRequested && !it.removalPosted &&
            it.handle.isValid && (it.running || it.pieceWaits.isNotEmpty()) }
        downloadLog.next(measurable, nowNs)?.let { task ->
            val status = task.status
            val snapshot = downloadDiagnostics(task, nowNs)
            val selected = snapshot.requested.take(16).joinToString(",").ifEmpty { "-" }
            val targets = snapshot.targetPieces.take(4).joinToString(",") {
                "${it.role.name.take(1)}:${it.piece}:a${it.availablePeers ?: -1}"
            }.ifEmpty { "-" }
            DiagnosticLog.i("BtTorrent", "Download handle=${task.nativeId} downBps=${status?.downloadPayloadRate() ?: 0} " +
                "upBps=${status?.uploadPayloadRate() ?: 0} peer=${status?.numPeers() ?: 0} seed=${status?.numSeeds() ?: 0} " +
                "verifiedBytes=${snapshot.verifiedBytes} totalBytes=${snapshot.totalBytes} " +
                "pieces=${snapshot.verifiedPieces}/${snapshot.totalPieces} " +
                "targetNewBps=${snapshot.newlyVerifiedTargetBytesPerSec} " +
                "playableDeltaMs=${snapshot.playableDeltaMsPerSec ?: 0} " +
                "throttleBps=${snapshot.backgroundThrottleLimitBps ?: 0} " +
                "targets=$targets requested=$selected ranges=${snapshot.requested.size}")
        }
        publishDiagnostics(nowNs)
        publishCards()
    }

    /** The same partial piece sample feeds both the diagnostic report and pending probe reads. */
    private fun sampleTargetDiagnostics(task: Task, nowNs: Long) {
        val scheduler = task.scheduler ?: return
        val prevSampleNs = task.lastTargetSampleNs
        val elapsedMs = if (prevSampleNs == 0L) 1_000L else ((nowNs - prevSampleNs) / 1_000_000L).coerceAtLeast(250L)
        task.lastTargetSampleNs = nowNs
        // Drain even if the last target just finished and the current window is empty.
        task.newlyVerifiedTargetBytesPerSec = scheduler.sampleVerifiedTargetBytesPerSec(elapsedMs) {
            pieceSize(task, it)
        }

        val targets = scheduler.targetPieceSnapshots()
        if (targets.isEmpty() || task.pieceCount <= 0) {
            for (waiter in task.pieceWaits.keys) waiter.probeTail?.sample(null, null, nowNs)
            task.lastTargetPieces = emptyList()
            task.previousPlayableMs = null
            task.playableDeltaMsPerSec = null
            return
        }
        val targetSet = targets.mapTo(hashSetOf()) { it.first }
        val verifiedNow = targetSet.filterTo(hashSetOf()) { it in 0 until task.pieceCount && task.handle.havePiece(it) }

        // Track playable seconds delta per second from active playback ref on this task.
        val activePlayableMs = refs.values.firstOrNull {
            it.playback && it.ref.file.torrentId == task.record.torrentId && it.ref.lifetime.isActive
        }?.continuousPlayableMs
        task.playableDeltaMsPerSec = if (activePlayableMs != null && task.previousPlayableMs != null) {
            ((activePlayableMs - task.previousPlayableMs!!) * 1_000L / elapsedMs)
        } else null
        task.previousPlayableMs = activePlayableMs

        // Sample libtorrent partial piece download queue scoped strictly to current target pieces (at most 1/sec).
        val waiting = task.pieceWaits.entries.firstOrNull { (reader, _) ->
            scheduler.canRetryPlayback(reader)
        }
        val blocked = waiting?.value?.report?.piece
        var requestedBlocks = 0
        val blockCounts = mutableMapOf<Int, Pair<Int, Int>>()
        val queue = org.libtorrent4j.swig.partial_piece_info_vector()
        try {
            task.handle.swig().get_download_queue(queue)
            for (piece in queue) {
                val index = piece.piece_index
                if (index in targetSet) {
                    blockCounts[index] = (piece.finished + piece.writing) to piece.blocks_in_piece
                    if (index == blocked) requestedBlocks = piece.requested
                }
            }
        } finally {
            queue.delete()
        }

        // Piece availability from libtorrent4j binding; null if unavailable (NEVER substitute numPeers/numSeeds).
        val availability: IntArray? = runCatching { task.handle.pieceAvailability() }.getOrNull()
            ?.takeIf { it.size >= task.pieceCount }
        // Sample the actual blocked probe before the diagnostic display limit is applied.
        for ((waiter, wait) in task.pieceWaits) {
            val piece = wait.report.piece
            waiter.probeTail?.sample(blockCounts[piece], availability?.getOrNull(piece), nowNs)
        }
        val waitByPiece = task.pieceWaits.values.associate { it.report.piece to it.at(nowNs).waitedMs }
        val priorityVal = Priority.TOP_PRIORITY.swig().toInt()
        task.lastTargetPieces = targets.take(24).map { (piece, role, deadline) ->
            val blocks = blockCounts[piece]
            val avail = availability?.getOrNull(piece)?.takeIf { it >= 0 }
            TargetPieceDiagnostics(
                piece = piece,
                role = role,
                priority = priorityVal,
                deadlineMs = deadline,
                waitedMs = waitByPiece[piece] ?: 0L,
                receivedBlocks = blocks?.first ?: 0,
                totalBlocks = blocks?.second ?: 0,
                verified = piece in verifiedNow,
                availablePeers = avail,
            )
        }

        // Only a live player waiting on one piece can restart its deadlines. Never do this for a
        // preview, an index probe, a stale seek or while a second piece is blocking another reader.
        if (waiting == null || blocked == null || !task.running || task.status?.errorCode()?.isError != false) return
        val reader = waiting.key
        val owner = refs[reader.ref.probeBudgetId] ?: return
        if (!owner.playback || owner.playbackPaused || !owner.ref.lifetime.isActive ||
            task.record.torrentId in errors
        ) return
        val (received, total) = blockCounts[blocked] ?: return
        val sources = availability?.getOrNull(blocked)
        if (!task.playbackBlockRetry.shouldRetry(
                waiting.value.recordedNs, nowNs, received, total, requestedBlocks, sources,
            )
        ) return
        val handle = task.handle
        if (!handle.havePiece(blocked) &&
            scheduler.beginTailRecovery(reader, nowNs, stalledTail = task.playbackBlockRetry.retryTailOnly)
        ) {
            applyWindow(task, false)
            DiagnosticLog.i("BtTorrent", "Prioritized playback tail piece=$blocked received=$received/$total " +
                "requested=$requestedBlocks available=$sources waitedMs=${waitByPiece[blocked]} " +
                "timedBefore=${targets.count { it.third != null }}")
            return
        }
        val retried = scheduler.retryPlaybackBlocks(
            reader, handle::havePiece, handle::clearPieceDeadlines, handle::setPieceDeadline,
        )
        if (retried) {
            DiagnosticLog.i("BtTorrent", "Requeued playback piece=$blocked received=$received/$total " +
                "requested=$requestedBlocks available=$sources waitedMs=${waitByPiece[blocked]}")
        }
    }

    private fun downloadDiagnostics(task: Task, nowNs: Long): DownloadDiagnostics {
        val plannedWait = refs.values.firstNotNullOfOrNull {
            it.previewPlanWait?.takeIf { _ -> it.ref.file.torrentId == task.record.torrentId }
        }
        val activeWait = task.pieceWaits.values.lastOrNull() ?: plannedWait
        return DownloadDiagnostics(
            verifiedBytes = task.fileProgress.sum(),
            totalBytes = task.totalEngineBytes,
            verifiedPieces = task.status?.numPieces() ?: 0,
            totalPieces = task.pieceCount,
            requested = task.scheduler?.requestedRanges().orEmpty(),
            recentWait = activeWait?.at(nowNs) ?: task.lastPieceWait,
            waitingFiles = task.pieceWaits.keys.mapTo(mutableSetOf()) { it.ref.file.fileIndex },
            zeroSpeedMs = task.zeroSpeedSinceNs?.let { (nowNs - it) / 1_000_000 } ?: 0,
            targetPieces = task.lastTargetPieces,
            newlyVerifiedTargetBytesPerSec = task.newlyVerifiedTargetBytesPerSec,
            playableDeltaMsPerSec = task.playableDeltaMsPerSec,
            counters = DownloadCounters(
                localWaits = task.localWaitCount,
                readFailures = task.readFailureCount,
                slotFullCount = task.slotFullCount,
                seekCancellations = task.seekCancellationCount,
            ),
            backgroundThrottleActive = task.backgroundThrottleActive,
            backgroundThrottleLimitBps = task.backgroundThrottleLimitBps,
        )
    }

    private fun publishDiagnostics(nowNs: Long) {
        if (!started || mutableDiagnostics.subscriptionCount.value == 0) return
        val waiting = pending.filterNot { it.result.isCompleted }.groupingBy { it.key.torrentId }.eachCount()
        val live = tasks.values.filter { !it.deleteRequested && !it.removalPosted && it.handle.isValid }.map { task ->
            val id = task.record.torrentId
            val status = task.status
            val networkBlock = blockReason(id)
            val focus = task.scheduler?.let { scheduler ->
                scheduler.focusUses.mapTo(mutableSetOf()) { use ->
                    when (use) {
                        PieceUse.PLAYBACK -> TorrentFocusReason.PLAYBACK
                        PieceUse.PROBE -> TorrentFocusReason.PROBE
                        PieceUse.PREVIEW -> TorrentFocusReason.PREVIEW
                        PieceUse.VERIFIED_ONLY -> null
                    }
                }.filterNotNullTo(mutableSetOf()).apply {
                    if (scheduler.focused && isEmpty()) add(TorrentFocusReason.SETTLING)
                }
            }.orEmpty()
            val pauseReason = when {
                networkBlock != null -> TorrentPauseReason.NETWORK_POLICY
                status?.errorCode()?.isError == true -> TorrentPauseReason.NATIVE_ERROR
                task.running -> null
                task.record.userRunIntent == UserRunIntent.PAUSE -> TorrentPauseReason.USER_PAUSED
                task.downloadFinished() -> TorrentPauseReason.COMPLETE
                else -> TorrentPauseReason.NO_DEMAND
            }
            TorrentRuntimeDiagnostics(
                id,
                RuntimeTransferStats(
                    selectedBytes = task.takeIf { it.selected.isNotEmpty() }?.selectedBytes(),
                    verifiedSelectedBytes = task.takeIf { it.selected.isNotEmpty() }?.verifiedSelectedBytes(),
                    downloadBytesPerSecond = status?.downloadPayloadRate()?.toLong() ?: 0L,
                    uploadBytesPerSecond = status?.uploadPayloadRate()?.toLong() ?: 0L,
                    connectedPeers = status?.numPeers() ?: 0,
                ),
                connectedSeeds = status?.numSeeds() ?: 0,
                swarmPeers = status?.numIncomplete()?.takeIf { it >= 0 },
                swarmSeeds = status?.numComplete()?.takeIf { it >= 0 },
                hasIncoming = status?.hasIncoming() == true,
                trackerSuccesses = task.trackerSuccesses,
                trackerFailures = task.trackerFailures,
                focusReasons = focus,
                pauseReason = pauseReason,
                networkBlock = networkBlock,
                pendingPieceReads = waiting[id] ?: 0,
                webSeedCount = task.handle.urlSeeds().size,
                download = downloadDiagnostics(task, nowNs),
            )
        }
        mutableDiagnostics.value = TorrentEngineDiagnostics(
            native.incomingConnections(), native.dhtNodes(), native.boundListenPort(),
            systemAssignedListenPort = binding?.allowed == true && listenPort == 0,
            torrents = live,
        )
    }

    private fun updateParse(task: Task) {
        val elapsed = (System.nanoTime() - task.parseStartedNs) / 1_000_000
        if (elapsed >= 225_000) {
            val (code, hint) = when {
                blockReason(task.record.torrentId) != null ->
                    "METADATA_TIMEOUT_NETWORK" to "网络策略当前阻止联网"
                task.trackerSuccesses == 0 && task.trackerFailures > 0 ->
                    "METADATA_TIMEOUT_TRACKERS" to "已观察到 Tracker 请求失败，未取得元数据"
                (task.status?.listPeers() ?: 0) == 0 ->
                    "METADATA_TIMEOUT_NO_PEERS" to "暂未发现可用 Peer"
                else -> "METADATA_TIMEOUT" to "已发现 Peer，但等待元数据超时"
            }
            failParse(task, code, hint)
            return
        }
        if (elapsed >= 45_000) task.backgroundSearch = true
        val diagnostics = diagnostics(task, resolving = true)
        task.parse.state.value = TorrentParseState.Resolving(diagnostics)
        // Bare magnets opt in through settings. The cache client must still reject private metadata.
        if (canUsePublicCache(task) && diagnostics.elapsedMs >= 4_000 && !task.cacheAttempted
        ) {
            task.cacheAttempted = true
            val activeNetwork = binding?.activeNetwork
            val aliases = task.aliases
            task.cacheJob = scope.launch {
                val bytes = cache.fetch(TorrentPrivacy.PUBLIC, aliases, activeNetwork, network.activeSourceVpn())
                    ?: return@launch
                post {
                    if (tasks[task.record.torrentId] !== task || task.deleteRequested || task.removalPosted ||
                        task.files.isNotEmpty() || task.parse.state.value !is TorrentParseState.Resolving ||
                        !task.wantsMetadata() || !canUsePublicCache(task) || binding?.activeNetwork != activeNetwork
                    ) return@post
                    val info = loadTorrent(bytes).torrentInfo
                    if (!info.isPrivate && info.infoHashes().aliases().containsAll(task.aliases)) {
                        replacePendingMetadata(task, bytes, fromCache = true)
                    }
                }
            }
        }
    }

    private fun canUsePublicCache(task: Task) =
        settings?.enablePublicTorrentCacheFallback == true && task.record.isPrivate != true &&
            (task.record.isPrivate == false || task.privateMagnetTrackers.isNullOrEmpty()) &&
            blockReason(task.record.torrentId) == null

    private fun failParse(task: Task, code: String, hint: String) {
        if (task.parse.state.value !is TorrentParseState.Resolving) return
        task.backgroundSearch = false
        task.deferredMetadata = null
        task.cacheJob?.cancel()
        task.parse.state.value = TorrentParseState.Failed(EngineError(code, hint), diagnostics(task).copy(hint = hint))
    }

    private fun diagnostics(task: Task?, resolving: Boolean = false) = ParseDiagnostics(
        task?.parseStartedNs?.let { (System.nanoTime() - it) / 1_000_000 } ?: 0,
        if (started) native.dhtNodes() else null, task?.trackerSuccesses ?: 0, task?.trackerFailures ?: 0,
        task?.status?.listPeers() ?: 0, task?.fromCache ?: false,
        connectedPeers = task?.status?.numPeers() ?: 0,
        torrentId = task?.record?.torrentId,
        stillSearching = resolving && task?.backgroundSearch == true,
        canStop = resolving && task != null,
    )

    private fun publishCards() {
        for (task in tasks.values) if (task.selected.isNotEmpty()) cardState.rememberSelection(task.record.torrentId)
        val nextCards = records.map { record ->
            val task = tasks[record.torrentId]
            val current = task?.record ?: record
            val status = task?.status
            TorrentCardUiModel(
                current.torrentId, current.title, current.code, current.coverPath,
                if (task?.deleteRequested == true) TorrentLifecycle.DELETING else current.lifecycle,
                current.retention, current.userRunIntent,
                task?.takeIf { it.selected.isNotEmpty() }?.selectedBytes(),
                task?.takeIf { it.selected.isNotEmpty() }?.verifiedSelectedBytes(),
                downloadedSelectedBytes = task?.takeIf { it.selected.isNotEmpty() }?.downloadedSelectedBytes(),
                downloadBytesPerSecond = status?.downloadPayloadRate()?.toLong() ?: 0L,
                runBlock = blockReason(current.torrentId),
                error = errors[current.torrentId] ?: current.errorCode?.let { EngineError(it, current.errorMessage) },
                downloadingForPlaybackWhilePaused = current.userRunIntent == UserRunIntent.PAUSE &&
                    task?.scheduler?.hasPlaybackSession == true && task.scheduler?.hasMissingDemand == true &&
                    blockReason(current.torrentId) == null,
                inDownloadList = cardState.hasSelection(current.torrentId) ||
                    (current.lifecycle == TorrentLifecycle.DELETED && !current.forgetRequested),
            )
        }
        cardState.publish(nextCards)
        val requested = tasks.values.filter {
            !it.deleteRequested && !it.removalPosted && it.record.retention == RetentionIntent.PINNED &&
                it.record.userRunIntent == UserRunIntent.RUN && !it.downloadFinished() &&
                (it.selected.isNotEmpty() || it.resumeAfterMetadata && cardState.hasSelection(it.record.torrentId) &&
                    it.parse.state.value is TorrentParseState.Resolving)
        }
        val downloading = requested.filter { blockReason(it.record.torrentId) == null }
        val total = downloading.sumOf { it.selectedBytes() }
        val progress = if (total > 0) {
            (100.0 * downloading.sumOf { it.downloadedSelectedBytes() } / total).toInt().coerceIn(0, 100)
        } else null
        val rate = downloading.sumOf { it.status?.downloadPayloadRate()?.toLong() ?: 0L }
        val waitingForWifi = requested.count { blockReason(it.record.torrentId) == RunBlockReason.WIFI_REQUIRED }
        mutableDownload.value = DownloadActivity(downloading.size, rate, progress, requested.size - downloading.size, waitingForWifi)
    }

    private fun rememberRecord(record: TorrentEntity) {
        records = (records.filterNot { it.torrentId == record.torrentId } + record)
            .sortedWith(compareByDescending<TorrentEntity> { it.lastAccessAt }.thenBy { it.torrentId })
        tasks[record.torrentId]?.record = record
    }

    private suspend fun refreshRecord(id: String): TorrentEntity? {
        val record = repo.find(id)
        if (record == null) records = records.filterNot { it.torrentId == id }
        else rememberRecord(record)
        return record
    }

    private fun post(action: suspend () -> Unit) { mailbox.trySend(action).getOrThrow() }

    private suspend fun <T> call(action: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        post {
            try {
                result.complete(action())
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }
        return result.await()
    }

    private data class ParseRequest(
        val aliases: List<TorrentHashAlias>,
        val explicitTrackers: List<String>,
        val bytes: ByteArray?,
        val webSeeds: List<String> = emptyList(),
        val peerHints: List<MagnetPeer> = emptyList(),
    )
    private class ParseWatch {
        val state = MutableStateFlow<TorrentParseState>(
            TorrentParseState.Resolving(ParseDiagnostics(0, null, 0, 0, 0)),
        )
        @Volatile var verified = emptyList<TorrentHashAlias>()
    }
    private data class NetworkBinding(
        val allowed: Boolean, val upload: Int, val download: Int, val activeNetwork: Network?,
    )
    private data class MetadataReplacement(val bytes: ByteArray, val fromCache: Boolean)
    private data class MediaIndexCacheKey(
        val torrentId: String,
        val fileIndex: Int,
        val storageGeneration: Long,
        val fileSize: Long,
        val indexVersion: Int,
    )
    private data class Reference(
        val ref: TorrentReadRef,
        val preview: Boolean,
        val revoke: () -> Unit,
        val playback: Boolean,
        var seek: Long = 0,
        var seekTrace: PlaybackSeekTrace? = null,
        var startupPieces: List<IntRange> = emptyList(),
        var primingPreview: Boolean = false,
        var indexProbePending: Boolean = false,
        var expandedStartupBytes: Long? = null,
        var previewPlanWait: TimedPieceWait? = null,
        val progress: PreviewProgress = PreviewProgress(),
        var nextProgressMs: Long = 0,
        var playbackPaused: Boolean = false,
        var continuousPlayableMs: Long? = null,
        var blockedOnMissingPiece: Boolean = false,
        var verifiedToEnd: Boolean = false,
    )
    private data class PlaybackSeekTrace(val generation: Long, val targetMs: Long, var remainingRanges: Int = 4)
    private data class TimedPieceWait(val report: PieceWaitReport, val recordedNs: Long) {
        fun at(nowNs: Long) = report.copy(waitedMs = report.waitedMs + (nowNs - recordedNs).coerceAtLeast(0) / 1_000_000)
    }

    private class CachedRangeWatch {
        val collectors = mutableSetOf<Long>()
        val state = MutableStateFlow<List<CachedRangeSegment>>(emptyList())
    }
    private class Cleanup(val identity: TorrentStorageIdentity, val alreadyDeleted: Boolean, var forget: Boolean) {
        val finished = CompletableDeferred<Unit>()
    }
    private class Task(
        var record: TorrentEntity, val handle: TorrentHandle, val generation: Long,
        val dirs: TorrentDirectories, var aliases: List<TorrentHashAlias>,
    ) {
        val identity get() = record.storageIdentity()
        val nativeId = handle.swig().id()
        var files = emptyList<NativeFile>()
        var restoredBoundaries = emptyMap<Int, RestoredBoundary>()
        var unavailableSubtitles = emptySet<Int>()
        var images = emptyList<TorrentFileLayout>()
        var coverJob: Job? = null
        var coverCacheChecked = false
        var coverAttemptPrefix = 0L
        var coverAttemptAtMs = 0L
        var coverFailures = 0
        var coverExceededPrefix = false
        var coverTailTried = false
        var coverExistsCheckedAtMs = 0L
        /** fileIndex -> first piece not yet confirmed by [verifiedPrefix]; cleared on HASH_FAILED / TORRENT_CHECKED. */
        val prefixScan = mutableMapOf<Int, Int>()
        var fileProgress = LongArray(0)
        var fileProgressExact = LongArray(0)
        var pieceLength = 0
        var pieceCount = 0
        var totalEngineBytes = 0L
        var selected = emptySet<Int>()
        var fileSelection: FilePrioritySelection? = null
        var priorityPlan: PiecePriorityPlan? = null
        var scheduler: PieceScheduler? = null
        var status: TorrentStatus? = null
        val fileRecovery = PlaybackFileRecovery()
        val errorLog = NativeErrorLog()
        var zeroSpeedSinceNs: Long? = null
        val pieceWaits = linkedMapOf<PieceWaiter, TimedPieceWait>()
        val playbackBlockRetry = PlaybackBlockRetry()
        var lastPieceWait: PieceWaitReport? = null
        var running = false
        val restoreAnnounce = RestoreAnnounce()
        var restorePeerProbe: ResumePeerProbe? = null
        var parse = ParseWatch()
        val watchers = mutableSetOf<Long>()
        var resumeAfterMetadata = false
        var backgroundSearch = false
        var parseStartedNs = System.nanoTime()
        var trackerSuccesses = 0
        var trackerFailures = 0
        var fromCache = false
        var cacheAttempted = false
        var cacheJob: Job? = null
        var privateMagnetTrackers: List<String>? = null
        val magnetWebSeeds = linkedSetOf<String>()
        val peerHints = linkedSetOf<MagnetPeer>()
        var resolvingPeerHints = false
        var deferredMetadata: ByteArray? = null
        var replacement: MetadataReplacement? = null
        var conflictPeer: Task? = null
        var resumePending = false
        var queuedSnapshot: SnapshotMode? = null
        var snapshotSavedBytes = 0L
        var snapshotPendingBytes = 0L
        var resumePeers: ResumePeerSample<TcpEndpoint>? = null
        var peerSampleMs = 0L // Bound to the in-flight native request, independent of later pauses.
        var lastSnapshotRequestMs = 0L
        var lastProgressRefreshMs = 0L
        var cachedRangesDirty = true
        var deleteRequested = false
        var removalPosted = false
        var removalConfirmed = false
        var lastTargetPieces: List<TargetPieceDiagnostics> = emptyList()
        var newlyVerifiedTargetBytesPerSec: Long = 0L
        var playableDeltaMsPerSec: Long? = null
        var previousPlayableMs: Long? = null
        var lastTargetSampleNs: Long = 0L
        var localWaitCount: Long = 0L
        var readFailureCount: Long = 0L
        var slotFullCount: Long = 0L
        var seekCancellationCount: Long = 0L
        var backgroundThrottleActive: Boolean = false
        var backgroundThrottleLimitBps: Int? = null

        // The 45-second diagnostic is not a lease. The app queue keeps a waiter until stop or timeout.
        fun wantsMetadata() = watchers.isNotEmpty() ||
            (resumeAfterMetadata && record.userRunIntent == UserRunIntent.RUN)

        fun verifiedBytes(file: TorrentFileLayout) = (fileProgress.getOrNull(file.fileIndex) ?: 0L)
            .coerceIn(0L, file.sizeBytes)

        fun selectedBytes() = selected.sumOf { files[it].layout.sizeBytes }

        fun verifiedSelectedBytes() = selected.sumOf { verifiedBytes(files[it].layout) }

        fun downloadedBytes(file: TorrentFileLayout): Long {
            val verified = verifiedBytes(file)
            if (verified == file.sizeBytes) return verified
            return (fileProgressExact.getOrNull(file.fileIndex) ?: verified).coerceIn(verified, file.sizeBytes - 1)
        }

        fun downloadedSelectedBytes() = selected.sumOf { downloadedBytes(files[it].layout) }

        // Focus can make native isFinished true before the selected files are verified.
        fun downloadFinished() = selected.isNotEmpty() && verifiedSelectedBytes() == selectedBytes()

        // The removed alert can precede disk cache shutdown.
        fun nativeClosed() = removalConfirmed && !handle.isValid
    }

    private class CachedMetadataUnavailable : IOException("已保存的种子元数据缺失或校验失败")
    private enum class SnapshotMode { REGULAR, FLUSH }

    private companion object {
        val privacyFlags = TorrentFlags.DISABLE_DHT.or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX)
        const val SNAPSHOT_INTERVAL_MS = 30_000L
        const val PARSE_ONLY_RETENTION_DAYS = 7L
        fun extension(file: TorrentFileLayout) = file.relativePath.substringAfterLast('.', "").lowercase()
        fun time() = System.currentTimeMillis()
        fun rate(kbps: Int?) = ((kbps ?: 0).toLong() * 1_000 / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
