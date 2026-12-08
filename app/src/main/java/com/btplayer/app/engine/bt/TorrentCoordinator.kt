package com.btplayer.app.engine.bt

import android.app.ActivityManager
import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.ParseDiagnostics
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.core.network.NetworkPolicyMonitor
import com.btplayer.app.core.network.PublicTrackerCatalog
import com.btplayer.app.core.network.TorrentPrivacy
import com.btplayer.app.core.storage.HashNormalizer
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
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.domain.TorrentCoordinatorApi
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.domain.TorrentInput
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.torrent.TorrentForegroundService
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.StorageMode
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.swig.file_storage
import org.libtorrent4j.swig.client_data_t
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.libtorrent

data class DownloadActivity(
    val activeTasks: Int = 0,
    val bytesPerSecond: Long = 0,
    val percent: Int? = null,
    val waitingTasks: Int = 0,
    val waitingForWifi: Int = 0,
)

internal const val PREVIEW_TIMEOUT_MS = 300_000L

internal data class CompletedPayload(val file: File, val ref: TorrentReadRef, val pieceLengthBytes: Long)
internal data class PreviewBufferState(
    val pieceLengthBytes: Long,
    val readyOffsets: Set<Long>,
    val headTailReady: Boolean,
    val waitingForPlan: Boolean,
    val budgetExhausted: Boolean,
    val downloadedBytes: Long,
    val bytesPerSecond: Long,
    val chargedBytes: Long,
)

