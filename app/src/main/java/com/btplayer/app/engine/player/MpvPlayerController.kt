package com.btplayer.app.engine.player

import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Surface
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleRenderStyle
import com.btplayer.app.engine.bt.CompletedPayload
import com.btplayer.app.engine.bt.FilePieceSnapshot
import com.btplayer.app.engine.bt.PieceUnavailable
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.buildDualTrackPlan
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.data.db.PlaybackHistoryEntity
import com.btplayer.app.data.db.TorrentRepository
import com.btplayer.app.data.settings.AppSettingsStore
import com.btplayer.app.data.storage.AtomicSnapshot
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.domain.PlaybackSessionController
import com.btplayer.app.domain.PlaybackState
import com.btplayer.app.domain.PlaybackWaitingReason
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.stream.PlaybackTicket
import com.btplayer.app.engine.stream.OnlineHlsTicket
import com.btplayer.app.data.settings.ProxyMode
import com.btplayer.app.engine.source.OnlineSource
import com.btplayer.app.engine.source.onlineCoverValue
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.engine.stream.StaleCommittedReadMode
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class AspectMode { FIT, FILL, STRETCH, RATIO_16_9, RATIO_4_3 }
enum class PlaybackEngine { LIBMPV_HARDWARE, LIBMPV_SOFTWARE, ANDROID_MEDIA_PLAYER }

