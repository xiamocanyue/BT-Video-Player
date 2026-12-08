package com.btplayer.app.engine.player

import android.content.Context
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
import com.btplayer.app.engine.bt.CompletedPayload
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.data.db.PlaybackHistoryEntity
import com.btplayer.app.data.db.TorrentRepository
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.domain.PlaybackSessionController
import com.btplayer.app.domain.PlaybackState
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.stream.PlaybackTicket
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class AspectMode { FIT, FILL, STRETCH, RATIO_16_9, RATIO_4_3 }
enum class PlaybackEngine { LIBMPV_HARDWARE, LIBMPV_SOFTWARE, ANDROID_MEDIA_PLAYER }

class ResolvedOnlineMedia(val url: String, val headers: Map<String, String> = emptyMap())
fun interface OnlinePlaybackResolver {
    suspend fun resolve(target: PlaybackTarget.Online): ResolvedOnlineMedia?
}

class MpvPlayerController(
    context: Context,
    private val scope: CoroutineScope,
    private val streams: LocalRangeServer,
    private val coordinator: TorrentCoordinator,
    private val repository: TorrentRepository,
    private val storage: StorageManager,
    private val subtitles: SubtitleCharsetHelper,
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

    @Volatile
    var onlineResolver: OnlinePlaybackResolver? = null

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
                    if (userPaused || focusPaused) {
                        refresh()
                        saveProgress(force = true)
                    }
                }
            }
        }, Handler(Looper.getMainLooper()))
        .build()

    private fun focusRequest(): AudioFocusRequest = focus

    override suspend fun open(target: PlaybackTarget, resumeAtMs: Long) = openInternal(target, resumeAtMs, null)

    internal suspend fun openForHost(host: Any, target: PlaybackTarget, resumeAtMs: Long, paused: Boolean) =
        openInternal(target, resumeAtMs, null, host, paused)

    /** Source integrations provide a freshly resolved URL and headers for this playback attempt. */
    suspend fun openOnlineResolved(target: PlaybackTarget.Online, media: ResolvedOnlineMedia, resumeAtMs: Long = 0) =
        openInternal(target, resumeAtMs, media)

    private suspend fun openInternal(
        target: PlaybackTarget,
        resumeAtMs: Long,
        resolved: ResolvedOnlineMedia?,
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
                    completed = coordinator.acquireCompletedPayload(target.file) {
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
                            completedPayload = local)
                    } else {
                        val duration = if (resumeAtMs > 0L) repository.findHistory(target.mediaKey.encoded)?.durationMs else null
                        val ticket = streams.issueSessionTicket(target.file.torrentId, target.file.fileIndex, UUID.randomUUID().toString())
                        Media(target, MediaInput.Http(ticket.url), title, record.coverPath, ticket, resumeAtMs,
                            duration = duration, torrentSizeBytes = file.sizeBytes)
                    }
                }
                is PlaybackTarget.Local -> {
                    require(target.uri.scheme == "content" || target.uri.scheme == "file")
                    Media(target, MediaInput.Local(target.uri), displayName(target.uri) ?: "本地视频", null, null, resumeAtMs)
                }
                is PlaybackTarget.Online -> {
                    val source = resolved ?: onlineResolver?.resolve(target)
                        ?: throw PlaybackFailure("ONLINE_RESOLUTION", "当前规则源没有返回可播放地址")
                    val url = source.url.toHttpUrlOrNull() ?: throw PlaybackFailure("ONLINE_ADDRESS", "在线地址无效")
                    require(url.username.isEmpty() && url.password.isEmpty())
                    require(source.headers.keys.all { name -> name.isNotBlank() && name.none { it <= ' ' || it == ':' } })
                    require(source.headers.values.all { value -> value.none { it == '\r' || it == '\n' || it == '\u0000' } })
                    Media(target, MediaInput.Http(url.toString(), source.headers.toMap()),
                        target.stableMediaId, null, null, resumeAtMs)
                }
            }
            media = item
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
        if (media == null) return@operation
        userPaused = paused
        if (paused) abandonFocus() else requestFocus()
        backend?.pause(paused || focusPaused)
        refresh()
        if (paused) saveProgress(force = true)
    }

    override suspend fun seekTo(positionMs: Long) = operation {
        val item = media ?: return@operation
        val position = positionMs.coerceIn(0, mutableState.value.durationMs ?: Long.MAX_VALUE)
        item.position = position
        item.ticket?.let {
            streams.updatePlaybackDemand(it.playbackSessionId, ++seeking, probing = false)
            hintPlaybackSeek(item)
        }
        backend?.seek(position)
        mutableState.value = mutableState.value.copy(positionMs = position)
    }

    private suspend fun hintPlaybackSeek(item: Media) {
        val target = item.target as? PlaybackTarget.Torrent ?: return
        val size = item.torrentSizeBytes ?: return
        val duration = item.duration?.takeIf { it > 0 }
        val offset = duration?.let { (item.position.coerceIn(0L, it).toDouble() / it * size).toLong() }
        coordinator.hintPlaybackSeek(target.file, offset ?: 0L)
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

    suspend fun selectSubtitleTrack(trackId: Long?) = operation {
        val backend = backend ?: return@operation
        backend.selectSubtitle(trackId)
        selectedSubtitle = SubtitleChoice(trackId)
        mutableTracks.value = backend.subtitleTracks()
    }

    override suspend fun loadSubtitle(uri: Uri) = operation {
        val item = media ?: throw IOException("Playback session is unavailable")
        require(uri.scheme == "content" || uri.scheme == "file")
        val name = displayName(uri) ?: throw IOException("Subtitle name is unavailable")
        val directory = when (val target = item.target) {
            is PlaybackTarget.Torrent -> {
                val identity = repository.find(target.file.torrentId)?.storageIdentity()
                    ?: throw IOException("Torrent storage is unavailable")
                storage.subtitleDirectory(identity, target.file.fileIndex)
            }
            else -> storage.subtitleDirectory(item.target.mediaKey)
        }
        val files = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(uri)?.use { input ->
                if (name.endsWith(".zip", true)) subtitles.extractZip(input, directory)
                else listOf(subtitles.convert(input, name, directory))
            } ?: throw IOException("Cannot read subtitle")
        }
        val file = if (backend is PlatformPlaybackBackend) files.firstOrNull { it.extension.equals("srt", true) }
            ?: throw IOException("系统播放器支持 SRT 外挂字幕") else files.first()
        item.externalSubtitles.add(file)
        val current = backend
        if (current != null && item.loaded) {
            current.subtitle(file)
            item.loadedSubtitles = item.externalSubtitles.size
            mutableTracks.value = current.subtitleTracks()
            selectedSubtitle = SubtitleChoice(mutableTracks.value.firstOrNull { it.isExternal && it.isSelected }?.trackId)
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
        val window = surface?.takeIf { it.isValid } ?: return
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
                val fallback = if (mode == PlaybackEngine.LIBMPV_HARDWARE) PlaybackEngine.LIBMPV_SOFTWARE
                    else PlaybackEngine.ANDROID_MEDIA_PLAYER
                awaitNewSurface(item, fallback, DiagnosticLog.errorSummary(failure))
                return
            }
        } else {
            startPlatform(item, window)
        }
        item.loaded = false
        item.loadedSubtitles = 0
        openedAt = SystemClock.elapsedRealtime()
        lastTrackPoll = 0
        mutableState.value = mutableState.value.copy(phase = PlaybackPhase.BUFFERING, error = null)
        surfaceSize?.let { (width, height) -> (backend as? MpvBackend)?.resizeSurface(width, height) }
        applyOptions()
        backend?.pause(userPaused || focusPaused)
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

    private fun startPlatform(item: Media, window: Surface) {
        backend = PlatformPlaybackBackend(app, item.input, window, audioAttributes, item.position) {
            mutableSubtitleText.value = it
        }
        item.preferredMode = PlaybackEngine.ANDROID_MEDIA_PLAYER
        mutableEngine.value = item.preferredMode
    }

    private suspend fun refresh(allowRetry: Boolean = false) {
        val item = media ?: return
        val current = backend ?: return
        val progress = current.poll()
        if (progress.loaded && !progress.failed) {
            item.position = progress.positionMs
            item.duration = progress.durationMs ?: item.duration
            progress.title?.takeIf { item.target !is PlaybackTarget.Torrent }?.let { item.title = it.take(240) }
        }
        val openingExpired = !progress.loaded && SystemClock.elapsedRealtime() - openedAt > STARTUP_TIMEOUT_MS
        if (progress.failed || openingExpired) {
            if (!allowRetry) return
            val fallback = when (mutableEngine.value) {
                PlaybackEngine.LIBMPV_HARDWARE -> PlaybackEngine.LIBMPV_SOFTWARE
                PlaybackEngine.LIBMPV_SOFTWARE -> PlaybackEngine.ANDROID_MEDIA_PLAYER
                else -> null
            }
            if (fallback != null) {
                awaitNewSurface(item, fallback, if (openingExpired) "opening timeout" else "decoder error", cancelMonitor = false)
                return
            }
            throw PlaybackFailure("PLAYBACK_FAILED", if (openingExpired) "视频打开超时" else "播放器无法读取或解码此视频")
        }
        if (progress.loaded && !item.loaded) {
            item.loaded = true
            item.ticket?.let { streams.updatePlaybackDemand(it.playbackSessionId, seeking, probing = false) }
            for (file in item.externalSubtitles.drop(item.loadedSubtitles)) {
                if (current !is PlatformPlaybackBackend || file.extension.equals("srt", true)) current.subtitle(file)
            }
            item.loadedSubtitles = item.externalSubtitles.size
            val choice = selectedSubtitle
            if (choice != null && (choice.id == null || current.subtitleTracks().any { it.trackId == choice.id })) {
                current.selectSubtitle(choice.id)
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (progress.loaded && now - lastTrackPoll >= 1_000) {
            mutableTracks.value = current.subtitleTracks()
            lastTrackPoll = now
        }
        val phase = when {
            progress.ended -> PlaybackPhase.ENDED
            userPaused || focusPaused -> PlaybackPhase.PAUSED
            !progress.loaded -> PlaybackPhase.BUFFERING
            progress.buffering -> PlaybackPhase.BUFFERING
            else -> PlaybackPhase.PLAYING
        }
        val prior = mutableState.value.phase
        mutableState.value = PlaybackState(phase, item.target, item.position, item.duration)
        if (phase != prior && phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.ENDED)) {
            saveProgress(force = true)
            if (phase == PlaybackPhase.ENDED) abandonFocus()
        }
    }

    private suspend fun applyOptions() {
        backend?.options(speed, mutableAspect.value, subtitleDelay, subtitleScale)
    }

    private suspend fun saveProgress(force: Boolean) {
        val item = media ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && (mutableState.value.phase != PlaybackPhase.PLAYING || now - lastWrite < 5_000)) return
        val commonKey = item.target.mediaKey.encoded
        val row = when (val target = item.target) {
            is PlaybackTarget.Torrent -> PlaybackHistoryEntity(commonKey, target.file.torrentId, target.file.fileIndex,
                positionMs = item.position, durationMs = item.duration, title = item.title, coverPath = item.cover,
                updatedAt = System.currentTimeMillis())
            is PlaybackTarget.Local -> PlaybackHistoryEntity(commonKey, localUri = target.uri.toString(), positionMs = item.position,
                durationMs = item.duration, title = item.title, coverPath = item.cover, updatedAt = System.currentTimeMillis())
            is PlaybackTarget.Online -> PlaybackHistoryEntity(commonKey, sourceId = target.sourceId,
                stableMediaId = target.stableMediaId, positionMs = item.position, durationMs = item.duration,
                title = item.title, coverPath = item.cover, updatedAt = System.currentTimeMillis())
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
            try {
                closeBackend()
            } finally {
                item?.ticket?.let { streams.revokeTicket(it.playbackSessionId) }
                item?.completedPayload?.ref?.close()
                abandonFocus()
                mutableEngine.value = null
                selectedSubtitle = null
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
        backend = null
        withContext(NonCancellable) { previous?.close() }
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
        val input: MediaInput,
        var title: String,
        val cover: String?,
        val ticket: PlaybackTicket?,
        var position: Long,
        var duration: Long? = null,
        var preferredMode: PlaybackEngine = PlaybackEngine.LIBMPV_HARDWARE,
        val externalSubtitles: MutableList<File> = mutableListOf(),
        var loaded: Boolean = false,
        var loadedSubtitles: Int = 0,
        val completedPayload: CompletedPayload? = null,
        val torrentSizeBytes: Long? = null,
    )

    private data class SubtitleChoice(val id: Long?)
    private class PlaybackFailure(val code: String, override val message: String) : IOException(message)

    private companion object { const val STARTUP_TIMEOUT_MS = 30_000L }
}