/** Every handle and every native mutation belongs to this mailbox. */
class TorrentCoordinator internal constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val repo: TorrentRepository,
    settingsStore: AppSettingsStore,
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
    private val sequence = AtomicLong()
    private val pool = PiecePool()
    private val native by lazy { NativeTorrentSession(pool) { event -> post { receive(event) } } }
    private val tasks = mutableMapOf<String, Task>()
    private val refs = mutableMapOf<Long, Reference>()
    private val pending = mutableSetOf<PieceWaiter>()
    private val cleanup = mutableMapOf<String, Cleanup>()
    private val stopped = mutableSetOf<String>()
    private val errors = mutableMapOf<String, EngineError>()
    private val storageBlocks = mutableSetOf<String>()
    private val recentAccess = mutableMapOf<String, Long>()
    private val mutableCards = MutableStateFlow<List<TorrentCardUiModel>>(emptyList())
    override val cards: StateFlow<List<TorrentCardUiModel>> = mutableCards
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
    private var lastMaintenance = 0L
    private var lastSnapshot = 0L

    init {
        scope.launch(Dispatchers.IO) {
            for (work in mailbox) {
                try {
                    work()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A command reports its own failure. A background tick must leave the mailbox alive.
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
                ParseRequest(magnet.aliases, magnet.trackers, null)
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
                    applyTask(it)
                }
            }
        }
    }

    override suspend fun pinDownload(torrentId: String, selectedFileIndices: Set<Int>) =
        pinFiles(torrentId) { selectedFileIndices.toSet() }

    suspend fun pinSingleFileDownload(file: TorrentFileRef) = pinFiles(file.torrentId) { task ->
        val existing = task.selected.ifEmpty {
            task.files.mapNotNull { item ->
                val layout = item.layout
                layout.fileIndex.takeIf { !layout.isPadding && extension(layout) in companionExtensions }
            }.toSet()
        }
        existing + file.fileIndex
    }

    private suspend fun pinFiles(torrentId: String, select: (Task) -> Set<Int>) = call {
        ensureInitialized()
        val task = readyTask(torrentId, reopen = true)
        val selected = select(task)
        check(repo.pinDownload(task.identity, selected, time()))
        stopped.remove(torrentId)
        refreshRecord(torrentId)
        if (task.selected != selected) task.snapshotSavedSelectedBytes = 0L
        task.selected = selected
        refreshFileProgress(task)
        recentAccess[torrentId] = time()
        refreshFilePriorities(task, force = true)
        applyTask(task)
        if (task.verifiedSelectedBytes() > 0) requestSnapshot(task)
        applyPolicy()
        requestForeground()
    }

    fun onAppBackgrounded() = post {
        if (!initialized) return@post
        DiagnosticLog.i("BtTorrent", "App backgrounded; requesting resume snapshots")
        for (task in tasks.values) {
            refreshFileProgress(task)
            requestSnapshot(task)
        }
    }

    suspend fun completedPayloadFile(file: TorrentFileRef): File? = call {
        val task = findCompletedTask(file) ?: return@call null
        completedPayloadFile(task, file.fileIndex)
    }

    /** Verification and acquisition share one mailbox turn, so cleanup can't race them. */
    internal suspend fun acquireCompletedPayload(file: TorrentFileRef, onRevoke: () -> Unit): CompletedPayload? {
        val id = sequence.incrementAndGet()
        try {
            return call {
                val task = findCompletedTask(file) ?: return@call null
                val path = completedPayloadFile(task, file.fileIndex) ?: return@call null
                val sizeBytes = task.files[file.fileIndex].layout.sizeBytes
                val ref = TorrentReadRef(file, sizeBytes, id, task.generation, Job(), release = ::releaseRef)
                registerRef(task, ref, preview = false, onRevoke)
                CompletedPayload(path, ref, task.pieceLength.toLong())
            }
        } catch (failure: Throwable) {
            releaseRef(id)
            throw failure
        }
    }

    private suspend fun findCompletedTask(file: TorrentFileRef): Task? {
        ensureInitialized()
        if (file.torrentId in cleanup || repo.find(file.torrentId)?.lifecycle != TorrentLifecycle.READY) return null
        return try {
            readyTask(file.torrentId, reopen = false)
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

    override suspend fun setRunIntent(torrentId: String, intent: UserRunIntent) = call {
        ensureInitialized()
        val record = repo.find(torrentId) ?: return@call
        if (record.lifecycle == TorrentLifecycle.DELETING) return@call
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
                val task = readyTask(torrentId, reopen = true)
                ensureDownloadSelection(task)
            } catch (_: CachedMetadataUnavailable) {
                val aliases = storedAliases(torrentId)
                require(aliases.isNotEmpty())
                beginParse(ParseRequest(aliases, emptyList(), null), watchId = null, resumeAfterMetadata = true)
            }
        }
        refreshRecord(torrentId)
        tasks[torrentId]?.let {
            if (intent == UserRunIntent.RUN && errors[torrentId]?.code == "NATIVE_TORRENT" && it.handle.isValid) {
                if (it.handle.status(NativeTorrentSession.STATUS_FLAGS).errorCode().isError) {
                    it.handle.swig().clear_error()
                    it.running = false
                }
                clearNativeErrorIfRecovered(it, refreshStatus = true)
            }
            applyTask(it)
            requestSnapshot(it)
        }
        applyPolicy()
        if (intent == UserRunIntent.RUN) requestForeground()
    }

    override suspend fun listFiles(torrentId: String): List<TorrentFileProgressItem> = call {
        ensureInitialized()
        val record = repo.find(torrentId) ?: return@call emptyList()
        val task = if (record.lifecycle == TorrentLifecycle.READY && torrentId !in cleanup) {
            try {
                readyTask(torrentId, reopen = false)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        } else null
        task?.let { refreshFileProgress(it) }
        repo.files(torrentId).filterNot { it.isPadding }.map { row ->
            val file = row.layout()
            val verified = task?.verifiedBytes(file) ?: 0L
            val complete = task?.fileProgress?.getOrNull(file.fileIndex) != null && verified == file.sizeBytes
            TorrentFileProgressItem(
                file.fileIndex, file.relativePath, file.sizeBytes, file.isPadding, row.selectedForDownload,
                task?.downloadedBytes(file) ?: 0L, task?.let { readablePayload(it, file, verified) }, complete,
            )
        }
    }

    override suspend fun setNetworkStopped(torrentId: String, stopped: Boolean) = call {
        if (stopped) this.stopped.add(torrentId) else this.stopped.remove(torrentId)
        tasks[torrentId]?.let {
            if (stopped) it.cacheJob?.cancel()
            applyTask(it)
            requestSnapshot(it)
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
                        requestSnapshot(it)
                    }
                }
            }
        }
        publishCards()
    }

    override suspend fun resumeAllDownloads() = call {
        if (foregroundLimit.get() && !appInForeground()) return@call
        ensureInitialized()
        for (record in repo.observeTorrents().first()) {
            if (record.retention != RetentionIntent.PINNED || record.lifecycle != TorrentLifecycle.READY) continue
            if (record.userRunIntent == UserRunIntent.PAUSE &&
                !repo.setRunIntent(record.storageIdentity(), UserRunIntent.RUN, time())
            ) continue
            stopped.remove(record.torrentId)
            refreshRecord(record.torrentId)
            tasks[record.torrentId]?.let {
                applyTask(it)
                requestSnapshot(it)
            }
        }
        applyPolicy()
        requestForeground()
    }

    suspend fun stopAllNetworking() = call {
        stopped.addAll(tasks.keys)
        tasks.values.forEach { it.cacheJob?.cancel(); applyTask(it); requestSnapshot(it) }
        for (record in repo.observeTorrents().first()) {
            if (record.retention == RetentionIntent.PINNED &&
                repo.setRunIntent(record.storageIdentity(), UserRunIntent.PAUSE, time())
            ) {
                refreshRecord(record.torrentId)
                tasks[record.torrentId]?.let {
                    applyTask(it)
                    requestSnapshot(it)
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

    suspend fun hintPlaybackSeek(file: TorrentFileRef, estimatedByteOffset: Long?) = call {
        val task = activeTask(file.torrentId) ?: return@call
        val layout = task.files.getOrNull(file.fileIndex)?.takeIf { it.layout.sizeBytes > 0 } ?: return@call
        val first = pieceAt(task, layout, 0)
        val last = pieceAt(task, layout, layout.layout.sizeBytes - 1)
        val piece = pieceAt(task, layout, (estimatedByteOffset ?: 0).coerceIn(0, layout.layout.sizeBytes - 1))
        for (owner in refs.values) {
            if (!owner.playback || owner.ref.file != file || owner.ref.generation != task.generation ||
                !owner.ref.lifetime.isActive
            ) continue
            task.scheduler?.hintPlayback(owner.ref.id, piece, first, last, bookendPieces(first, last))
        }
        applyTask(task)
    }

    suspend fun fileCachedRanges(file: TorrentFileRef): List<CachedRangeSegment> = call {
        val task = activeTask(file.torrentId) ?: return@call emptyList()
        val entry = task.files.getOrNull(file.fileIndex)?.takeIf { !it.layout.isPadding } ?: return@call emptyList()
        val size = entry.layout.sizeBytes
        if (size == 0L) return@call emptyList()
        if (task.verifiedBytes(entry.layout) == size) return@call listOf(CachedRangeSegment(0f, 1f))
        val first = pieceAt(task, entry, 0)
        val last = pieceAt(task, entry, size - 1)
        fun fraction(boundary: Long): Float {
            val offset = (boundary * task.pieceLength - entry.offset).coerceIn(0L, size)
            return (offset.toDouble() / size).toFloat()
        }
        buildList {
            var start = -1
            for (piece in first..last) {
                if (task.handle.havePiece(piece)) {
                    if (start < 0) start = piece
                } else if (start >= 0) {
                    add(CachedRangeSegment(fraction(start.toLong()), fraction(piece.toLong())))
                    start = -1
                }
            }
            if (start >= 0) add(CachedRangeSegment(fraction(start.toLong()), 1f))
        }
    }

    internal suspend fun isPinnedTask(torrentId: String): Boolean = call {
        (tasks[torrentId]?.record ?: repo.find(torrentId))?.retention == RetentionIntent.PINNED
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

    /** Null offsets request the file's first two and last two pieces. */
    internal suspend fun planPreview(ref: TorrentReadRef, offsets: List<Long>?) = call {
        val task = previewTask(ref)
        val file = task.files[ref.file.fileIndex]
        if (ref.sizeBytes == 0L) throw PieceUnavailable("Preview file is empty")
        val pieces = offsets?.map { pieceAt(task, file, it) }
            ?: bookendPieces(pieceAt(task, file, 0), pieceAt(task, file, ref.sizeBytes - 1))
        task.scheduler?.planPreview(ref.id, pieces.associateWith { pieceSize(task, it) })
        applyTask(task)
    }

    internal suspend fun previewBufferState(ref: TorrentReadRef, offsets: Collection<Long> = emptyList()): PreviewBufferState = call {
        val task = previewTask(ref)
        val file = task.files[ref.file.fileIndex]
        val scheduler = requireNotNull(task.scheduler)
        PreviewBufferState(
            task.pieceLength.toLong(),
            offsets.filterTo(mutableSetOf()) { task.handle.havePiece(pieceAt(task, file, it)) },
            bookendPieces(pieceAt(task, file, 0), pieceAt(task, file, ref.sizeBytes - 1)).all(task.handle::havePiece),
            scheduler.previewWaitingForPlan(ref.id),
            scheduler.previewBudgetExhausted(ref.id),
            task.status?.totalPayloadDownload() ?: 0L,
            task.status?.downloadPayloadRate()?.toLong() ?: 0L,
            scheduler.previewChargedBytes(ref.id),
        )
    }

    private fun activeTask(torrentId: String): Task? = tasks[torrentId]?.takeIf {
        !it.deleteRequested && !it.removalPosted && it.handle.isValid && it.pieceLength > 0
    }

    private fun previewTask(ref: TorrentReadRef): Task = activeTask(ref.file.torrentId)?.takeIf {
        ref.lifetime.isActive && it.generation == ref.generation && refs[ref.id]?.preview == true
    } ?: throw PieceUnavailable("Preview reference was closed")

    private fun pieceAt(task: Task, file: NativeFile, offset: Long) =
        PieceLocation.map(file.offset, offset, task.pieceLength).index

    private fun bookendPieces(first: Int, last: Int) =
        listOf(first, (first.toLong() + 1).coerceAtMost(last.toLong()).toInt(), maxOf(first, last - 1), last).distinct()

    suspend fun advanceSeek(ref: TorrentReadRef, generation: Long) = call {
        val reference = refs[ref.id] ?: throw PieceUnavailable("Read reference was closed")
        require(generation >= reference.seek)
        reference.seek = generation
        for (waiter in pending.filter {
            it.ref.probeBudgetId == ref.probeBudgetId && it.use == PieceUse.PLAYBACK &&
                it.seekGeneration < generation
        }) abortWaiter(waiter, "Seek superseded")
        tasks[ref.file.torrentId]?.let(::applyTask)
    }

    internal suspend fun registerRead(waiter: PieceWaiter) = call {
        val task = tasks[waiter.ref.file.torrentId] ?: throw PieceUnavailable("Torrent is not active")
        val reference = refs[waiter.ref.id] ?: throw PieceUnavailable("Read reference was closed")
        require(task.generation == waiter.ref.generation)
        if (task.deleteRequested || !waiter.ref.lifetime.isActive) throw PieceUnavailable("Torrent is closing")
        if (pending.size >= 48) throw PieceUnavailable("Too many Piece requests")
        NativePieceCopy.requireAvailable()
        if (waiter.use == PieceUse.PLAYBACK && waiter.seekGeneration != reference.seek) {
            throw PieceUnavailable("Seek superseded")
        }
        val file = task.files[waiter.ref.file.fileIndex]
        val scheduler = requireNotNull(task.scheduler)
        val location = PieceLocation.map(file.offset, waiter.localOffset, task.pieceLength)
        val last = PieceLocation.map(file.offset, file.layout.sizeBytes - 1, task.pieceLength).index
        waiter.location = location
        waiter.key = PieceKey(task.record.torrentId, task.generation, location.index)
        val alreadyVerified = task.handle.havePiece(location.index)
        if (!alreadyVerified && blockReason(task.record.torrentId) != null) {
            throw PieceUnavailable("Network policy blocks missing Piece")
        }
        scheduler.demand(waiter, pieceSize(task, location.index), last, alreadyVerified)
        pending.add(waiter)
        applyTask(task)
        pumpReads()
    }

    internal suspend fun releaseRead(waiter: PieceWaiter) = call {
        if (pending.remove(waiter)) {
            val task = tasks[waiter.ref.file.torrentId]
            task?.scheduler?.remove(waiter)
            val slot = pool.slots[waiter.key]
            if (slot != null) {
                slot.consumers.remove(waiter)
                if (slot.consumers.isEmpty() && slot.actualSize != null) pool.release(waiter.key, slot)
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
                if (preview != null && refs.values.any { it.preview }) throw PieceUnavailable("Preview already active")
                if (session != null && (!session.lifetime.isActive || session.id !in refs)) {
                    throw PieceUnavailable("Playback ticket expired")
                }
                val task = readyTask(file.torrentId, reopen = true)
                if (task.deleteRequested) throw PieceUnavailable("Torrent is closing")
                val layout = task.files.getOrNull(file.fileIndex)?.layout
                    ?.takeIf { !it.isPadding } ?: throw PieceUnavailable("File unavailable")
                if (session != null && session.generation != task.generation) throw PieceUnavailable("Playback generation changed")
                val deadline = preview?.let { System.nanoTime() + it.second * 1_000_000 } ?: session?.previewDeadlineNs
                val ref = TorrentReadRef(file, layout.sizeBytes, id, task.generation, Job(),
                    session?.probeBudgetId ?: id, deadline, ::releaseRef)
                registerRef(task, ref, preview != null, onRevoke, playback)
                if (preview != null) {
                    task.scheduler?.registerPreview(id, preview.first, requireNotNull(deadline))
                }
                ref
            }
        } catch (error: Throwable) {
            releaseRef(id)
            throw error
        }
    }

    private fun registerRef(task: Task, ref: TorrentReadRef, preview: Boolean, onRevoke: () -> Unit, playback: Boolean = false) {
        check(!task.deleteRequested && !task.removalPosted) { "Torrent is closing" }
        refs[ref.id] = Reference(ref, preview, onRevoke, playback)
        recentAccess[ref.file.torrentId] = time()
    }

    private fun releaseRef(id: Long) = post {
        val ref = refs.remove(id)?.ref ?: return@post
        val task = tasks[ref.file.torrentId] ?: return@post
        task.scheduler?.closeRef(id)
        pending.filter { it.ref.id == id }.forEach { abortWaiter(it, "Read reference closed") }
        applyTask(task)
        advanceCleanup(task.record.torrentId)
    }

    private suspend fun ensureInitialized() {
        if (initialized) return
        records = repo.observeTorrents().first()
        // Complete old deletion intents before opening any native handle.
        for (record in records.filter { it.lifecycle == TorrentLifecycle.DELETING }) {
            requestCleanup(record.torrentId, forget = false)
        }
        ensureSession()
        for (record in records) {
            if (record.retention == RetentionIntent.PINNED && record.lifecycle == TorrentLifecycle.READY) {
                try {
                    readyTask(record.torrentId, reopen = false)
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

    private suspend fun ensureSession() {
        if (started) return
        val dht = resumeStore.readDht { NativeTorrentSession.decodeDht(it) != null }
        native.start(dht)
        started = true
        applyPolicy()
    }

    private suspend fun beginParse(request: ParseRequest, watchId: Long?, resumeAfterMetadata: Boolean = false): ParseWatch {
        ensureInitialized()
        val document = request.bytes?.let(::loadTorrent)
        val info = document?.torrentInfo
        val aliases = info?.infoHashes()?.aliases() ?: request.aliases
        require(aliases.isNotEmpty())
        if (info != null) layout(info)
        val primary = aliases.first()
        var record = repo.findOrCreate(primary.hashKind, primary.hashBytes, StorageManager.INTERNAL_VOLUME_ID, time())
        rememberRecord(record)
        if (record.lifecycle == TorrentLifecycle.DELETING) throw PieceUnavailable("Torrent is closing")
        var task = tasks[record.torrentId]
        if (task == null) {
            // Reuse an already pending native identity when a hybrid magnet supplies either alias.
            task = tasks.values.firstOrNull { existing -> existing.aliases.any { it in aliases } && !existing.deleteRequested }
            if (task != null) record = task.record
        }
        if (task == null && record.metadataRef != null && info == null) {
            if (record.lifecycle == TorrentLifecycle.DELETED && aliases.size == 1) {
                val meta = storage.existingTorrentMetadata(record.storageIdentity())
                if (meta != null) {
                    try {
                        val cached = readStoredMetadata(record, meta).torrentInfo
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
                    return readyTask(record.torrentId, false).parse
                } catch (_: CachedMetadataUnavailable) {
                    // Repair a missing verified .torrent through the normal metadata path.
                }
            }
        }
        if (task == null) {
            if (record.lifecycle == TorrentLifecycle.DELETED) {
                // The user re-imported metadata. Ensure the new generation owns subsequent payload.
                reopenRecord(record)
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
        if (watchId != null) task.watchers.add(watchId)
        if (resumeAfterMetadata) task.resumeAfterMetadata = true
        if (task.parse.state.value is TorrentParseState.Failed) {
            task.parse = ParseWatch()
            task.parseStartedNs = System.nanoTime()
            task.cacheAttempted = false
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

    private suspend fun readyTask(id: String, reopen: Boolean): Task {
        tasks[id]?.let {
            if (it.files.isNotEmpty() && !it.deleteRequested) return it
            if (it.deleteRequested) throw PieceUnavailable("Torrent is closing")
            throw CachedMetadataUnavailable()
        }
        var record = repo.find(id) ?: throw PieceUnavailable("Unknown torrent")
        if (reopen && record.lifecycle == TorrentLifecycle.DELETED) {
            reopenRecord(record)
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
        val resume = resumeStore.read(record.storageIdentity(), dirs.meta)?.let(::restoreResume)
            ?.takeIf { it.infoHashes.aliases().toSet() == aliases.toSet() }
            ?.takeUnless {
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
        val selected = storedFiles.filter { it.selectedForDownload }.map { it.fileIndex }.toSet()
        val task = addTask(record, restored, aliases, info.isPrivate, dirs, selected)
        installLayout(task, info, layout, selected)
        refreshFileProgress(task, trackCompletions = false)
        if (resume?.hasResumePieces() == true) task.snapshotSavedSelectedBytes = task.verifiedSelectedBytes()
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

    private suspend fun reopenRecord(record: TorrentEntity) {
        val next = record.storageIdentity()
        repairMarker(next)
        check(repo.prepareRedownload(next, time()) != null)
        refreshRecord(record.torrentId)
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
    ): Task {
        ensureSession()
        val dirs = existingDirs ?: storage.prepareTorrent(record.storageIdentity())
        params.savePath = dirs.payload.path
        params.storageMode = StorageMode.STORAGE_MODE_SPARSE
        params.flags = TorrentFlags.PAUSED.or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            .or_(TorrentFlags.DUPLICATE_IS_ERROR).or_(TorrentFlags.APPLY_IP_FILTER)
        if (privateTorrent == true) params.flags = params.flags.or_(privacyFlags)
        params.peers(emptyList())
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
        }
    }

    private fun replacePendingMetadata(task: Task, bytes: ByteArray, fromCache: Boolean) {
        check(task.files.isEmpty() && !task.deleteRequested)
        val info = requireNotNull(loadTorrent(bytes).torrentInfo)
        require(info.infoHashes().aliases().containsAll(task.aliases))
        task.replacement = MetadataReplacement(bytes, fromCache)
        if (!task.removalPosted) {
            native.remove(task.handle)
            task.removalPosted = true
        }
    }

    private suspend fun finishReplacement(old: Task) {
        val replacement = old.replacement ?: return
        if (!old.nativeClosed() || old.conflictPeer?.nativeClosed() == false) return
        try {
            val params = loadTorrent(replacement.bytes)
            val info = requireNotNull(params.torrentInfo)
            val task = addTask(old.record, params, old.aliases, info.isPrivate, old.dirs)
            task.parse = old.parse
            task.parseStartedNs = old.parseStartedNs
            task.trackerFailures = old.trackerFailures
            task.trackerSuccesses = old.trackerSuccesses
            task.resumeAfterMetadata = old.resumeAfterMetadata
            task.watchers.addAll(old.watchers)
            commitMetadata(task, info, replacement.bytes, replacement.fromCache)
        } catch (_: Exception) {
            val current = tasks[old.record.torrentId] ?: old
            failParse(current, "INVALID_METADATA", "无法接入已验证元数据")
            if (current === old) tasks.remove(old.record.torrentId)
        } finally {
            old.replacement = null
        }
    }

    private suspend fun commitMetadata(task: Task, info: TorrentInfo, bytes: ByteArray, fromCache: Boolean = false) {
        val verified = info.infoHashes().aliases()
        val actual = loadTorrent(bytes).torrentInfo.infoHashes().aliases()
        require(actual.toSet() == verified.toSet() && verified.containsAll(task.aliases))
        val files = layout(info)
        val metadata = VerifiedTorrentMetadata("verified.torrent", info.name(), info.pieceLength(), info.isPrivate, files.map { it.layout })
        val matching = verified.map {
            repo.findOrCreate(it.hashKind, it.hashBytes, task.identity.volumeId, time())
        }.distinctBy { it.torrentId }
        val other = matching.singleOrNull { it.torrentId != task.record.torrentId }
        if (other != null && (other.retention == RetentionIntent.PINNED ||
                tasks[other.torrentId]?.let { it.files.isNotEmpty() || refs.values.any { ref ->
                    ref.ref.file.torrentId == other.torrentId
                } } == true)
        ) throw PieceUnavailable("Hybrid matches another task with active data")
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
        }
        withContext(Dispatchers.IO) {
            snapshots.write(File(task.dirs.meta, metadata.storageRef), bytes, MAX_TORRENT_BYTES) {
                runCatching { loadTorrent(it).torrentInfo.infoHashes().aliases().toSet() == verified.toSet() }.getOrDefault(false)
            }
        }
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
        task.images = files.map { it.layout }.filter {
            !it.isPadding && it.sizeBytes > 0 &&
                extension(it) in coverExtensions
        }
        task.pieceLength = info.pieceLength()
        task.pieceCount = info.numPieces()
        task.totalEngineBytes = info.totalSize()
        task.selected = selected
        task.privateMagnetTrackers = null
        if (task.scheduler == null) task.scheduler = newScheduler(task.pieceLength)
        if (info.isPrivate) {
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
        native.markPrivate(task.handle)
        task.handle.setFlags(privacyFlags)
        task.handle.replaceTrackers(emptyList())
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
        if (task.record.coverPath != null) return
        val cover = task.images.firstNotNullOfOrNull { file ->
            val downloaded = task.verifiedBytes(file)
            if (downloaded == file.sizeBytes) readablePayload(task, file, downloaded) else null
        } ?: return
        if (repo.setMissingCover(task.identity, cover, time())) {
            refreshRecord(task.record.torrentId)
            requestSnapshot(task)
        }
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

    private suspend fun readStoredMetadata(record: TorrentEntity, meta: File): AddTorrentParams {
        val saved = record.metadataRef?.takeIf { it == "verified.torrent" } ?: throw CachedMetadataUnavailable()
        val aliases = storedAliases(record.torrentId).toSet()
        val bytes = readMetadataFile(File(meta, saved), aliases)
        return loadTorrent(bytes)
    }

    private suspend fun readMetadataFile(file: File, aliases: Set<TorrentHashAlias>): ByteArray = withContext(Dispatchers.IO) {
        snapshots.read(file, MAX_TORRENT_BYTES) {
            runCatching { loadTorrent(it).torrentInfo.infoHashes().aliases().toSet() == aliases }.getOrDefault(false)
        } ?: throw CachedMetadataUnavailable()
    }

    private fun refreshFilePriorities(task: Task, force: Boolean = false) {
        if (task.files.isEmpty()) return
        val wanted = if (task.record.retention == RetentionIntent.PINNED &&
            task.record.userRunIntent == UserRunIntent.RUN
        ) task.selected else emptySet()
        if (!force && task.baseline == wanted) return
        task.baseline = wanted
        task.handle.prioritizeFiles(Array(task.files.size) {
            if (it in wanted) baselinePriority(task.files[it].layout) else Priority.IGNORE
        })
        applyWindow(task, true)
    }

    private fun baselinePriority(file: TorrentFileLayout): Priority = when {
        file.isPadding -> Priority.IGNORE
        extension(file) in videoExtensions -> Priority.DEFAULT
        extension(file) in companionExtensions || file.sizeBytes <= 2L * 1024 * 1024 -> Priority.TOP_PRIORITY
        else -> Priority.DEFAULT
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
            val missingDemand = task.scheduler?.focused == true
            missingDemand || (wantsDownload && !(settings?.stopSeedingOnComplete == true && task.downloadFinished()))
        }
        val running = allowed && needed
        if (running != task.running) {
            task.running = running
            if (running) task.handle.resume() else task.handle.pause()
        }
    }

    private fun applyWindow(task: Task, force: Boolean) {
        val scheduler = task.scheduler ?: return
        scheduler.apply(
            blockReason(task.record.torrentId) == null && !task.deleteRequested, force, task.handle::havePiece,
            resetPriorities = { focused, urgent ->
                val priorities = Array(task.pieceCount) { Priority.IGNORE }
                if (focused) {
                    for (piece in urgent) priorities[piece] = Priority.TOP_PRIORITY
                } else {
                    for (fileIndex in task.baseline.orEmpty()) {
                        val file = task.files[fileIndex]
                        if (file.layout.sizeBytes == 0L) continue
                        val priority = baselinePriority(file.layout)
                        val last = pieceAt(task, file, file.layout.sizeBytes - 1)
                        for (piece in pieceAt(task, file, 0)..last) {
                            priorities[piece] = maxOf(priorities[piece], priority)
                        }
                    }
                }
                task.handle.prioritizePieces(priorities)
                task.focused = focused
            },
        ) { index, deadline ->
            if (deadline != null) {
                task.handle.piecePriority(index, Priority.TOP_PRIORITY)
                task.handle.setPieceDeadline(index, deadline)
            } else {
                task.handle.resetPieceDeadline(index)
                val start = index.toLong() * task.pieceLength
                val end = start + pieceSize(task, index)
                var priority = Priority.IGNORE
                for (fileIndex in if (task.focused) emptySet() else task.baseline.orEmpty()) {
                    val file = task.files[fileIndex]
                    if (file.offset >= end || file.offset + file.layout.sizeBytes <= start) continue
                    priority = maxOf(priority, baselinePriority(file.layout))
                    if (priority == Priority.TOP_PRIORITY) break
                }
                task.handle.piecePriority(index, priority)
            }
        }
        val sequential = !scheduler.focused && task.record.retention == RetentionIntent.PINNED
        if (sequential != task.sequential) {
            if (sequential) task.handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            else task.handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            task.sequential = sequential
        }
    }

    private fun applyPolicy() {
        if (!started) return
        val policy = network.state.value
        val prefs = settings
        val allowed = prefs != null && (serviceActive || appInForeground()) && !foregroundLimit.get() &&
            policy.isConnected && !(prefs.wifiOnlyDownload && policy.isCellular && !policy.hasWifi)
        val next = NetworkBinding(allowed, rate(prefs?.uploadLimitKbps), rate(prefs?.downloadLimitKbps), policy.activeNetwork)
        if (next != binding) {
            val previous = binding
            if (previous?.activeNetwork != next.activeNetwork) {
                tasks.values.forEach { it.cacheJob?.cancel() }
            }
            if (previous?.allowed == true && !allowed) {
                // Take the route-table snapshot before disabling DHT destroys its live state.
                val dht = runCatching { native.dhtSnapshot() }.getOrNull()
                if (dht != null) scope.launch { persistDht(dht) }
            }
            binding = next
            native.configure(next.allowed, next.upload, next.download)
        }
        for (task in tasks.values) {
            if (blockReason(task.record.torrentId) != null) task.cacheJob?.cancel()
            applyTask(task)
        }
        for (waiter in pending.toList()) {
            val task = tasks[waiter.ref.file.torrentId] ?: continue
            if (!waiter.result.isCompleted && blockReason(task.record.torrentId) != null &&
                !task.handle.havePiece(waiter.key.index)
            ) abortWaiter(waiter, "Network policy blocks missing Piece")
        }
        publishCards()
    }

    private fun blockReason(id: String): RunBlockReason? = when {
        id in storageBlocks -> RunBlockReason.STORAGE_UNAVAILABLE
        foregroundLimit.get() -> RunBlockReason.FOREGROUND_LIMIT
        id in stopped -> RunBlockReason.NETWORK_STOPPED
        binding?.allowed == true -> null
        settings?.wifiOnlyDownload == true && network.state.value.let { it.isCellular && !it.hasWifi } ->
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
            if (task.deleteRequested || task.removalPosted || !waiter.ref.lifetime.isActive) continue
            if (waiter.use == PieceUse.PREVIEW && !pool.canAttachPreview(waiter.key)) continue
            val existing = pool.slots[waiter.key]
            if (existing != null) {
                existing.consumers.add(waiter)
                existing.actualSize?.let { deliver(waiter, existing, it) }
                continue
            }
            if (!task.handle.havePiece(waiter.key.index)) continue
            val nativeKey = NativeReadKey(task.nativeId, waiter.key.index)
            val slot = pool.reserve(waiter.key, nativeKey, pieceSize(task, waiter.key.index), waiter.use) ?: continue
            slot.consumers.add(waiter)
            try {
                task.handle.readPiece(waiter.key.index)
            } catch (failure: Exception) {
                pool.release(waiter.key, slot)
                waiter.result.completeExceptionally(PieceUnavailable("Native Piece request failed"))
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

    private fun abortWaiter(waiter: PieceWaiter, message: String) {
        if (waiter.result.completeExceptionally(PieceUnavailable(message))) {
            tasks[waiter.ref.file.torrentId]?.scheduler?.remove(waiter)
        }
    }

    private fun pieceSize(task: Task, index: Int): Int =
        minOf(task.pieceLength.toLong(), task.totalEngineBytes - index.toLong() * task.pieceLength)
            .also { require(it > 0) }.toInt()

    private suspend fun receive(event: NativeEvent) {
        if (event is NativeEvent.Removed) {
            val task = tasks.values.firstOrNull { it.generation == event.generation } ?: return
            task.removalConfirmed = true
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
                if (slot.consumers.isEmpty()) pool.release(key, slot)
                pumpReads()
            }
            is NativeEvent.Resume -> {
                task.resumePending = false
                try {
                    if (event.bytes != null && !task.deleteRequested && !task.removalPosted) {
                        resumeStore.write(task.identity, task.dirs.meta, event.bytes)
                        if (task.snapshotPendingSelection == task.selected) {
                            task.snapshotSavedSelectedBytes = task.snapshotPendingSelectedBytes
                        }
                        DiagnosticLog.i("BtTorrent", "Resume saved verifiedSelectedBytes=${task.snapshotPendingSelectedBytes}")
                    }
                } catch (failure: IOException) {
                    DiagnosticLog.w("BtTorrent", "Resume write failed · ${DiagnosticLog.errorSummary(failure)}")
                } finally {
                    if (task.resumeDirty) requestSnapshot(task)
                }
            }
            is NativeEvent.Conflict -> resolveNativeConflict(task, event)
            is NativeEvent.Removed -> Unit
            is NativeEvent.Signal -> when (event.type) {
                AlertType.TRACKER_REPLY -> task.trackerSuccesses++
                AlertType.TRACKER_ERROR -> task.trackerFailures++
                AlertType.PIECE_FINISHED -> {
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
                    if (task.deleteRequested || task.removalPosted || !task.handle.isValid) return
                    task.status = task.handle.status(NativeTorrentSession.STATUS_FLAGS)
                    refreshFileProgress(task)
                    clearNativeErrorIfRecovered(task)
                    requestSnapshot(task)
                    publishImageCover(task)
                    applyTask(task)
                    publishCards()
                }
                AlertType.FILE_PRIO -> if (!task.removalPosted && !task.deleteRequested) applyWindow(task, true)
                AlertType.METADATA_RECEIVED -> obtainMetadata(task)
                AlertType.TORRENT_ERROR, AlertType.FILE_ERROR -> {
                    DiagnosticLog.w("BtTorrent", "Engine signalled ${event.type}: ${event.detail ?: "no native detail"}")
                    errors[task.record.torrentId] = EngineError("NATIVE_TORRENT", "种子任务发生错误")
                    publishCards()
                }
                else -> Unit
            }
        }
    }

    private fun clearNativeErrorIfRecovered(task: Task, refreshStatus: Boolean = false): Boolean {
        val id = task.record.torrentId
        if (errors[id]?.code != "NATIVE_TORRENT" || task.deleteRequested || !task.handle.isValid) return false
        if (refreshStatus) task.status = task.handle.status(NativeTorrentSession.STATUS_FLAGS)
        val status = task.status ?: return false
        if (status.errorCode().isError || (status.downloadPayloadRate() <= 0 && !task.downloadFinished())) return false
        errors.remove(id)
        return true
    }

    private fun resolveNativeConflict(task: Task, event: NativeEvent.Conflict) {
        val other = tasks.values.firstOrNull { it.nativeId == event.otherId }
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
                restrictPrivate(other)
                params.trackers = (task.privateMagnetTrackers.orEmpty() + other.privateMagnetTrackers.orEmpty()).distinct()
                params.trackerTiers = params.trackers.indices.toList()
                bytes = Vectors.byte_vector2bytes(libtorrent.write_torrent_file_buf_ex(params.swig()))
            }
            task.conflictPeer = other
            if (!other.removalPosted) {
                native.remove(other.handle)
                other.removalPosted = true
            }
            replacePendingMetadata(task, bytes, fromCache = false)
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

    private fun requestSnapshot(task: Task, coalesce: Boolean = true) {
        if (task.files.isEmpty() || task.deleteRequested || task.removalPosted || !task.handle.isValid) return
        if (task.fileProgress.none { it > 0L }) return
        if (task.resumePending) {
            if (coalesce) task.resumeDirty = true
        } else {
            task.resumeDirty = false
            task.handle.saveResumeData(TorrentHandle.FLUSH_DISK_CACHE)
            task.resumePending = true
            task.snapshotPendingSelection = task.selected
            task.snapshotPendingSelectedBytes = task.verifiedSelectedBytes()
            task.lastSnapshotRequestMs = SystemClock.elapsedRealtime()
        }
    }

    private suspend fun saveDht() = persistDht(native.dhtSnapshot())

    private suspend fun persistDht(bytes: ByteArray) =
        resumeStore.writeDht(bytes) { NativeTorrentSession.decodeDht(it) != null }

    private suspend fun requestCleanup(id: String, forget: Boolean): CompletableDeferred<Unit> {
        cleanup[id]?.let { it.forget = it.forget || forget; return it.finished }
        val record = repo.find(id) ?: return CompletableDeferred(Unit)
        if (record.lifecycle != TorrentLifecycle.DELETED) check(repo.markDeleting(record.storageIdentity(), time()))
        refreshRecord(id)
        val request = Cleanup(record.storageIdentity(), record.lifecycle == TorrentLifecycle.DELETED, forget)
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
                abortWaiter(waiter, "Torrent is closing")
            }
            applyTask(it)
        }
        advanceCleanup(id)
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
                tasks.remove(id)
            }
            val identity = if (request.alreadyDeleted) request.identity else {
                val cover = repo.find(id)?.coverPath
                val removedCover = cover?.takeIf { storage.isPayloadPath(request.identity, File(it)) }
                storage.deletePayload(request.identity)
                requireNotNull(repo.markDeletedKeepIdentity(request.identity, time(), removedCover))
            }
            repairMarker(identity)
            if (request.forget) {
                val files = repo.files(id)
                if (storage.readMarker(identity.volumeId, id) != null) {
                    val dirs = storage.prepareTorrent(identity)
                    deleteTree(dirs.root)
                }
                for (file in files.filterNot { it.isPadding }) {
                    val ref = TorrentFileRef(id, file.fileIndex)
                    val key = PlaybackMediaKey.Bt(id, file.fileIndex)
                    deleteTree(storage.previewDirectory(ref))
                    deleteTree(storage.coverDirectory(key))
                }
                check(repo.forget(identity))
                errors.remove(id)
                storageBlocks.remove(id)
                recentAccess.remove(id)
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
        if (now - lastMaintenance < 1_000) return
        lastMaintenance = now
        applyPolicy()
        for (task in tasks.values.toList()) {
            if (task.deleteRequested || task.removalPosted || !task.handle.isValid) continue
            task.status = task.handle.status(NativeTorrentSession.STATUS_FLAGS)
            if (task.files.isEmpty() && task.wantsMetadata() && task.parse.state.value is TorrentParseState.Resolving) {
                if (task.status?.hasMetadata() == true && task.deferredMetadata == null) obtainMetadata(task)
                if (task.parse.state.value is TorrentParseState.Resolving) updateParse(task)
            }
            if (task.files.isNotEmpty() && (task.running || task.selected.isNotEmpty() || task.images.isNotEmpty())) {
                refreshFileProgress(task)
                publishImageCover(task)
            }
            clearNativeErrorIfRecovered(task)
            if (task.running && !task.resumePending &&
                SystemClock.elapsedRealtime() - task.lastSnapshotRequestMs >= SNAPSHOT_INTERVAL_MS &&
                task.verifiedSelectedBytes() > task.snapshotSavedSelectedBytes
            ) requestSnapshot(task)
            applyTask(task)
        }
        if (now - lastSnapshot >= 60_000) {
            lastSnapshot = now
            tasks.values.filter { it.record.retention == RetentionIntent.EPHEMERAL }.forEach { requestSnapshot(it) }
            if (binding?.allowed == true) saveDht()
            evictTemporary()
        }
        publishCards()
    }

    private fun updateParse(task: Task) {
        val diagnostics = diagnostics(task)
        if (diagnostics.elapsedMs >= 45_000) {
            val hint = when {
                blockReason(task.record.torrentId) != null -> "网络策略当前阻止联网"
                diagnostics.trackerSuccesses == 0 && diagnostics.trackerFailures > 0 -> "已观察到 Tracker 请求失败，未取得元数据"
                diagnostics.discoveredPeers == 0 -> "暂未发现可用 Peer"
                else -> "已发现 Peer，但等待元数据超时"
            }
            failParse(task, "METADATA_TIMEOUT", hint)
            return
        }
        task.parse.state.value = TorrentParseState.Resolving(diagnostics)
        // Bare magnets opt in through settings. The cache client must still reject private metadata.
        if (canUsePublicCache(task) && diagnostics.elapsedMs >= 7_000 && !task.cacheAttempted
        ) {
            task.cacheAttempted = true
            val activeNetwork = binding?.activeNetwork
            val aliases = task.aliases
            task.cacheJob = scope.launch {
                val bytes = cache.fetch(TorrentPrivacy.PUBLIC, aliases) ?: return@launch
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
            task.privateMagnetTrackers.isNullOrEmpty() && blockReason(task.record.torrentId) == null

    private fun failParse(task: Task, code: String, hint: String) {
        if (task.parse.state.value !is TorrentParseState.Resolving) return
        task.deferredMetadata = null
        task.cacheJob?.cancel()
        task.parse.state.value = TorrentParseState.Failed(EngineError(code, hint), diagnostics(task).copy(hint = hint))
    }

    private fun diagnostics(task: Task?) = ParseDiagnostics(
        task?.parseStartedNs?.let { (System.nanoTime() - it) / 1_000_000 } ?: 0,
        if (started) native.dhtNodes() else null, task?.trackerSuccesses ?: 0, task?.trackerFailures ?: 0,
        task?.status?.listPeers() ?: 0, task?.fromCache ?: false,
        connectedPeers = task?.status?.numPeers() ?: 0,
    )

    private suspend fun evictTemporary() {
        val cap = settings?.tempStreamMaxBytes ?: return
        val usage = repo.observeTorrents().first().filter {
            it.retention == RetentionIntent.EPHEMERAL && it.lifecycle == TorrentLifecycle.READY
        }.mapNotNull { record ->
            try {
                record to storage.taskPayloadUsage(record.storageIdentity()).allocatedBytes
            } catch (_: IOException) {
                null
            }
        }
        var total = usage.sumOf { it.second }
        for ((record, bytes) in usage.sortedBy { recentAccess[it.first.torrentId] ?: it.first.lastAccessAt }) {
            if (total <= cap) break
            val id = record.torrentId
            if (bytes == 0L || id in cleanup || tasks[id]?.watchers?.isNotEmpty() == true ||
                refs.values.any { it.ref.file.torrentId == id }
            ) continue
            requestCleanup(id, forget = false)
            total -= bytes
        }
    }

    private fun publishCards() {
        mutableCards.value = records.map { record ->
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
            )
        }
        val requested = tasks.values.filter {
            !it.deleteRequested && !it.removalPosted && it.record.retention == RetentionIntent.PINNED &&
                it.record.userRunIntent == UserRunIntent.RUN && !it.downloadFinished()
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

    private data class ParseRequest(val aliases: List<TorrentHashAlias>, val explicitTrackers: List<String>, val bytes: ByteArray?)
    private class ParseWatch {
        val state = MutableStateFlow<TorrentParseState>(
            TorrentParseState.Resolving(ParseDiagnostics(0, null, 0, 0, 0)),
        )
        @Volatile var verified = emptyList<TorrentHashAlias>()
    }
    private data class NativeFile(val layout: TorrentFileLayout, val offset: Long)
    private data class NetworkBinding(
        val allowed: Boolean, val upload: Int, val download: Int, val activeNetwork: Network?,
    )
    private data class MetadataReplacement(val bytes: ByteArray, val fromCache: Boolean)
    private data class Reference(
        val ref: TorrentReadRef,
        val preview: Boolean,
        val revoke: () -> Unit,
        val playback: Boolean,
        var seek: Long = 0,
    )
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
        var images = emptyList<TorrentFileLayout>()
        var fileProgress = LongArray(0)
        var fileProgressExact = LongArray(0)
        var pieceLength = 0
        var pieceCount = 0
        var totalEngineBytes = 0L
        var selected = emptySet<Int>()
        var baseline: Set<Int>? = null
        var focused = false
        var sequential = false
        var scheduler: PieceScheduler? = null
        var status: TorrentStatus? = null
        var running = false
        var parse = ParseWatch()
        val watchers = mutableSetOf<Long>()
        var resumeAfterMetadata = false
        var parseStartedNs = System.nanoTime()
        var trackerSuccesses = 0
        var trackerFailures = 0
        var fromCache = false
        var cacheAttempted = false
        var cacheJob: Job? = null
        var privateMagnetTrackers: List<String>? = null
        var deferredMetadata: ByteArray? = null
        var replacement: MetadataReplacement? = null
        var conflictPeer: Task? = null
        var resumePending = false
        var resumeDirty = false
        var snapshotSavedSelectedBytes = 0L
        var snapshotPendingSelection = emptySet<Int>()
        var snapshotPendingSelectedBytes = 0L
        var lastSnapshotRequestMs = 0L
        var lastProgressRefreshMs = 0L
        var deleteRequested = false
        var removalPosted = false
        var removalConfirmed = false

        fun wantsMetadata() = watchers.isNotEmpty() || (resumeAfterMetadata && record.userRunIntent == UserRunIntent.RUN)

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

    private companion object {
        val privacyFlags = TorrentFlags.DISABLE_DHT.or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX)
        const val SNAPSHOT_INTERVAL_MS = 10_000L
        val coverExtensions = setOf("jpg", "jpeg", "png", "webp")
        val companionExtensions = coverExtensions + setOf("gif", "bmp", "srt", "ass", "ssa", "vtt", "sub", "sup")
        val videoExtensions = setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "ts", "m2ts", "flv", "webm", "m4v",
            "mpg", "mpeg", "vob", "3gp", "ogv", "rm", "rmvb", "mxf", "asf",
        )
        fun extension(file: TorrentFileLayout) = file.relativePath.substringAfterLast('.', "").lowercase()
        fun time() = System.currentTimeMillis()
        fun rate(kbps: Int?) = ((kbps ?: 0).toLong() * 1_000 / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