class MpvPlayerController internal constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val streams: LocalRangeServer,
    private val coordinator: TorrentCoordinator,
    private val repository: TorrentRepository,
    private val storage: StorageManager,
    private val subtitles: SubtitleCharsetHelper,
    private val settings: AppSettingsStore,
    private val snapshots: AtomicSnapshot,
    private val sourceNetwork: NetworkStack,
) : PlaybackSessionController {
    private val app = context.applicationContext
    private val mutex = Mutex()
    private var onlineOpen: Job? = null
    private val mutableState = MutableStateFlow(PlaybackState())
    override val state = mutableState.asStateFlow()
    private val mutableTracks = MutableStateFlow<List<SubtitleTrackInfo>>(emptyList())
    val tracks = mutableTracks.asStateFlow()
    private val mutableEngine = MutableStateFlow<PlaybackEngine?>(null)
    val activeEngine = mutableEngine.asStateFlow()
    private val mutableSubtitleText = MutableStateFlow<String?>(null)
    val subtitleText = mutableSubtitleText.asStateFlow()
    private val mutablePlatformVideoAspect = MutableStateFlow<Float?>(null)
    internal val platformVideoAspect = mutablePlatformVideoAspect.asStateFlow()
    private val mutableAspect = MutableStateFlow(AspectMode.FIT)
    val aspectMode = mutableAspect.asStateFlow()

    private var media: Media? = null
    private var activeHost: Any? = null
    private var surface: Surface? = null
    private var surfaceGeneration = -1L
    private var surfaceSize: Pair<Int, Int>? = null
    private var subtitleAppearance = SubtitleAppearance().renderStyle()
    private val mutableSurfaceEpoch = MutableStateFlow(0L)
    internal val surfaceEpoch = mutableSurfaceEpoch.asStateFlow()
    private var monitor: Job? = null
    private var backend: PlaybackBackend? = null
    private var openedAt = 0L
    private var lastWrite = 0L
    private var lastTrackPoll = 0L
    private var userPaused = false
    private var focusPaused = false
    private var hasFocus = false
    private var seeking = 0L
    private var speed = 1f
    private val mutableSubtitleSettings = MutableStateFlow(SubtitleSettings())
    internal val subtitleSettings = mutableSubtitleSettings.asStateFlow()
    private var selectedSubtitle: SubtitleChoice? = null

    private val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
    private val audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(audioAttributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change ->
            scope.launch {
                operation {
                    if (media == null) return@operation
                    DiagnosticLog.i("BtPlayer", "Audio focus change=$change userPaused=$userPaused")
                    when (change) {
                        AudioManager.AUDIOFOCUS_GAIN -> {
                            hasFocus = true
                            focusPaused = false
                        }
                        AudioManager.AUDIOFOCUS_LOSS -> {
                            hasFocus = false
                            focusPaused = true
                            userPaused = true
                            audio.abandonAudioFocusRequest(focusRequest())
                        }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> focusPaused = true
                    }
                    backend?.pause(userPaused || focusPaused)
                    media?.let { postDualTrackPlan(it, force = true) }
                    if (userPaused || focusPaused) {
                        refresh()
                        saveProgress(force = true)
                    }
                }
            }
        }, Handler(Looper.getMainLooper()))
        .build()

    private fun focusRequest(): AudioFocusRequest = focus

    override suspend fun open(target: PlaybackTarget, resumeAtMs: Long) = openInternal(target, resumeAtMs)

    internal suspend fun openForHost(
        host: Any, target: PlaybackTarget, resumeAtMs: Long, paused: Boolean, picker: OnlineVideoPicker,
    ) = openInternal(target, resumeAtMs, host, paused, picker)

    // For BT playback Media.title is the selected file's basename, even when streaming over HTTP.
    internal suspend fun torrentFileName(host: Any, target: PlaybackTarget.Torrent): String? = operation {
        media?.takeIf { activeHost === host && it.target == target }?.title
    }

    private suspend fun openInternal(
        target: PlaybackTarget,
        resumeAtMs: Long,
        host: Any? = null,
        paused: Boolean = false,
        picker: OnlineVideoPicker? = null,
    ) = operation {
        require(resumeAtMs >= 0)
        closeMedia(save = true)
        speed = 1f
        mutableAspect.value = AspectMode.FIT
        if (activeHost !== host) {
            surface = null
            surfaceGeneration = -1L
            surfaceSize = null
        }
        activeHost = host
        DiagnosticLog.i("BtPlayer", "Opening target=${target.javaClass.simpleName} paused=$paused")
        mutableState.value = PlaybackState(PlaybackPhase.OPENING, target, resumeAtMs)
        userPaused = paused
        focusPaused = false
        seeking = 0
        try {
            val item = when (target) {
                is PlaybackTarget.Torrent -> {
                    val record = repository.find(target.file.torrentId)
                        ?: throw PlaybackFailure("BT_TASK", "找不到 BT 任务")
                    val file = repository.files(target.file.torrentId).firstOrNull {
                        it.fileIndex == target.file.fileIndex && !it.isPadding
                    } ?: throw PlaybackFailure("BT_FILE", "找不到 BT 视频文件")
                    val title = file.relativePath.substringAfterLast('/')
                    var completed: CompletedPayload? = null
                    completed = coordinator.acquireCompletedPayload(target.file, playback = true) {
                        scope.launch {
                            operation {
                                val current = completed
                                if (current != null && media?.completedPayload === current) {
                                    fail(PlaybackFailure("BT_PAYLOAD_REVOKED", "下载文件正在清理，播放已停止"))
                                }
                            }
                        }
                    }
                    val local = completed
                    if (local != null) {
                        DiagnosticLog.i("BtPlayer", "Playing verified BT payload from disk")
                        Media(target, MediaInput.LocalFile(local.file), title, record.coverPath, null, resumeAtMs,
                            completedPayload = local, torrentSizeBytes = file.sizeBytes)
                    } else {
                        val duration = if (resumeAtMs > 0L) repository.findHistory(target.mediaKey.encoded)?.durationMs else null
                        val ticket = streams.issueMpvTicket(target.file)
                        Media(target, MediaInput.Http(ticket.url), title, record.coverPath, ticket, resumeAtMs,
                            duration = duration, torrentSizeBytes = file.sizeBytes)
                    }
                }
                is PlaybackTarget.Online -> {
                    // Resolve outside the playback lock so surface changes and closing stay responsive.
                    onlineOpen = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        resolveOnline(target, resumeAtMs, picker)
                    }
                    onlineOpen?.start()
                    return@operation
                }
                is PlaybackTarget.Local -> {
                    require(target.uri.scheme == "content" || target.uri.scheme == "file")
                    Media(target, MediaInput.Local(target.uri), displayName(target.uri) ?: "本地视频", null, null, resumeAtMs)
                }
            }
            media = item
            restoreSubtitleSettings(item)
            if (target is PlaybackTarget.Torrent) {
                item.pieceBytes = try {
                    repository.find(target.file.torrentId)?.pieceLength?.toLong()?.takeIf { it > 0 } ?: 0L
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    0L
                }
                item.cachedRangeJob = scope.launch {
                    try {
                        coordinator.observeFileCachedRanges(target.file).collect { ranges ->
                            operation {
                                if (media === item) {
                                    item.cachedBytes = ranges
                                    item.pieceSnapshotDirty = true
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        DiagnosticLog.i("BtSeek", "Cached ranges unavailable · ${DiagnosticLog.errorSummary(error)}")
                    }
                }
            }
            item.ticket?.let { streams.updatePlaybackDemand(it.playbackSessionId, seeking, playbackBitrate(item), probing = true) }
            hintPlaybackSeek(item)
            lastWrite = 0L
            saveProgress(force = true)
            startBackend(item)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { closeMedia(save = false) }
            throw cancelled
        } catch (failure: Exception) {
            fail(failure)
        }
    }

    private suspend fun resolveOnline(
        target: PlaybackTarget.Online, resumeAtMs: Long, picker: OnlineVideoPicker?,
    ) {
        val request = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[Job])
        var pending: OnlineHlsTicket? = null
        try {
            val (template, hosts) = settings.onlineSource.first()
            val source = OnlineSource.parse(template, hosts)
            if (source == null || source.host != target.mediaKey.host) {
                throw PlaybackFailure("ONLINE_SOURCE", "请在番号结果页设置来源 ${target.mediaKey.host} 后重试")
            }
            var position = resumeAtMs
            val url = source.resolve(
                sourceNetwork, target.mediaKey,
                choose = { labels ->
                    val choice = picker?.select(labels, resumeAtMs)
                        ?: throw PlaybackFailure("ONLINE_CHOICE", "此页面需要手动选片")
                    position = choice.positionMs
                    choice.index
                },
                verify = { challenge ->
                    val config = settings.settings.first()
                    if (config.proxyMode != ProxyMode.DIRECT || config.dohEnabled) {
                        throw PlaybackFailure("ONLINE_ROUTE", "验证网页无法使用当前应用代理或 DoH 设置，已停止加载")
                    }
                    try {
                        picker?.verify(challenge) ?: throw IOException()
                    } catch (_: IOException) {
                        throw PlaybackFailure("ONLINE_VERIFY", "无法完成网页验证，请检查来源或更新系统 WebView")
                    }
                },
            )
            val ticket = streams.issueOnlineTicket(sourceNetwork, source.host, url, source.hosts)
            pending = ticket
            operation {
                if (onlineOpen !== request) return@operation
                val item = Media(target, MediaInput.Http(ticket.url), target.title, onlineCoverValue(target.cover),
                    null, position, onlineTicket = ticket)
                media = item
                pending = null
                restoreSubtitleSettings(item)
                lastWrite = 0L
                startBackend(item)
                onlineOpen = null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            operation {
                if (onlineOpen === request) {
                    onlineOpen = null
                    fail(failure as? PlaybackFailure ?: PlaybackFailure("ONLINE_OPEN",
                        "无法获取点播内容，请检查来源、允许的域名和 HLS 格式"))
                }
            }
        } finally {
            pending?.close()
        }
    }

    override suspend fun attachSurface(surface: Surface, generation: Long) = attachHostSurface(null, surface, generation)

    internal suspend fun attachHostSurface(host: Any?, surface: Surface, generation: Long): Unit = operation {
        if (activeHost !== host || generation <= surfaceGeneration || !surface.isValid) return@operation
        if (backend != null) suspendSurfacePlayback()
        surfaceGeneration = generation
        surfaceSize = null
        this.surface = surface
        DiagnosticLog.i("BtPlayer", "Surface attached generation=$generation")
        media?.let { startBackendOrFail(it) }
        Unit
    }

    internal suspend fun resizeHostSurface(host: Any, generation: Long, width: Int, height: Int): Unit = operation {
        if (activeHost !== host || generation != surfaceGeneration || surface == null || width <= 0 || height <= 0) return@operation
        surfaceSize = width to height
        DiagnosticLog.i("BtPlayer", "Surface size generation=$generation width=$width height=$height")
        (backend as? MpvBackend)?.resizeSurface(width, height)
    }

    override suspend fun detachSurface(generation: Long) = detachHostSurface(null, generation)

    internal suspend fun detachHostSurface(host: Any?, generation: Long) = operation {
        if (activeHost !== host || generation != surfaceGeneration || surface == null) return@operation
        DiagnosticLog.i("BtPlayer", "Surface detached generation=$generation")
        surface = null
        surfaceSize = null
        suspendSurfacePlayback()
    }

    private suspend fun suspendSurfacePlayback() {
        // MediaPlayer must stop rendering to the lost Surface before any subtitle or history I/O.
        val platform = backend is PlatformPlaybackBackend
        try {
            if (!platform) checkpoint()
        } finally {
            closeBackend(capturePlatformProgress = platform)
            abandonFocus()
            if (media != null && mutableState.value.phase !in setOf(PlaybackPhase.FAILED, PlaybackPhase.ENDED)) {
                mutableState.value = mutableState.value.copy(phase = PlaybackPhase.PAUSED)
            }
        }
        if (platform) saveProgress(force = true)
    }

    private fun rememberPlatformProgress(progress: BackendSnapshot) {
        val item = media ?: return
        item.position = progress.positionMs
        item.duration = progress.durationMs ?: item.duration
        val state = mutableState.value
        mutableState.value = state.copy(
            positionMs = item.position,
            durationMs = item.duration,
            phase = if (progress.ended) PlaybackPhase.ENDED else state.phase,
        )
    }

    override suspend fun setPaused(paused: Boolean) = operation {
        val item = media ?: return@operation
        userPaused = paused
        if (paused) abandonFocus() else requestFocus()
        DiagnosticLog.i("BtPlayer", "User pause=$paused focusPaused=$focusPaused")
        postDualTrackPlan(item, force = true)
        (item.target as? PlaybackTarget.Torrent)?.let { t ->
            coordinator.reportPlaybackMetrics(t.file, paused = userPaused || focusPaused,
                continuousPlayableMs = item.lastPlayableResult?.playableMs, blockedOnMissingPiece = false,
                verifiedToEnd = item.lastPlayableResult?.coversEnd(item.position, item.duration) == true,
            )
        }
        if (!paused && mutableState.value.phase == PlaybackPhase.ENDED) {
            val resumeAt = item.duration?.let { d -> if (d > 0 && item.position >= d - 2_000L) 0L else item.position }
                ?: item.position
            recoverPlaybackAt(item, resumeAt)
            return@operation
        }
        try {
            backend?.pause(paused || focusPaused)
            refresh()
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Pause command failed · ${DiagnosticLog.errorSummary(error)}")
            if (!paused) recoverPlaybackAt(item, item.position)
        }
        if (paused) saveProgress(force = true)
    }

    override suspend fun seekTo(positionMs: Long) = operation {
        val item = media ?: return@operation
        val position = positionMs.coerceIn(0, mutableState.value.durationMs ?: Long.MAX_VALUE)
        item.position = position
        item.retries = StreamRetries()
        item.interrupted = false
        // Invalidate continuous playable & waiting reason immediately on seek.
        item.lastPlayableResult = null
        item.awaitingSeekKeyframe = true
        val generation = ++seeking
        if (item.target is PlaybackTarget.Torrent) {
            val mode = if (item.ticket != null && backend is MpvBackend) committedReadMode() else StaleCommittedReadMode.OFF
            item.seekTrace = SeekTrace(generation, position, SystemClock.elapsedRealtime(), mode)
            DiagnosticLog.i("BtSeek", "Seek generation=$generation targetMs=$position")
        }
        item.ticket?.let {
            val hint = seekHint(item)
            val retainedOffset = streams.publishPlaybackDemand(
                it.playbackSessionId, generation, playbackBitrate(item), probing = false, seekOffset = hint?.offset,
            )
            // The keyframe has already been sent. The range reader and scheduler must
            // both keep the waiter at the first missing byte, not reprioritize the keyframe.
            val readHint = retainedOffset?.let { offset -> SeekHint(offset, indexed = false) } ?: hint
            // Must be posted before backend.seek: the coordinator mailbox is FIFO, so the hint is processed before
            // mpv's next GET can create a real read window that a same-generation hint would clear.
            postPlaybackSeek(item, generation, position, readHint)
            postDualTrackPlan(item, force = true, targetPosMs = position, generationOverride = generation)
        }
        val current = backend
        if (current != null) {
            try {
                current.seek(position)
            } catch (error: IOException) {
                DiagnosticLog.w("BtSeek", "Seek command failed, recovering at targetMs=$position · ${DiagnosticLog.errorSummary(error)}")
                recoverPlaybackAt(item, position)
                return@operation
            }
        }
        mutableState.value = mutableState.value.copy(
            positionMs = position,
            continuousPlayableMs = null,
            waitingReason = null,
        )
    }

    private suspend fun recoverPlaybackAt(item: Media, positionMs: Long) {
        item.position = positionMs
        val current = backend
        val ticket = item.ticket
        if (current is MpvBackend && ticket != null) {
            try {
                reopenStream(item, current, positionMs)
                return
            } catch (error: IOException) {
                DiagnosticLog.w("BtPlayer", "In-place reopen failed, restarting backend · ${DiagnosticLog.errorSummary(error)}")
            }
        }
        closeBackend()
        startBackendOrFail(item)
    }

    private suspend fun reopenStream(item: Media, current: MpvBackend, target: Long, retry: Boolean = false) {
        val url = streams.nextPlaybackUrl(requireNotNull(item.ticket))
        item.backendEpoch++
        item.input = MediaInput.Http(url)
        if (!current.subtitlesHidden) item.secondaryRestore.capture(current.secondary)
        current.reopenForSeek(url, target, if (item.loaded) item.subtitles.tracks.map { it.file } else emptyList(), retry)
        item.position = target
        item.retries.started()
        item.interrupted = false
        item.reopenStartedMs = SystemClock.elapsedRealtime()
        item.subtitleReady.value = false
        postDualTrackPlan(item, force = true, targetPosMs = target)
        mutableState.value = mutableState.value.copy(phase = waitingPhase(), positionMs = target, error = null)
    }

    private fun waitingPhase() =
        if (userPaused || focusPaused) PlaybackPhase.PAUSED else PlaybackPhase.BUFFERING

    private suspend fun committedReadMode(): StaleCommittedReadMode {
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return STALE_COMMITTED_READ_MODE
        return withContext(Dispatchers.IO) {
            try {
                val file = File(app.filesDir, "stale_committed_read_mode")
                if (file.length() !in 1..16) STALE_COMMITTED_READ_MODE
                else StaleCommittedReadMode.entries.firstOrNull { it.name.equals(file.readText().trim(), true) }
                    ?: STALE_COMMITTED_READ_MODE
            } catch (_: IOException) {
                STALE_COMMITTED_READ_MODE
            }
        }
    }

    private class SeekHint(val offset: Long, val indexed: Boolean)

    /**
     * Byte offset the next read is expected at: the container keyframe when indexed, otherwise the observed
     * time/byte mapping. Null when neither the duration nor any sample is known (no hint is better than piece 0).
     */
    private fun seekHint(item: Media): SeekHint? {
        val size = item.torrentSizeBytes ?: return null
        val indexed = item.byteTime.keyframeAt(item.position)
        val offset = when {
            indexed != null -> indexed.offset
            item.position <= 0L -> 0L
            else -> item.byteTime.offsetAt(item.position, size, item.duration)
        } ?: return null
        if (item.seekTrace != null) {
            DiagnosticLog.i("BtSeek", "Hint generation=$seeking offset=$offset indexed=${indexed != null}")
        }
        return SeekHint(offset, indexed != null)
    }

    private suspend fun hintPlaybackSeek(item: Media) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        val hint = seekHint(item) ?: return
        coordinator.hintPlaybackSeek(target.file, hint.offset, seeking, indexedKeyframe = hint.indexed)
    }

    /** Non-suspending trace + hint for a user seek; see [TorrentCoordinator.postPlaybackSeek]. */
    private fun postPlaybackSeek(item: Media, generation: Long, targetMs: Long, hint: SeekHint?) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        try {
            coordinator.postPlaybackSeek(target.file, generation, targetMs, hint?.offset, hint?.indexed ?: false)
        } catch (error: Exception) {
            DiagnosticLog.i("BtSeek", "Seek hint not posted · ${DiagnosticLog.errorSummary(error)}")
        }
    }

    private fun postDualTrackPlan(
        item: Media,
        force: Boolean = false,
        targetPosMs: Long = item.position,
        generationOverride: Long = seeking,
    ) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        if (item.ticket == null) return
        val index = item.mediaIndex ?: return
        val snapshot = item.pieceSnapshot ?: return
        val paused = userPaused || focusPaused
        val now = SystemClock.elapsedRealtime()
        if (!force && paused == item.lastPlanPaused &&
            kotlin.math.abs(targetPosMs - item.lastPlanPosMs) < 1_000L &&
            now - item.lastPlanSentMs < 1_000L
        ) return
        val plan = buildDualTrackPlan(
            mediaIndex = index,
            fileOffset = snapshot.fileOffset,
            fileSize = snapshot.fileSize,
            pieceLength = snapshot.pieceLength,
            positionMs = targetPosMs,
            generation = generationOverride,
            epoch = item.backendEpoch,
            audioTrackId = item.selectedAudioTrackId,
            audioTrackOrdinal = item.selectedAudioTrackOrdinal,
            audioConfirmed = item.audioTrackConfirmed,
            paused = paused,
        )
        item.lastPlanPosMs = targetPosMs
        item.lastPlanSentMs = now
        item.lastPlanPaused = paused
        coordinator.postPlaybackPlan(target.file, generationOverride, item.backendEpoch, plan)
    }

    private fun refreshPieceSnapshotIfNeeded(item: Media, now: Long) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        if (item.ticket == null) return
        if (item.pieceSnapshotJob?.isActive == true) return
        val stale = item.pieceSnapshot == null || item.pieceSnapshotDirty || now - item.lastPieceSnapshotMs >= 1_000L
        if (!stale) return
        item.pieceSnapshotDirty = false
        item.lastPieceSnapshotMs = now
        item.pieceSnapshotJob = scope.launch(Dispatchers.IO) {
            val snap = try {
                coordinator.filePieceBitmapSnapshot(target.file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (snap != null) {
                operation {
                    if (media === item) {
                        val firstTime = item.pieceSnapshot == null
                        item.pieceSnapshot = snap
                        if (firstTime) postDualTrackPlan(item, force = true)
                    }
                }
            }
        }
    }

    private fun playbackBitrate(item: Media): Long? {
        val bytes = item.torrentSizeBytes ?: return null
        val durationMs = item.duration?.takeIf { it > 0 } ?: return null
        return (bytes * 8_000.0 / durationMs).toLong().takeIf { it > 0 }
    }

    suspend fun setSpeed(speed: Float) = operation {
        require(speed.isFinite() && speed in 0.25f..4f)
        this.speed = speed
        applyOptions()
    }

    internal suspend fun setSubtitleAppearance(host: Any, appearance: SubtitleRenderStyle) = operation {
        if (host !== activeHost) return@operation
        subtitleAppearance = appearance
        (backend as? MpvBackend)?.setSubtitleAppearance(appearance)
    }

    suspend fun setAspectMode(mode: AspectMode) = operation {
        mutableAspect.value = mode
        applyOptions()
    }

    suspend fun setSubtitleDelayMs(delayMs: Long) = updateSubtitleDelayMs(null) { delayMs }

    internal suspend fun updateSubtitleDelayMs(host: Any?, change: (Long) -> Long) = operation {
        if (host != null && host !== activeHost) return@operation
        // Several taps can queue before the UI receives the first new value.
        val current = subtitleSettings.value
        val next = change(current.delayMs).coerceIn(-60_000L, 60_000L)
        updateSubtitleSettings(current.copy(delayMs = next))
        applyOptions()
    }

    suspend fun setSubtitleScale(scale: Float) = operation {
        require(scale.isFinite())
        updateSubtitleSettings(subtitleSettings.value.copy(scale = scale.coerceIn(0.6f, 1.8f)))
        applyOptions()
    }

    private suspend fun subtitleDirectory(target: PlaybackTarget): File = when (target) {
        is PlaybackTarget.Torrent -> {
            val identity = repository.find(target.file.torrentId)?.storageIdentity()
                ?: throw IOException("Task is unavailable")
            storage.subtitleDirectory(identity, target.file.fileIndex)
        }
        else -> storage.subtitleDirectory(target.mediaKey)
    }

    // A missing document, cleared cache or unavailable storage must never prevent playback.
    private suspend fun <T> subtitleIo(block: suspend () -> T): T? = try {
        withContext(Dispatchers.IO) { block() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        DiagnosticLog.w("BtPlayer", "Subtitle memory unavailable")
        null
    }

    private suspend fun restoreSubtitleSettings(item: Media) {
        val directory = subtitleIo { subtitleDirectory(item.target) } ?: return
        val memory = SubtitleMemory(directory, snapshots)
        item.memory = memory
        val saved = subtitleIo { memory.read() } ?: return
        mutableSubtitleSettings.value = saved
        when (val choice = saved.choice) {
            SavedSubtitle.Off -> selectedSubtitle = SubtitleChoice(null)
            is SavedSubtitle.Imported -> {
                val file = subtitleIo {
                    val (original, source) = memory.original(choice)
                    val origin = memory.downloadedArchive(choice) ?: original
                    val draft = SubtitleDraft(item.subtitles, Uri.fromFile(origin), source, null, subtitles)
                    val decoded = draft.decode(choice.encoding)
                    item.subtitles.install(draft, choice.encoding, decoded, directory, subtitles) {}
                        .also {
                            val track = item.subtitles.tracks.single()
                            track.cachedSource = original
                            track.downloadId = choice.downloadId
                        }
                }
                if (file != null) selectedSubtitle = SubtitleChoice(null, file)
            }
            else -> Unit // Embedded tracks and BT file indices are resolved when available.
        }
    }

    private fun updateSubtitleSettings(value: SubtitleSettings) {
        val item = media ?: return
        if (subtitleSettings.value == value) return
        mutableSubtitleSettings.value = value
        item.settingsDirty = true
        item.subtitleSaveJob?.cancel()
        item.subtitleSaveJob = scope.launch {
            delay(300)
            operation { if (media === item) flushSubtitleSettings(item) }
        }
    }

    private suspend fun flushSubtitleSettings(item: Media) {
        if (!item.settingsDirty) return
        val memory = item.memory ?: return
        val value = subtitleSettings.value
        if (subtitleIo { memory.write(value) } != null) item.settingsDirty = false
    }

    internal suspend fun resetSubtitleSettings() = operation {
        val item = media ?: return@operation
        updateSubtitleSettings(SubtitleSettings())
        item.hiddenSubtitles = null
        applyOptions()
        selectedSubtitle = null
        item.secondaryRestore.requestReset()
        backend?.let { applyPendingSubtitleReset(item, it) }
    }

    private suspend fun applyPendingSubtitleReset(item: Media, current: PlaybackBackend) {
        if (!item.secondaryRestore.takeResetIfReady(item.subtitleReady.value)) return
        try {
            if (current is MpvBackend && current.secondary != null) {
                current.selectSecondary(null, item.secondaryPosition)
            }
            // A later manual choice or import while the surface was absent wins.
            if (selectedSubtitle != null) return
            val available = current.externalSubtitles()
            for (candidate in item.btCandidates) {
                if (!candidate.shouldSelect(null)) continue
                val file = item.subtitles.tracks.firstOrNull { it.btFile == candidate.file }?.file ?: continue
                val id = available.entries.firstOrNull { it.value == file }?.key ?: continue
                selectedSubtitle = SubtitleChoice(id, file, candidate.rank)
                break
            }
            current.selectSubtitle(selectedSubtitle?.id ?: item.defaultEmbedded)
            mutableTracks.value = current.displayTracks()
        } catch (_: IOException) {
            DiagnosticLog.w("BtPlayer", "Cannot restore automatic subtitle selection")
        }
    }

    private suspend fun PlaybackBackend.displayTracks(): List<SubtitleTrackInfo> {
        val raw = subtitleTracks()
        val tracks = if (this is MpvBackend && subtitlesHidden) raw.showSelection(null) else raw
        val imports = media?.subtitles?.tracks?.takeIf { it.isNotEmpty() } ?: return tracks
        val byName = imports.associateBy { it.file.name }
        return tracks.map { track ->
            val imported = if (track.isExternal) track.title?.let(byName::get) else null
            if (imported == null) track else track.copy(
                title = imported.entryName.substringAfterLast('/'), isBtCompanion = imported.btFile != null,
            )
        }
    }

    private fun startBtSubtitles(item: Media) {
        val torrent = item.target as? PlaybackTarget.Torrent ?: return
        val video = BtSubtitleTarget(torrent.file, srtOnly = backend is PlatformPlaybackBackend)
        // Keep the same watches across seeks and Surface changes. A backend fallback
        // changes the eligible formats and invalidates only the automatic ranks.
        if (item.btSubtitleTarget == video) return
        item.btSubtitleJob?.cancel()
        if (selectedSubtitle?.autoRank != null) selectedSubtitle = null
        item.btSubtitleTarget = video
        item.btSubtitleJob = scope.launch { watchBtSubtitles(item, video) }
    }

    private suspend fun watchBtSubtitles(item: Media, video: BtSubtitleTarget) {
        try {
            val files = repository.files(video.file.torrentId).map { it.layout() }
            val preference = settings.settings.first().btSubtitlePreference
            val remembered = subtitleSettings.value.choice as? SavedSubtitle.Bt
            val candidates = btSubtitleCandidates(video, files, preference, remembered)
            operation { item.btCandidates = candidates }
            completedBtSubtitles(candidates, coordinator::observeFileCachedRanges).collect { candidate ->
                try {
                    val source = coordinator.readBtSubtitle(candidate.file, subtitles)
                    val draft = SubtitleDraft(item.subtitles, Uri.EMPTY, source, null, subtitles, candidate.file)
                    val saved = subtitleSettings.value.choice as? SavedSubtitle.Bt
                    val encoding = saved?.takeIf { candidate.rememberedBy(it) }?.encoding ?: SubtitleEncoding.AUTO
                    val decoded = draft.decode(encoding)
                    if (subtitles.detectFormat(decoded.text) == null) return@collect
                    // A seek or Surface replacement may begin between decoding and taking the lock.
                    while (true) {
                        item.subtitleReady.first { it }
                        val done = operation {
                            if (media !== item) return@operation true
                            if (!item.subtitleReady.value) return@operation false
                            installSubtitle(item, draft, encoding, decoded, candidate)
                            true
                        }
                        if (done) break
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    DiagnosticLog.w("BtPlayer", "Skipping an unreadable BT subtitle")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DiagnosticLog.w("BtPlayer", "Cannot observe BT subtitles")
        }
    }

    suspend fun selectSubtitleTrack(trackId: Long?) {
        operation { applyPrimarySubtitle(trackId) }
    }

    private suspend fun applyPrimarySubtitle(trackId: Long?): Boolean {
        val item = media ?: return false
        val current = backend
        if (trackId != null && current == null) return false
        return try {
            val file = trackId?.let { current?.externalSubtitles()?.get(it) }
            current?.selectSubtitle(trackId)
            if (trackId == null) item.secondaryRestore.clear()
            val tracks = current?.displayTracks().orEmpty()
            rememberSelection(item, trackId, file, tracks)
            true
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Select subtitle failed · ${DiagnosticLog.errorSummary(error)}")
            false
        }
    }

    private fun rememberSelection(
        item: Media, trackId: Long?, file: File?, tracks: List<SubtitleTrackInfo>, hidden: HiddenSubtitles? = null,
    ) {
        val choice = when {
            trackId == null -> SavedSubtitle.Off
            file != null -> item.subtitles.tracks.firstOrNull { it.file == file }?.savedChoice()
            else -> rememberEmbedded(tracks, trackId)
        }
        selectedSubtitle = SubtitleChoice(trackId, file)
        updateSubtitleSettings(subtitleSettings.value.copy(choice = choice))
        mutableTracks.value = tracks
        item.hiddenSubtitles = hidden
    }

    private suspend fun toggleMpvVisibility(item: Media, current: MpvBackend): Boolean {
        val tracks = mutableTracks.value
        val files = current.activeSubtitleFiles
        val primary = tracks.firstOrNull { it.isSelected }
        val secondary = tracks.firstOrNull { it.isSecondary }
        val pair = if (current.subtitlesHidden) {
            item.hiddenSubtitles?.resolve(tracks, files) ?: return false
        } else {
            if (primary == null || (primary.isExternal && primary.trackId !in files) ||
                (secondary?.isExternal == true && secondary.trackId !in files)
            ) return false
            SubtitleSelection(primary.trackId, secondary?.trackId)
        }
        // Commit the UI and per-video memory even if the initiating composable is disposed.
        return withContext(NonCancellable) {
            if (!current.toggleVisibility(pair)) return@withContext false
            if (current.subtitlesHidden) {
                item.secondaryRestore.clear()
                val hidden = HiddenSubtitles(requireNotNull(primary), secondary, files)
                rememberSelection(item, null, null, tracks.showSelection(null), hidden)
            } else {
                rememberSelection(item, pair.primary, files[pair.primary], tracks.showSelection(pair))
            }
            true
        }
    }

    // Choose and apply both tracks under the same playback lock. A second tap or
    // a backend reopen must not interleave with restoring the pair.
    internal suspend fun toggleSubtitles(host: Any): Boolean = operation {
        val item = media ?: return@operation false
        val current = backend ?: return@operation false
        if (activeHost !== host || !item.loaded || item.reopenStartedMs != null) return@operation false
        try {
            // First activation, changed IDs, backend recreation and MediaPlayer use normal selection.
            if (current is MpvBackend && toggleMpvVisibility(item, current)) return@operation true
            val tracks = current.displayTracks()
            val primary = tracks.firstOrNull { it.isSelected }
            if (primary != null) {
                val hidden = HiddenSubtitles(primary, tracks.firstOrNull { it.isSecondary }, current.externalSubtitles())
                if (!applyPrimarySubtitle(null)) return@operation false
                item.hiddenSubtitles = hidden
            } else {
                val selection = tracks.tracksToEnable(item.hiddenSubtitles, current.externalSubtitles())
                    ?: return@operation false
                if (!applyPrimarySubtitle(selection.primary)) return@operation false
                if (current is MpvBackend && selection.secondary != null) {
                    current.selectSecondary(selection.secondary, item.secondaryPosition)
                    mutableTracks.value = current.displayTracks()
                }
            }
            true
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Toggle subtitles failed · ${DiagnosticLog.errorSummary(error)}")
            false
        }
    }

    internal suspend fun setSecondaryPosition(host: Any, percent: Int) = operation {
        val item = media ?: return@operation
        if (activeHost !== host) return@operation
        item.secondaryPosition = percent
        try {
            (backend as? MpvBackend)?.positionSecondary(percent)
        } catch (_: IOException) {
            DiagnosticLog.w("BtPlayer", "Cannot reposition secondary subtitle")
        }
    }

    internal suspend fun selectSecondarySubtitle(host: Any, id: Long?): Boolean = operation {
        val item = media ?: return@operation false
        val current = backend as? MpvBackend ?: return@operation false
        if (activeHost !== host || !item.loaded || item.reopenStartedMs != null) return@operation false
        if (current.subtitlesHidden && id != null) return@operation false
        try {
            current.selectSecondary(id, item.secondaryPosition)
            item.secondaryRestore.clear()
            mutableTracks.value = current.displayTracks()
            true
        } catch (_: IOException) {
            false
        }
    }

    override suspend fun loadSubtitle(uri: Uri) {
        val draft = prepareSubtitle(null, uri)
        applySubtitle(draft, draft.initialEncoding, draft.decode(draft.initialEncoding))
    }

    /** Read the original document, never a previously converted UTF-8 copy. No persistent URI grant. */
    internal suspend fun prepareSubtitle(
        host: Any?, uri: Uri? = null, trackId: Long? = null, downloadedFor: String? = null,
    ): SubtitleDraft {
        val (item, previous, srtOnly) = operation {
            val item = media ?: throw IOException("No playback session")
            if (host != null && activeHost !== host) throw IOException("Player changed")
            if (downloadedFor != null && item.target.mediaKey.encoded != downloadedFor) throw IOException("Player changed")
            // A downloaded archive has no single previous track. Resolve it after selecting an entry.
            val previous = if (downloadedFor != null && uri?.lastPathSegment?.endsWith(".zip", true) != true) {
                item.subtitles.tracks.firstOrNull { it.uri == uri }
                    ?: item.subtitles.tracks.firstOrNull { it.matchesRestoredDownload(uri) }
            } else trackId?.let { id ->
                val file = backend?.externalSubtitles()?.get(id)
                item.subtitles.tracks.firstOrNull { it.file == file } ?: throw IOException("Subtitle changed")
            }
            Triple(item, previous, backend is PlatformPlaybackBackend)
        }
        val session = item.subtitles
        previous?.btFile?.let { ref ->
            val source = coordinator.readBtSubtitle(ref, subtitles)
            return SubtitleDraft(session, previous.uri, source, previous, subtitles)
        }
        val original = if (downloadedFor == null && previous != null) previous.uri else requireNotNull(uri)
        require(original.scheme == "content" || original.scheme == "file")
        val source = withContext(Dispatchers.IO) {
            suspend fun readDocument(): SubtitleSource {
                val display = displayName(original) ?: throw FileNotFoundException("Subtitle name is unavailable")
                val name = when {
                    downloadedFor != null -> display.substringAfter('-')
                    previous != null && !display.endsWith(".zip", true) -> previous.entryName
                    else -> display
                }
                return app.contentResolver.openInputStream(original)?.use { input ->
                    subtitles.readSource(input, name, srtOnly, previous?.entryName)
                } ?: throw FileNotFoundException("Cannot read subtitle")
            }
            val memory = item.memory
            if (trackId != null && downloadedFor == null && previous != null && memory != null) {
                memory.readForEncoding(previous, srtOnly, ::readDocument)
            } else readDocument()
        }
        return operation {
            if (media?.subtitles !== session || (host != null && activeHost !== host)) throw IOException("Player changed")
            SubtitleDraft(session, original, source, previous, subtitles)
        }
    }

    /** Reopen the archive and validate every entry again without retaining other entries' contents. */
    internal suspend fun pickSubtitleEntry(host: Any, draft: SubtitleDraft, path: String): SubtitleDraft {
        require(path in draft.source.archiveEntries)
        val srtOnly = operation {
            if (activeHost !== host || media?.subtitles !== draft.session) throw IOException("Player changed")
            backend is PlatformPlaybackBackend
        }
        val source = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(draft.uri)?.use {
                subtitles.readSource(it, "archive.zip", srtOnly, path)
            } ?: throw IOException("Cannot reopen archive")
        }
        return operation {
            if (activeHost !== host || media?.subtitles !== draft.session) throw IOException("Player changed")
            SubtitleDraft(draft.session, draft.uri, source, draft.editing, subtitles)
        }
    }

    internal suspend fun applySubtitle(draft: SubtitleDraft, encoding: SubtitleEncoding, decoded: DecodedSubtitle) = operation {
        val item = media ?: throw IOException("No playback session")
        if (item.subtitles !== draft.session || item.reopenStartedMs != null) throw IOException("Player changed")
        installSubtitle(item, draft, encoding, decoded)
    }

    private suspend fun installSubtitle(
        item: Media,
        draft: SubtitleDraft,
        encoding: SubtitleEncoding,
        decoded: DecodedSubtitle,
        candidate: BtSubtitle? = null,
    ) {
        val saved = subtitleSettings.value.choice
        val select = candidate?.shouldSelect(selectedSubtitle, saved) ?: true
        val current = backend?.takeIf { item.loaded }
        // A new backend may already have restored this SRT from the previous one.
        if (candidate != null && current is PlatformPlaybackBackend) {
            val restored = item.subtitles.tracks.firstOrNull { it.btFile == candidate.file }
            if (restored != null) {
                val id = current.externalSubtitles().entries.firstOrNull { it.value == restored.file }?.key
                if (id == null) current.subtitle(restored.file, select = select)
                else if (select) current.selectSubtitle(id)
                if (select) selectedSubtitle = SubtitleChoice(id, restored.file, candidate.rank)
                mutableTracks.value = current.displayTracks()
                return
            }
        }
        val old = draft.replacing?.file
        val replaceId = if (old != null && current != null) {
            current.externalSubtitles().entries.firstOrNull { it.value == old }?.key
                ?: throw IOException("Subtitle track is no longer available")
        } else null
        if (backend is PlatformPlaybackBackend && !draft.source.name.endsWith(".srt", true)) {
            throw IOException("系统播放器支持 SRT 外挂字幕")
        }
        val directory = subtitleDirectory(item.target)
        // Commit the file and its track together. A failed import never enters the list replayed after a seek.
        withContext(NonCancellable) {
            val file = item.subtitles.install(draft, encoding, decoded, directory, subtitles) {
                current?.subtitle(it, replaceId, select)
            }
            if (select) {
                item.hiddenSubtitles = null
                val automatic = candidate?.takeUnless { it.rememberedBy(saved) }
                selectedSubtitle = SubtitleChoice(null, file, automatic?.rank)
            }
            if (candidate == null) {
                val track = item.subtitles.tracks.first { it.file == file }
                if (track.btFile == null) {
                    track.downloadId = draft.replacing?.downloadId
                    track.cachedSource = subtitleIo {
                        item.memory?.copySource(draft.source, draft.replacing?.cachedSource)
                    }
                }
                updateSubtitleSettings(subtitleSettings.value.copy(choice = track.savedChoice()))
            }
            if (current != null) {
                item.loadedSubtitles = item.subtitles.tracks.size
                mutableTracks.value = current.displayTracks()
            }
        }
    }

    /** Called by application visibility changes or the player host onStop. */
    suspend fun onAppBackgrounded() = pauseForBackground()

    internal suspend fun pauseForBackground(host: Any? = null) = operation {
        if ((media == null && onlineOpen == null) || (host != null && activeHost !== host)) return@operation
        DiagnosticLog.i("BtPlayer", "Pausing for background")
        userPaused = true
        try {
            backend?.pause(true)
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Background pause failed · ${DiagnosticLog.errorSummary(error)}")
        } finally {
            checkpoint()
            abandonFocus()
        }
    }

    override suspend fun close() = closeHost()

    internal suspend fun closeHost(host: Any? = null) = operation {
        if (host != null && activeHost !== host) return@operation
        DiagnosticLog.i("BtPlayer", "Closing host")
        try {
            closeMedia(save = true)
        } finally {
            activeHost = null
            surface = null
            surfaceGeneration = -1L
            surfaceSize = null
            mutableState.value = PlaybackState()
        }
    }

    private suspend fun startBackendOrFail(item: Media) {
        try {
            startBackend(item)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            fail(failure)
        }
    }

    private suspend fun startBackend(item: Media) {
        val window = surface?.takeIf { it.isValid } ?: run {
            DiagnosticLog.i("BtPlayer", "Waiting for valid surface generation=$surfaceGeneration")
            mutableState.value = mutableState.value.copy(phase = waitingPhase(), error = null)
            return
        }
        if (!userPaused) requestFocus()
        val native = NativeMpvBridge.load()
        val mode = item.preferredMode
        val videoOutput = VideoOutputTrace(surfaceGeneration, SystemClock.elapsedRealtime())
        if (native != null && mode != PlaybackEngine.ANDROID_MEDIA_PLAYER) {
            try {
                withContext(NonCancellable) {
                    backend = MpvBackend.open(
                        app, native, item.input, window, mode != PlaybackEngine.LIBMPV_SOFTWARE, item.position, videoOutput,
                    )
                }
                mutableEngine.value = mode
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LinkageError) {
                awaitNewSurface(item, PlaybackEngine.ANDROID_MEDIA_PLAYER, DiagnosticLog.errorSummary(failure))
                return
            } catch (failure: IOException) {
                val fallback = fallbackEngine(mode, item.ticket != null) ?: throw failure
                awaitNewSurface(item, fallback, DiagnosticLog.errorSummary(failure))
                return
            }
        } else {
            startPlatform(item, window, videoOutput)
        }
        item.loaded = false
        item.subtitleReady.value = false
        item.backendEpoch++
        startBtSubtitles(item)
        item.reopenStartedMs = null
        item.retries.started()
        item.interrupted = false
        item.loadedSubtitles = 0
        openedAt = SystemClock.elapsedRealtime()
        item.clock = PlaybackClock()
        lastTrackPoll = 0
        mutableState.value = mutableState.value.copy(phase = waitingPhase(), error = null)
        surfaceSize?.let { (width, height) -> (backend as? MpvBackend)?.resizeSurface(width, height) }
        (backend as? MpvBackend)?.setSubtitleAppearance(subtitleAppearance)
        applyOptions()
        backend?.pause(userPaused || focusPaused)
        postDualTrackPlan(item, force = true)
        monitor?.cancel()
        monitor = scope.launch {
            while (isActive) {
                delay(250)
                operation {
                    try {
                        refresh(allowRetry = true)
                        saveProgress(force = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        fail(failure)
                    }
                }
            }
        }
    }

    private suspend fun awaitNewSurface(
        item: Media,
        fallback: PlaybackEngine,
        reason: String,
        cancelMonitor: Boolean = true,
    ) {
        if (item.ticket != null && fallback == PlaybackEngine.ANDROID_MEDIA_PLAYER) throw streamUnsupported()
        DiagnosticLog.w("BtPlayer", "Fallback to $fallback on a fresh Surface · $reason")
        closeBackend(cancelMonitor)
        item.preferredMode = fallback
        surface = null
        surfaceSize = null
        mutableEngine.value = null
        mutableState.value = mutableState.value.copy(phase = waitingPhase(), error = null)
        // A failed EGL producer may have touched the current BufferQueue. Wait for a new SurfaceView.
        mutableSurfaceEpoch.value++
    }

    private fun streamUnsupported() = PlaybackFailure("BT_PLAYER", "当前播放器无法边下边播，请下载完成后重试")

    private suspend fun startPlatform(item: Media, window: Surface, videoOutput: VideoOutputTrace) {
        if (item.ticket != null) throw streamUnsupported()
        withContext(NonCancellable) {
            backend = PlatformPlaybackBackend.open(
                app, item.input, window, audioAttributes, item.position, videoOutput,
                onVideoAspect = { mutablePlatformVideoAspect.value = it },
                onSubtitle = { mutableSubtitleText.value = it?.let(::plainSubtitleText) },
            )
        }
        item.preferredMode = PlaybackEngine.ANDROID_MEDIA_PLAYER
        mutableEngine.value = item.preferredMode
    }

    private suspend fun refresh(allowRetry: Boolean = false) {
        val item = media ?: return
        val current = backend ?: return
        val progress = current.poll()
        if (item.reopenStartedMs != null && !progress.reopening && progress.loaded && !progress.failed) {
            item.reopenStartedMs = null
            lastTrackPoll = 0
        }
        if (progress.loaded && !progress.failed && !progress.reopening) {
            item.position = progress.positionMs
            val durationChanged = progress.durationMs != null && progress.durationMs != item.duration
            item.duration = progress.durationMs ?: item.duration
            if (durationChanged && item.loaded) {
                item.ticket?.let { streams.updatePlaybackDemand(it.playbackSessionId, seeking, playbackBitrate(item)) }
            }
            progress.title?.takeIf { item.target is PlaybackTarget.Local }?.let { item.title = it.take(240) }
            val raw = progress.streamPosition
            val size = item.torrentSizeBytes
            // Sample only while actually playing: a paused or ended stream position is not a (byte, time) pair.
            if (!progress.buffering && !progress.ended && !userPaused && !focusPaused && item.seekTrace == null &&
                raw != null && size != null && raw in 0 until size
            ) {
                item.byteTime.addSample(raw, item.position, item.duration)
            }
            if (progress.seekCompleted) item.seekTrace?.let {
                DiagnosticLog.i("BtSeek", "Playback ready generation=${it.generation} targetMs=${it.targetMs} " +
                    "positionMs=${item.position} latencyMs=${SystemClock.elapsedRealtime() - it.startedMs}")
                item.seekTrace = null
                item.awaitingSeekKeyframe = false
            }
            if (item.seekTrace?.let { SystemClock.elapsedRealtime() - it.startedMs > 45_000 } == true) {
                DiagnosticLog.i("BtSeek", "Seek completion not observed generation=${item.seekTrace?.generation}")
                item.seekTrace = null
                item.awaitingSeekKeyframe = false
            }
            // Detect audio track switch and immediately invalidate stale continuous playable & update dual plan.
            if (progress.audioTrackConfirmed &&
                (progress.selectedAudioTrackId != item.selectedAudioTrackId ||
                    progress.selectedAudioTrackOrdinal != item.selectedAudioTrackOrdinal ||
                    !item.audioTrackConfirmed)
            ) {
                item.selectedAudioTrackId = progress.selectedAudioTrackId
                item.selectedAudioTrackOrdinal = progress.selectedAudioTrackOrdinal
                item.audioTrackConfirmed = true
                item.lastPlayableResult = null
                postDualTrackPlan(item, force = true)
            }
            loadSeekIndex(item)
        }
        val ticket = item.ticket
        val trace = item.seekTrace
        val now = SystemClock.elapsedRealtime()
        if (ticket != null) {
            refreshPieceSnapshotIfNeeded(item, now)
            postDualTrackPlan(item, force = false)
        }
        if (allowRetry && current is MpvBackend && ticket != null && trace != null &&
            !progress.failed && !progress.ended && !progress.reopening && item.loaded &&
            streams.latestGetGeneration(ticket.playbackSessionId) < trace.generation &&
            streams.recoverCommittedSeek(ticket.playbackSessionId, trace.generation, progress.seekCompleted, trace.mode)
        ) {
            if (trace.mode == StaleCommittedReadMode.REOPEN) {
                try {
                    reopenStream(item, current, trace.targetMs)
                    DiagnosticLog.i("BtSeek", "Reopen for seek generation=${trace.generation} targetMs=${trace.targetMs}")
                    return
                } catch (error: IOException) {
                    DiagnosticLog.w("BtSeek", "Seek reopen command failed · ${DiagnosticLog.errorSummary(error)}")
                }
            }
        }
        // libmpv can emit a clean END_FILE when curl gives up after 503. Keep the decision
        // stable through user pause and backoff, even after the transport signal expires.
        val activeBlocked = ticket?.let { streams.activeBlockedPiece(it.playbackSessionId) }
        val waitingForPiece = ticket != null && item.clock.stalled(now, item.position) &&
            (activeBlocked != null || streams.waitingForPiece(ticket.playbackSessionId))
        if (progress.ended && ticket != null && !item.interrupted) {
            // A cross-piece seek can end at the rejected reconnect without a target GET.
            // Retry only that unfinished seek, keeping normal EOF and later seeks independent.
            val interruptedSeek = trace != null && trace.targetMs < (item.duration ?: Long.MAX_VALUE) &&
                streams.interruptedSeek(ticket.playbackSessionId, trace.generation)
            item.interrupted = interruptedSeek || interruptedEnd(
                item.position,
                item.duration,
                streams.recentReadFailure(ticket.playbackSessionId) || waitingForPiece,
            )
        }
        val problem = if (item.interrupted) PlaybackProblem.INTERRUPTED_STREAM
            else playbackProblem(progress, item.loaded, now - (item.reopenStartedMs ?: openedAt))
        if (problem != null) {
            if (!allowRetry) return
            val isMissingPieceWait = ticket != null &&
                (waitingForPiece || streams.recentReadFailure(ticket.playbackSessionId))
            if (ticket != null && current is MpvBackend &&
                shouldRetryStream(problem, progress.nativeError, streams.recentReadFailure(ticket.playbackSessionId), waitingForPiece)
            ) {
                mutableState.value = mutableState.value.copy(phase = waitingPhase())
                if (progress.failed || progress.ended) item.interrupted = true
                if (userPaused || focusPaused) return
                val retryAt = item.retries.schedule(now)
                    ?: if (isMissingPieceWait) {
                        // Missing BT pieces must stay BUFFERING on the current Surface, never falling back to MediaPlayer.
                        return
                    } else {
                        throw PlaybackFailure("BT_STREAM_WAIT", "未能读取视频数据，请检查下载进度或文件格式后重试")
                    }
                if (now < retryAt) return
                val target = item.seekTrace?.targetMs ?: item.position
                DiagnosticLog.i("BtPlayer", "Retry stream problem=$problem error=${progress.nativeError} targetMs=$target")
                reopenStream(item, current, target, retry = true)
                return
            }
            // Prohibit falling back to software/system MediaPlayer when waiting on missing BT pieces.
            if (isMissingPieceWait) {
                mutableState.value = mutableState.value.copy(phase = waitingPhase())
                return
            }
            val fallback = fallbackEngine(mutableEngine.value, ticket != null)
            if (fallback != null) {
                awaitNewSurface(item, fallback, "$problem error=${progress.nativeError}", cancelMonitor = false)
                return
            }
            throw PlaybackFailure("PLAYBACK_FAILED", if (problem == PlaybackProblem.BACKEND_ERROR) "播放器无法读取或解码此视频" else "视频打开超时")
        }
        if (progress.loaded && !item.loaded) {
            item.loaded = true
            item.ticket?.let { streams.updatePlaybackDemand(it.playbackSessionId, seeking, playbackBitrate(item)) }
            postDualTrackPlan(item, force = true)
            val embedded = current.subtitleTracks().filterNot { it.isExternal }
            item.defaultEmbedded = embedded.firstOrNull { it.isSelected }?.trackId
            val remembered = subtitleSettings.value.choice as? SavedSubtitle.Embedded
            if (remembered != null && selectedSubtitle?.file == null) {
                // A backend replacement can invalidate an in-memory ID as well as a persisted one.
                selectedSubtitle = remembered.resolveId(embedded)?.let { SubtitleChoice(it) }
            }
            for (external in item.subtitles.tracks.drop(item.loadedSubtitles)) {
                val file = external.file
                if (current is PlatformPlaybackBackend && !file.extension.equals("srt", true)) continue
                try {
                    current.subtitle(file, select = selectedSubtitle?.file == file)
                } catch (_: IOException) {
                    DiagnosticLog.w("BtPlayer", "Cannot restore external subtitle")
                }
            }
            item.loadedSubtitles = item.subtitles.tracks.size
            val choice = selectedSubtitle
            if (choice?.file != null) {
                val id = current.externalSubtitles().entries.firstOrNull { it.value == choice.file }?.key
                if (id != null) current.selectSubtitle(id) else selectedSubtitle = null
            } else if (choice != null && (choice.id == null || embedded.any { it.trackId == choice.id })) {
                current.selectSubtitle(choice.id)
            } else {
                selectedSubtitle = null
            }
        }
        if (!item.subtitleReady.value && progress.loaded && !progress.reopening && !progress.failed) {
            item.subtitleReady.value = true
            applyPendingSubtitleReset(item, current)
        }
        if (progress.loaded && now - lastTrackPoll >= 1_000) {
            item.secondaryRestore.takeIfReady(!progress.reopening && !progress.failed)?.let { saved ->
                if (current is MpvBackend) {
                    try {
                        val id = saved.resolve(current.subtitleTracks(), current.externalSubtitles())
                        current.selectSecondary(id, item.secondaryPosition)
                    } catch (_: IOException) {
                        DiagnosticLog.w("BtPlayer", "Cannot restore secondary subtitle")
                    }
                }
            }
            mutableTracks.value = current.displayTracks()
            lastTrackPoll = now
        }
        if (shouldResumeAfterPieceReady(item.wasWaitingForPiece, !waitingForPiece && progress.loaded && !progress.ended, userPaused, focusPaused)) {
            runCatching { current.pause(false) }
        }
        item.wasWaitingForPiece = waitingForPiece
        val phase = playbackPhaseForSnapshot(progress, userPaused, focusPaused, waitingForPiece)
        val prior = mutableState.value.phase
        if (phase != prior) DiagnosticLog.i("BtPlayer", "Phase $prior -> $phase positionMs=${item.position} " +
            "cache=${progress.buffering} pieceWait=$waitingForPiece reopening=${progress.reopening} userPaused=$userPaused focusPaused=$focusPaused")
        item.retries.observe(item.position, phase == PlaybackPhase.PLAYING)

        val snap = item.pieceSnapshot
        val playable = if (ticket != null && snap != null) {
            computeContinuousPlayable(
                positionMs = item.position,
                durationMs = item.duration,
                mediaIndex = item.mediaIndex,
                fileOffset = snap.fileOffset,
                fileSize = snap.fileSize,
                pieceLength = snap.pieceLength,
                isVerified = snap::isVerified,
                audioTrackId = item.selectedAudioTrackId,
                audioTrackOrdinal = item.selectedAudioTrackOrdinal,
                audioConfirmed = item.audioTrackConfirmed,
                requireLeadingKeyframe = item.awaitingSeekKeyframe,
            )
        } else null
        item.lastPlayableResult = playable
        (item.target as? PlaybackTarget.Torrent)?.let { t ->
            if (ticket != null) {
                coordinator.reportPlaybackMetrics(
                    file = t.file,
                    paused = userPaused || focusPaused,
                    continuousPlayableMs = playable?.playableMs,
                    blockedOnMissingPiece = waitingForPiece || activeBlocked != null,
                    verifiedToEnd = playable?.coversEnd(item.position, item.duration) == true,
                )
            }
        }
        val waitingReason = if (ticket != null && (phase == PlaybackPhase.BUFFERING || phase == PlaybackPhase.OPENING)) {
            if (activeBlocked != null) {
                val role = if (playable?.blockingPiece == activeBlocked.piece && playable.blockingRole != null) {
                    playable.blockingRole
                } else {
                    (item.target as? PlaybackTarget.Torrent)?.let {
                        runCatching { coordinator.pieceTrackRole(it.file, activeBlocked.piece) }.getOrNull()
                    } ?: PieceTrackRole.UNKNOWN
                }
                PlaybackWaitingReason(role, activeBlocked.piece, activeBlocked.waitedMs)
            } else if (playable?.blockingPiece != null && (playable.playableMs ?: Long.MAX_VALUE) <= 1_000L) {
                PlaybackWaitingReason(playable.blockingRole ?: PieceTrackRole.UNKNOWN, playable.blockingPiece, 0L)
            } else null
        } else null

        val rawRanges = item.torrentSizeBytes?.let {
            item.byteTime.ranges(item.cachedBytes, it, item.duration, item.pieceBytes)
        }
        val cachedTimeRanges = if (rawRanges != null && snap != null && item.mediaIndex != null) {
            rawRanges.copy(
                snapSegments = filterSnapSegmentsByAudio(
                    snapSegments = rawRanges.snapSegments,
                    durationMs = item.duration,
                    mediaIndex = item.mediaIndex,
                    fileOffset = snap.fileOffset,
                    fileSize = snap.fileSize,
                    pieceLength = snap.pieceLength,
                    isVerified = snap::isVerified,
                    audioTrackId = item.selectedAudioTrackId,
                    audioTrackOrdinal = item.selectedAudioTrackOrdinal,
                ),
            )
        } else rawRanges

        mutableState.value = PlaybackState(
            phase = phase,
            target = item.target,
            positionMs = item.position,
            durationMs = item.duration,
            cachedTimeRanges = cachedTimeRanges,
            continuousPlayableMs = playable?.playableMs,
            continuousPlayableEstimated = playable?.estimated ?: (ticket != null && item.mediaIndex == null),
            decodedBufferMs = progress.demuxerCacheDurationMs,
            requiredBytesPerSecond = playbackBitrate(item)?.div(8L)?.takeIf { it > 0L },
            waitingReason = waitingReason,
        )
        if (phase != prior && phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.ENDED)) {
            saveProgress(force = true)
            if (phase == PlaybackPhase.ENDED) abandonFocus()
        }
    }

    private fun loadSeekIndex(item: Media) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        // A fully downloaded file plays from disk (no ticket) and never needs a byte/time index.
        if (item.ticket == null) return
        val size = item.torrentSizeBytes ?: return
        val extension = item.title.substringAfterLast('.', "").lowercase()
        if (extension !in INDEXED_CONTAINERS || item.byteTime.keyframes.isNotEmpty()) return
        if (item.indexUnsupported || item.indexAttempts >= MAX_INDEX_ATTEMPTS) return
        val now = SystemClock.elapsedRealtime()
        if (item.indexJob?.isActive == true || now < item.nextIndexAttempt) return
        // Kept on purpose: the RETRY/UNSUPPORTED branches write their state inside the job, but an uncaught Error (e.g.
        // OutOfMemoryError) ends the job without writing anything, and a 0 here would relaunch it on every refresh.
        item.nextIndexAttempt = Long.MAX_VALUE
        item.indexJob = scope.launch(Dispatchers.IO) {
            var outcome = IndexOutcome.INSTALLED
            var failure: Exception? = null
            try {
                val mediaIndex = withTimeoutOrNull(8_000) {
                    try {
                        coordinator.loadOrCachedMediaIndexForPlayback(target.file, extension)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: PieceUnavailable) {
                        throw error
                    } catch (error: Exception) {
                        throw PieceUnavailable("Index read failed · ${error.javaClass.simpleName}")
                    }
                }
                val keyframes = mediaIndex?.videoKeyframes().orEmpty()
                when {
                    mediaIndex == null -> outcome = IndexOutcome.RETRY
                    keyframes.isEmpty() -> outcome = IndexOutcome.UNSUPPORTED
                    else -> operation {
                        if (media === item) {
                            item.mediaIndex = mediaIndex
                            item.byteTime.installIndex(keyframes)
                            postDualTrackPlan(item, force = true)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PieceUnavailable) {
                // The bytes were not verified yet: retry later with backoff.
                outcome = IndexOutcome.RETRY
                failure = error
            } catch (error: Exception) {
                // Only the parser's own failures reach here (read failures are mapped to PieceUnavailable above):
                // malformed or out-of-bounds metadata, the bytes were read, the format is not supported.
                outcome = IndexOutcome.UNSUPPORTED
                failure = error
            }
            if (outcome == IndexOutcome.INSTALLED) return@launch
            operation {
                if (media !== item) return@operation
                val at = SystemClock.elapsedRealtime()
                if (outcome == IndexOutcome.UNSUPPORTED) {
                    item.indexUnsupported = true
                } else {
                    item.indexAttempts++
                    item.nextIndexAttempt = at + INDEX_RETRY_DELAYS_MS[minOf(item.indexAttempts, INDEX_RETRY_DELAYS_MS.size) - 1]
                }
                if (at - item.lastIndexLogMs >= INDEX_LOG_INTERVAL_MS) {
                    item.lastIndexLogMs = at
                    val state = if (outcome == IndexOutcome.UNSUPPORTED) "unsupported" else "pending"
                    val reason = failure?.let { DiagnosticLog.errorSummary(it) } ?: "no index entries"
                    DiagnosticLog.i("BtSeek", "Container index $state attempt=${item.indexAttempts} · $reason")
                }
            }
        }
    }

    private suspend fun applyOptions() {
        try {
            val options = subtitleSettings.value
            backend?.options(speed, mutableAspect.value, options.delayMs, options.scale)
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Apply playback options failed · ${DiagnosticLog.errorSummary(error)}")
        }
    }

    private suspend fun saveProgress(force: Boolean) {
        val item = media ?: return
        if (force) flushSubtitleSettings(item)
        if (item.reopenStartedMs != null) return
        val now = SystemClock.elapsedRealtime()
        if (!force && (mutableState.value.phase != PlaybackPhase.PLAYING || now - lastWrite < 5_000)) return
        val commonKey = item.target.mediaKey.encoded
        val row = when (val target = item.target) {
            is PlaybackTarget.Torrent -> PlaybackHistoryEntity(commonKey, target.file.torrentId, target.file.fileIndex,
                positionMs = item.position, durationMs = item.duration, title = item.title, coverPath = item.cover,
                updatedAt = System.currentTimeMillis())
            is PlaybackTarget.Online -> PlaybackHistoryEntity(commonKey, positionMs = item.position,
                durationMs = item.duration, title = item.title, coverPath = item.cover, updatedAt = System.currentTimeMillis())
            is PlaybackTarget.Local -> PlaybackHistoryEntity(commonKey, localUri = target.uri.toString(), positionMs = item.position,
                durationMs = item.duration, title = item.title, coverPath = item.cover, updatedAt = System.currentTimeMillis())
        }
        try {
            // Preserve the last usable position while the new attempt is still opening.
            val checkpoint = if (!item.loaded && item.position == 0L) repository.findHistory(commonKey) else null
            val entry = if (checkpoint == null) row else row.copy(
                positionMs = checkpoint.positionMs, durationMs = checkpoint.durationMs,
            )
            if (repository.saveHistory(entry)) lastWrite = now
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A task may be forgotten while its playback session is being revoked.
        }
    }

    private suspend fun fail(failure: Exception) {
        DiagnosticLog.e("BtPlayer", "Playback failed · ${DiagnosticLog.errorSummary(failure)}")
        saveProgress(force = true)
        closeMedia(save = false)
        val hint = if (failure is PlaybackFailure) failure else PlaybackFailure("PLAYBACK_SETUP", "无法打开播放器或媒体")
        mutableState.value = mutableState.value.copy(phase = PlaybackPhase.FAILED, error = EngineError(hint.code, hint.message))
    }

    private suspend fun closeMedia(save: Boolean) {
        onlineOpen?.cancel()
        onlineOpen = null
        val item = media
        try {
            if (save) checkpoint()
        } finally {
            media = null
            item?.indexJob?.cancel()
            item?.cachedRangeJob?.cancel()
            item?.btSubtitleJob?.cancel()
            item?.subtitleSaveJob?.cancel()
            item?.pieceSnapshotJob?.cancel()
            (item?.target as? PlaybackTarget.Torrent)?.let { t ->
                coordinator.postPlaybackPlan(t.file, seeking, item.backendEpoch, null)
                coordinator.reportPlaybackMetrics(t.file, paused = true, continuousPlayableMs = null, blockedOnMissingPiece = false)
            }
            try {
                item?.onlineTicket?.close()
                item?.ticket?.let { streams.revokeTicket(it.playbackSessionId) }
                closeBackend()
            } finally {
                item?.completedPayload?.ref?.close()
                abandonFocus()
                mutableEngine.value = null
                selectedSubtitle = null
                mutableSubtitleSettings.value = SubtitleSettings()
                // Delete only our generated UTF-8 copies, never the original payload.
                if (item != null && item.subtitles.tracks.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        item.subtitles.tracks.forEach { it.file.delete() }
                        subtitleIo { item.memory?.prune() }
                    }
                }
            }
        }
    }

    private suspend fun checkpoint() {
        try {
            refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Preserve the last good position if the decoder is already shutting down.
        }
        saveProgress(force = true)
    }

    private suspend fun closeBackend(cancelMonitor: Boolean = true, capturePlatformProgress: Boolean = false) {
        if (cancelMonitor) {
            val previousMonitor = monitor
            monitor = null
            if (previousMonitor != kotlinx.coroutines.currentCoroutineContext()[Job]) previousMonitor?.cancel()
        }
        val previous = backend
        media?.subtitleReady?.value = false
        backend = null
        withContext(NonCancellable) {
            try {
                val item = media
                if (previous is MpvBackend && !previous.subtitlesHidden) item?.secondaryRestore?.capture(previous.secondary)
                if (previous != null && item?.ticket != null) {
                    item.input = MediaInput.Http(streams.nextPlaybackUrl(item.ticket))
                }
            } catch (_: IOException) {
                DiagnosticLog.i("BtRange", "Ticket already revoked on backend close")
            } finally {
                if (capturePlatformProgress && previous is PlatformPlaybackBackend) {
                    previous.closeWithProgress()?.let(::rememberPlatformProgress)
                } else {
                    previous?.close()
                }
            }
        }
        mutableTracks.value = emptyList()
        mutableSubtitleText.value = null
        mutablePlatformVideoAspect.value = null
    }

    private fun requestFocus() {
        hasFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusPaused = !hasFocus
    }

    private fun abandonFocus() {
        if (hasFocus || focusPaused) audio.abandonAudioFocusRequest(focus)
        hasFocus = false
        focusPaused = true
    }

    private suspend fun displayName(uri: Uri): String? = withContext(Dispatchers.IO) {
        if (uri.scheme == "file") return@withContext uri.lastPathSegment
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    private suspend fun <T> operation(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) {
        mutex.withLock { block() }
    }

    private class Media(
        val target: PlaybackTarget,
        var input: MediaInput,
        var title: String,
        val cover: String?,
        val ticket: PlaybackTicket?,
        var position: Long,
        var duration: Long? = null,
        var preferredMode: PlaybackEngine = PlaybackEngine.LIBMPV_HARDWARE,
        var loaded: Boolean = false,
        var loadedSubtitles: Int = 0,
        val completedPayload: CompletedPayload? = null,
        val torrentSizeBytes: Long? = null,
        val onlineTicket: OnlineHlsTicket? = null,
    ) {
        val subtitles = SubtitleSession()
        var memory: SubtitleMemory? = null
        var subtitleSaveJob: Job? = null
        var settingsDirty = false
        var btCandidates = emptyList<BtSubtitle>()
        var defaultEmbedded: Long? = null
        var hiddenSubtitles: HiddenSubtitles? = null
        val subtitleReady = MutableStateFlow(false)
        var btSubtitleJob: Job? = null
        var btSubtitleTarget: BtSubtitleTarget? = null
        val byteTime = PlaybackByteTime()
        val secondaryRestore = SecondarySubtitleRestore()
        var secondaryPosition = SECONDARY_POSITION
        var cachedBytes = emptyList<CachedRangeSegment>()
        var cachedRangeJob: Job? = null
        var indexJob: Job? = null
        var pieceSnapshotJob: Job? = null
        var mediaIndex: ContainerMediaIndex? = null
        var pieceSnapshot: FilePieceSnapshot? = null
        var pieceSnapshotDirty = true
        var lastPieceSnapshotMs = 0L
        var backendEpoch = 0L
        var selectedAudioTrackId: Int? = null
        var selectedAudioTrackOrdinal: Int = 0
        var audioTrackConfirmed = false
        var lastPlanPosMs = -1L
        var lastPlanSentMs = 0L
        var lastPlanPaused = false
        var lastPlayableResult: ContinuousPlayableResult? = null
        var awaitingSeekKeyframe = false
        var wasWaitingForPiece = false
        var nextIndexAttempt = 0L
        var indexUnsupported = false
        var indexAttempts = 0
        var lastIndexLogMs = 0L
        var pieceBytes = 0L
        var seekTrace: SeekTrace? = null
        var reopenStartedMs: Long? = null
        var retries = StreamRetries()
        var clock = PlaybackClock()
        var interrupted = false
    }

    private data class SeekTrace(
        val generation: Long, val targetMs: Long, val startedMs: Long, val mode: StaleCommittedReadMode,
    )
    private enum class IndexOutcome { INSTALLED, RETRY, UNSUPPORTED }
    private class PlaybackFailure(val code: String, override val message: String) : IOException(message)

    private companion object {
        val STALE_COMMITTED_READ_MODE = StaleCommittedReadMode.CUT
        const val MAX_INDEX_ATTEMPTS = 5
        const val INDEX_LOG_INTERVAL_MS = 30_000L
        val INDEX_RETRY_DELAYS_MS = longArrayOf(15_000L, 30_000L, 60_000L)
        val INDEXED_CONTAINERS = setOf("mp4", "m4v", "mov", "mkv", "webm")
    }
}
