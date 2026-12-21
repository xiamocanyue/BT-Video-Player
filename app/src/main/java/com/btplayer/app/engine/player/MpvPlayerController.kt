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
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.domain.PlaybackSessionController
import com.btplayer.app.domain.PlaybackState
import com.btplayer.app.domain.PlaybackWaitingReason
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.stream.PlaybackTicket
import com.btplayer.app.engine.stream.StaleCommittedReadMode
import java.io.File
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

class MpvPlayerController(
    context: Context,
    private val scope: CoroutineScope,
    private val streams: LocalRangeServer,
    private val coordinator: TorrentCoordinator,
    private val repository: TorrentRepository,
    private val storage: StorageManager,
    private val subtitles: SubtitleCharsetHelper,
    private val settings: AppSettingsStore,
) : PlaybackSessionController {
    private val app = context.applicationContext
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(PlaybackState())
    override val state = mutableState.asStateFlow()
    private val mutableTracks = MutableStateFlow<List<SubtitleTrackInfo>>(emptyList())
    val tracks = mutableTracks.asStateFlow()
    private val mutableEngine = MutableStateFlow<PlaybackEngine?>(null)
    val activeEngine = mutableEngine.asStateFlow()
    private val mutableSubtitleText = MutableStateFlow<String?>(null)
    val subtitleText = mutableSubtitleText.asStateFlow()
    private val mutableAspect = MutableStateFlow(AspectMode.FIT)
    val aspectMode = mutableAspect.asStateFlow()

    private var media: Media? = null
    private var activeHost: Any? = null
    private var surface: Surface? = null
    private var surfaceGeneration = -1L
    private var surfaceSize: Pair<Int, Int>? = null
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
    private var subtitleDelay = 0L
    private var subtitleScale = 1f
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

    internal suspend fun openForHost(host: Any, target: PlaybackTarget, resumeAtMs: Long, paused: Boolean) =
        openInternal(target, resumeAtMs, host, paused)

    private suspend fun openInternal(
        target: PlaybackTarget,
        resumeAtMs: Long,
        host: Any? = null,
        paused: Boolean = false,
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
                is PlaybackTarget.Local -> {
                    require(target.uri.scheme == "content" || target.uri.scheme == "file")
                    Media(target, MediaInput.Local(target.uri), displayName(target.uri) ?: "本地视频", null, null, resumeAtMs)
                }
            }
            media = item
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
        try {
            checkpoint()
        } finally {
            closeBackend()
            abandonFocus()
            if (media != null && mutableState.value.phase !in setOf(PlaybackPhase.FAILED, PlaybackPhase.ENDED)) {
                mutableState.value = mutableState.value.copy(phase = PlaybackPhase.PAUSED)
            }
        }
    }

    override suspend fun setPaused(paused: Boolean) = operation {
        val item = media ?: return@operation
        userPaused = paused
        if (paused) abandonFocus() else requestFocus()
        DiagnosticLog.i("BtPlayer", "User pause=$paused focusPaused=$focusPaused")
        postDualTrackPlan(item, force = true)
        (item.target as? PlaybackTarget.Torrent)?.let { t ->
            coordinator.reportPlaybackMetrics(t.file, paused = userPaused || focusPaused,
                continuousPlayableMs = item.lastPlayableResult?.playableMs, blockedOnMissingPiece = false)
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
            streams.updatePlaybackDemand(it.playbackSessionId, generation, playbackBitrate(item), probing = false)
            // Must be posted before backend.seek: the coordinator mailbox is FIFO, so the hint is processed before
            // mpv's next GET can create a real read window that a same-generation hint would clear.
            postPlaybackSeek(item, generation, position)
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
    private fun postPlaybackSeek(item: Media, generation: Long, targetMs: Long) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        val hint = seekHint(item)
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

    suspend fun setAspectMode(mode: AspectMode) = operation {
        mutableAspect.value = mode
        applyOptions()
    }

    suspend fun setSubtitleDelayMs(delayMs: Long) = operation {
        subtitleDelay = delayMs.coerceIn(-60_000L, 60_000L)
        applyOptions()
    }

    suspend fun setSubtitleScale(scale: Float) = operation {
        require(scale.isFinite() && scale in 0.25f..5f)
        subtitleScale = scale
        applyOptions()
    }

    private suspend fun PlaybackBackend.displayTracks(): List<SubtitleTrackInfo> {
        val tracks = subtitleTracks()
        val imports = media?.subtitles?.tracks?.takeIf { it.isNotEmpty() } ?: return tracks
        val byName = imports.associateBy { it.file.name }
        return tracks.map { track ->
            val imported = if (track.isExternal) byName[track.title] else null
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
            val candidates = btSubtitleCandidates(video, files, preference)
            completedBtSubtitles(candidates, coordinator::observeFileCachedRanges).collect { candidate ->
                try {
                    val source = coordinator.readBtSubtitle(candidate.file, subtitles)
                    val draft = SubtitleDraft(item.subtitles, Uri.EMPTY, source, null, subtitles, candidate.file)
                    val decoded = draft.decode(SubtitleEncoding.AUTO)
                    if (subtitles.detectFormat(decoded.text) == null) return@collect
                    // A seek or Surface replacement may begin between decoding and taking the lock.
                    while (true) {
                        item.subtitleReady.first { it }
                        val done = operation {
                            if (media !== item) return@operation true
                            if (!item.subtitleReady.value) return@operation false
                            installSubtitle(item, draft, SubtitleEncoding.AUTO, decoded, candidate)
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

    suspend fun selectSubtitleTrack(trackId: Long?) = operation {
        if (trackId == null) selectedSubtitle = SubtitleChoice(null)
        val backend = backend ?: return@operation
        try {
            backend.selectSubtitle(trackId)
            selectedSubtitle = SubtitleChoice(trackId, trackId?.let { backend.externalSubtitles()[it] })
            mutableTracks.value = backend.displayTracks()
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Select subtitle failed · ${DiagnosticLog.errorSummary(error)}")
        }
    }

    override suspend fun loadSubtitle(uri: Uri) {
        val draft = prepareSubtitle(null, uri)
        applySubtitle(draft, SubtitleEncoding.AUTO, draft.decode(SubtitleEncoding.AUTO))
    }

    /** Read the original document, never a previously converted UTF-8 copy. No persistent URI grant. */
    internal suspend fun prepareSubtitle(
        host: Any?, uri: Uri? = null, trackId: Long? = null, downloadedFor: String? = null,
    ): SubtitleDraft {
        val (session, previous, srtOnly) = operation {
            val item = media ?: throw IOException("No playback session")
            if (host != null && activeHost !== host) throw IOException("Player changed")
            if (downloadedFor != null && item.target.mediaKey.encoded != downloadedFor) throw IOException("Player changed")
            val previous = if (downloadedFor != null) {
                item.subtitles.tracks.firstOrNull { it.uri == uri }
            } else trackId?.let { id ->
                val file = backend?.externalSubtitles()?.get(id)
                item.subtitles.tracks.firstOrNull { it.file == file } ?: throw IOException("Subtitle changed")
            }
            Triple(item.subtitles, previous, backend is PlatformPlaybackBackend)
        }
        previous?.btFile?.let { ref ->
            val source = coordinator.readBtSubtitle(ref, subtitles)
            return SubtitleDraft(session, previous.uri, source, previous, subtitles)
        }
        val original = previous?.uri ?: requireNotNull(uri)
        require(original.scheme == "content" || original.scheme == "file")
        val display = displayName(original) ?: throw IOException("Subtitle name is unavailable")
        val name = when {
            downloadedFor != null -> display.substringAfter('-')
            previous != null && !display.endsWith(".zip", true) -> previous.entryName
            else -> display
        }
        val source = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(original)?.use { input ->
                subtitles.readSource(input, name, srtOnly, previous?.entryName)
            } ?: throw IOException("Cannot read subtitle")
        }
        return SubtitleDraft(session, original, source, previous, subtitles)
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
        val select = candidate?.shouldSelect(selectedSubtitle) ?: true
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
        val directory = when (val target = item.target) {
            is PlaybackTarget.Torrent -> {
                val identity = repository.find(target.file.torrentId)?.storageIdentity()
                    ?: throw IOException("Task is unavailable")
                storage.subtitleDirectory(identity, target.file.fileIndex)
            }
            else -> storage.subtitleDirectory(item.target.mediaKey)
        }
        // Commit the file and its track together. A failed import never enters the list replayed after a seek.
        withContext(NonCancellable) {
            val file = item.subtitles.install(draft, encoding, decoded, directory, subtitles) {
                current?.subtitle(it, replaceId, select)
            }
            if (select) selectedSubtitle = SubtitleChoice(null, file, candidate?.rank)
            if (current != null) {
                item.loadedSubtitles = item.subtitles.tracks.size
                mutableTracks.value = current.displayTracks()
            }
        }
    }

    /** Called by application visibility changes or the player host onStop. */
    suspend fun onAppBackgrounded() = pauseForBackground()

    internal suspend fun pauseForBackground(host: Any? = null) = operation {
        if (media == null || (host != null && activeHost !== host)) return@operation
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
            mutableState.value = mutableState.value.copy(phase = PlaybackPhase.BUFFERING, error = null)
            return
        }
        if (!userPaused) requestFocus()
        val native = NativeMpvBridge.load()
        val mode = item.preferredMode
        if (native != null && mode != PlaybackEngine.ANDROID_MEDIA_PLAYER) {
            try {
                withContext(NonCancellable) {
                    backend = MpvBackend.open(app, native, item.input, window, mode != PlaybackEngine.LIBMPV_SOFTWARE, item.position)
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
            startPlatform(item, window)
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
        mutableState.value = mutableState.value.copy(phase = PlaybackPhase.BUFFERING, error = null)
        surfaceSize?.let { (width, height) -> (backend as? MpvBackend)?.resizeSurface(width, height) }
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
        mutableState.value = mutableState.value.copy(phase = PlaybackPhase.BUFFERING, error = null)
        // A failed EGL producer may have touched the current BufferQueue. Wait for a new SurfaceView.
        mutableSurfaceEpoch.value++
    }

    private fun streamUnsupported() = PlaybackFailure("BT_PLAYER", "当前播放器无法边下边播，请下载完成后重试")

    private suspend fun startPlatform(item: Media, window: Surface) {
        if (item.ticket != null) throw streamUnsupported()
        withContext(NonCancellable) {
            backend = PlatformPlaybackBackend.open(app, item.input, window, audioAttributes, item.position) {
                mutableSubtitleText.value = it
            }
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
        }
        if (progress.loaded && !progress.failed && !progress.reopening) {
            item.position = progress.positionMs
            val durationChanged = progress.durationMs != null && progress.durationMs != item.duration
            item.duration = progress.durationMs ?: item.duration
            if (durationChanged && item.loaded) {
                item.ticket?.let { streams.updatePlaybackDemand(it.playbackSessionId, seeking, playbackBitrate(item)) }
            }
            progress.title?.takeIf { item.target !is PlaybackTarget.Torrent }?.let { item.title = it.take(240) }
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
            item.interrupted = interruptedEnd(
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
            for (external in item.subtitles.tracks.drop(item.loadedSubtitles)) {
                val file = external.file
                if (current is PlatformPlaybackBackend && !file.extension.equals("srt", true)) continue
                try {
                    current.subtitle(file, select = external.btFile == null)
                } catch (_: IOException) {
                    DiagnosticLog.w("BtPlayer", "Cannot restore external subtitle")
                }
            }
            item.loadedSubtitles = item.subtitles.tracks.size
            val choice = selectedSubtitle
            if (choice?.file != null) {
                current.externalSubtitles().entries.firstOrNull { it.value == choice.file }?.let {
                    current.selectSubtitle(it.key)
                }
            } else if (choice != null && (choice.id == null || current.subtitleTracks().any { it.trackId == choice.id })) {
                current.selectSubtitle(choice.id)
            }
        }
        if (progress.loaded && !progress.reopening && !progress.failed) item.subtitleReady.value = true
        if (progress.loaded && now - lastTrackPoll >= 1_000) {
            mutableTracks.value = current.displayTracks()
            lastTrackPoll = now
        }
        if (shouldResumeAfterPieceReady(item.wasWaitingForPiece, !waitingForPiece && progress.loaded && !progress.ended, userPaused, focusPaused)) {
            runCatching { current.pause(false) }
        }
        item.wasWaitingForPiece = waitingForPiece
        val phase = when {
            progress.ended -> PlaybackPhase.ENDED
            userPaused || focusPaused -> PlaybackPhase.PAUSED
            progress.reopening -> PlaybackPhase.BUFFERING
            !progress.loaded -> PlaybackPhase.BUFFERING
            progress.buffering || waitingForPiece -> PlaybackPhase.BUFFERING
            else -> PlaybackPhase.PLAYING
        }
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
            backend?.options(speed, mutableAspect.value, subtitleDelay, subtitleScale)
        } catch (error: IOException) {
            DiagnosticLog.w("BtPlayer", "Apply playback options failed · ${DiagnosticLog.errorSummary(error)}")
        }
    }

    private suspend fun saveProgress(force: Boolean) {
        val item = media ?: return
        if (item.reopenStartedMs != null) return
        val now = SystemClock.elapsedRealtime()
        if (!force && (mutableState.value.phase != PlaybackPhase.PLAYING || now - lastWrite < 5_000)) return
        val commonKey = item.target.mediaKey.encoded
        val row = when (val target = item.target) {
            is PlaybackTarget.Torrent -> PlaybackHistoryEntity(commonKey, target.file.torrentId, target.file.fileIndex,
                positionMs = item.position, durationMs = item.duration, title = item.title, coverPath = item.cover,
                updatedAt = System.currentTimeMillis())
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
        val item = media
        try {
            if (save) checkpoint()
        } finally {
            media = null
            item?.indexJob?.cancel()
            item?.cachedRangeJob?.cancel()
            item?.btSubtitleJob?.cancel()
            item?.pieceSnapshotJob?.cancel()
            (item?.target as? PlaybackTarget.Torrent)?.let { t ->
                coordinator.postPlaybackPlan(t.file, seeking, item.backendEpoch, null)
                coordinator.reportPlaybackMetrics(t.file, paused = true, continuousPlayableMs = null, blockedOnMissingPiece = false)
            }
            try {
                item?.ticket?.let { streams.revokeTicket(it.playbackSessionId) }
                closeBackend()
            } finally {
                item?.completedPayload?.ref?.close()
                abandonFocus()
                mutableEngine.value = null
                selectedSubtitle = null
                // Delete only our generated UTF-8 copies, never the original payload.
                if (item != null && item.subtitles.tracks.any { it.btFile != null }) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        item.subtitles.tracks.filter { it.btFile != null }.forEach { it.file.delete() }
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

    private suspend fun closeBackend(cancelMonitor: Boolean = true) {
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
                if (previous != null && item?.ticket != null) {
                    item.input = MediaInput.Http(streams.nextPlaybackUrl(item.ticket))
                }
            } catch (_: IOException) {
                DiagnosticLog.i("BtRange", "Ticket already revoked on backend close")
            } finally {
                previous?.close()
            }
        }
        mutableTracks.value = emptyList()
        mutableSubtitleText.value = null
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
    ) {
        val subtitles = SubtitleSession()
        val subtitleReady = MutableStateFlow(false)
        var btSubtitleJob: Job? = null
        var btSubtitleTarget: BtSubtitleTarget? = null
        val byteTime = PlaybackByteTime()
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
