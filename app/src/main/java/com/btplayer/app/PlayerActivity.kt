package com.btplayer.app

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.engine.source.onlineCoverValue
import com.btplayer.app.engine.source.onlineTarget
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.engine.player.AspectMode
import com.btplayer.app.engine.player.IncompleteSubtitleZip
import com.btplayer.app.engine.player.OnlineVideoPicker
import com.btplayer.app.engine.player.PlaybackEngine
import com.btplayer.app.engine.player.SubtitleDraft
import com.btplayer.app.engine.player.UnsupportedSubtitleArchive
import com.btplayer.app.ui.player.OnlineSubtitleSheet
import com.btplayer.app.ui.player.OnlineVideoDialog
import com.btplayer.app.ui.player.OnlineVerificationDialog
import com.btplayer.app.ui.player.SubtitleTab
import com.btplayer.app.ui.player.PlayerScreen
import com.btplayer.app.ui.player.SubtitleEncodingDialog
import com.btplayer.app.ui.player.subtitleKeyword
import com.btplayer.app.ui.player.supportsSubtitleSync
import com.btplayer.app.ui.player.torrentSubtitleKeyword
import com.btplayer.app.ui.theme.BtPlayerTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class PlayerActivity : ComponentActivity() {
    private val container get() = (application as BtPlayerApp).container
    private val playbackHost = Any()
    private val videoPicker = OnlineVideoPicker()
    private var hasPlaybackTarget = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticLog.i("BtPlayer", "PlayerActivity created restored=${savedInstanceState != null}")
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val target = parseTarget(intent)
        if (target == null) {
            Toast.makeText(this, "播放目标无效", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "BT Player" }
        val resumeAtMs = (savedInstanceState?.getLong(STATE_POSITION_MS)
            ?: intent.getLongExtra(EXTRA_RESUME_MS, 0L)).coerceAtLeast(0L)
        val paused = savedInstanceState?.getBoolean(STATE_PAUSED) == true
        hasPlaybackTarget = true

        val audioManager = getSystemService(AudioManager::class.java)

        lifecycleScope.launch {
            container.playerController.openForHost(playbackHost, target, resumeAtMs, paused, videoPicker)
        }

        setContent {
            val scope = rememberCoroutineScope()
            val settings by container.settings.settings.collectAsState(initial = AppSettings())
            val playbackState by container.playerController.state.collectAsState()
            val surfaceEpoch by container.playerController.surfaceEpoch.collectAsState()
            val subtitleTracks by container.playerController.tracks.collectAsState()
            val engine by container.playerController.activeEngine.collectAsState()
            val platformPlayer = engine == PlaybackEngine.ANDROID_MEDIA_PLAYER
            val subtitleText by container.playerController.subtitleText.collectAsState()
            val platformAspect by container.playerController.platformVideoAspect.collectAsState()
            val aspectMode by container.playerController.aspectMode.collectAsState()
            val cards by container.coordinator.cards.collectAsState()

            val torrentTarget = target as? PlaybackTarget.Torrent
            val downloadDiagnostics = if (torrentTarget != null) {
                val diagnostics by container.coordinator.engineDiagnostics.collectAsState()
                diagnostics.torrents.firstOrNull { it.torrentId == torrentTarget.file.torrentId }
            } else null
            val torrentCard = torrentTarget?.let { t -> cards.firstOrNull { it.torrentId == t.file.torrentId } }
            val isPinned = torrentTarget == null || torrentCard?.retention == RetentionIntent.PINNED
            val isDownloadPausedWhileStreaming =
                torrentCard?.downloadingForPlaybackWhilePaused == true ||
                    (torrentCard?.userRunIntent == UserRunIntent.PAUSE && playbackState.phase.offersPauseAction)

            var brightnessFraction by remember {
                val current = window.attributes.screenBrightness
                mutableFloatStateOf(if (current in 0f..1f) current else 0.5f)
            }
            var volumeFraction by remember {
                val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
                mutableFloatStateOf(curVol.toFloat() / maxVol.toFloat())
            }
            var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
            val subtitleSettings by container.playerController.subtitleSettings.collectAsState()
            var fallbackCachedRanges by remember {
                mutableStateOf(
                    if (target is PlaybackTarget.Local) listOf(CachedRangeSegment(0f, 1f)) else emptyList(),
                )
            }
            // Torrent cached ranges arrive through PlaybackState.cachedTimeRanges (engine-side, time-mapped, with
            // snap segments), so no second byte-fraction watcher runs here. Until the first state arrives the bar is empty.

            val timeRanges = playbackState.cachedTimeRanges
            val effectiveSnapRanges = timeRanges?.snapSegments
            val effectiveCachedRanges = when {
                target is PlaybackTarget.Local -> listOf(CachedRangeSegment(0f, 1f))
                timeRanges != null -> timeRanges.segments
                else -> fallbackCachedRanges
            }
            val effectiveCachedRangesEstimated = when {
                target is PlaybackTarget.Local -> false
                timeRanges != null -> timeRanges.estimated
                else -> fallbackCachedRanges.isNotEmpty() &&
                    fallbackCachedRanges != listOf(CachedRangeSegment(0f, 1f))
            }

            var subtitleDraft by remember { mutableStateOf<SubtitleDraft?>(null) }
            var subtitleTab by remember { mutableStateOf<SubtitleTab?>(null) }
            var onlineKeyword by remember { mutableStateOf("") }
            var subtitleBusy by remember { mutableStateOf(false) }
            fun prepareSubtitle(uri: Uri? = null, trackId: Long? = null, entry: String? = null) {
                if (subtitleBusy) return
                subtitleBusy = true
                scope.launch {
                    try {
                        subtitleDraft = if (entry != null) {
                            container.playerController.pickSubtitleEntry(playbackHost, requireNotNull(subtitleDraft), entry)
                        } else {
                            container.playerController.prepareSubtitle(playbackHost, uri, trackId)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: UnsupportedSubtitleArchive) {
                        Toast.makeText(this@PlayerActivity, UnsupportedSubtitleArchive.MESSAGE, Toast.LENGTH_LONG).show()
                    } catch (error: IncompleteSubtitleZip) {
                        Toast.makeText(this@PlayerActivity, error.message, Toast.LENGTH_LONG).show()
                    } catch (_: Exception) {
                        val message = when {
                            entry != null -> "无法读取所选条目，请重新打开 ZIP 字幕包"
                            trackId != null -> "无法重读原文件，请重新选择或下载字幕"
                            platformPlayer -> "系统播放器仅支持 SRT 字幕或包含 SRT 的 ZIP"
                            else -> "无法读取字幕，请检查文件权限、格式及大小"
                        }
                        Toast.makeText(this@PlayerActivity, message, Toast.LENGTH_LONG).show()
                    } finally {
                        subtitleBusy = false
                    }
                }
            }
            val subtitlePicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) prepareSubtitle(uri)
            }

            LaunchedEffect(settings.flagSecureEnabled) {
                if (settings.flagSecureEnabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            LaunchedEffect(settings.immersivePlaybackEnabled) {
                applySystemBars(settings.immersivePlaybackEnabled)
            }

            BtPlayerTheme(
                themeMode = settings.themeMode,
                accentKey = settings.accentKey,
            ) {
                val verification by videoPicker.verification.collectAsState()
                verification?.let {
                    OnlineVerificationDialog(it, onCancel = ::finish)
                    return@BtPlayerTheme
                }
                val pendingVideo by videoPicker.pending.collectAsState()
                pendingVideo?.let { OnlineVideoDialog(it, onCancel = ::finish) }
                subtitleTab?.let { tab ->
                    OnlineSubtitleSheet(
                        initialQuery = onlineKeyword,
                        initialTab = tab,
                        mediaKey = target.mediaKey.encoded,
                        api = container.subtitleSearch,
                        platformPlayer = platformPlayer,
                        durationMs = playbackState.durationMs,
                        load = { file ->
                            val draft = container.playerController.prepareSubtitle(
                                playbackHost, Uri.fromFile(file), downloadedFor = target.mediaKey.encoded,
                            )
                            if (draft.source.archiveEntries.size > 1) {
                                subtitleDraft = draft
                            } else {
                                val choice = draft.initialEncoding
                                val decoded = draft.decode(choice)
                                container.playerController.applySubtitle(draft, choice, decoded)
                                Toast.makeText(this@PlayerActivity, "已加载字幕 · " + decoded.charset.name(),
                                    Toast.LENGTH_SHORT).show()
                            }
                        },
                        dismiss = { subtitleTab = null },
                    )
                }
                subtitleDraft?.let { draft ->
                    SubtitleEncodingDialog(
                        draft = draft,
                        saving = subtitleBusy,
                        onPickEntry = { prepareSubtitle(entry = it) },
                        onDismiss = { subtitleDraft = null },
                        onApply = { encoding, decoded ->
                            if (!subtitleBusy) {
                                subtitleBusy = true
                                scope.launch {
                                    try {
                                        container.playerController.applySubtitle(draft, encoding, decoded)
                                        subtitleDraft = null
                                        Toast.makeText(this@PlayerActivity,
                                            "已加载外挂字幕 · ${decoded.charset.name()}", Toast.LENGTH_SHORT).show()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        Toast.makeText(this@PlayerActivity,
                                            "加载失败，请更换编码或重新选择字幕文件", Toast.LENGTH_LONG).show()
                                    } finally {
                                        subtitleBusy = false
                                    }
                                }
                            }
                        },
                    )
                }
                PlayerScreen(
                    title = title,
                    subtitleAppearance = settings.subtitleAppearance,
                    applySubtitleStyle = { style -> container.playerController.setSubtitleAppearance(playbackHost, style) },
                    state = playbackState,
                    torrentPlayback = torrentTarget != null,
                    downloadDiagnostics = downloadDiagnostics,
                    subtitleTracks = subtitleTracks,
                    platformSubtitle = if (platformPlayer) subtitleText else null,
                    platformVideoAspect = if (platformPlayer && aspectMode == AspectMode.FIT) platformAspect else null,
                    supportsSubtitleSync = supportsSubtitleSync(platformPlayer, subtitleTracks),
                    onChangeSubtitleEncoding = { prepareSubtitle(trackId = it) },
                    isPinnedToBookshelf = isPinned,
                    isDownloadPausedWhileStreaming = isDownloadPausedWhileStreaming,
                    brightnessFraction = brightnessFraction,
                    volumeFraction = volumeFraction,
                    playbackSpeed = playbackSpeed,
                    subtitleDelayMs = subtitleSettings.delayMs,
                    subtitleScale = subtitleSettings.scale,
                    surfaceEpoch = surfaceEpoch,
                    cachedRanges = effectiveCachedRanges,
                    cachedRangesEstimated = effectiveCachedRangesEstimated,
                    snapRanges = effectiveSnapRanges,
                    onSurfaceAttached = { surface, generation ->
                        container.dispatchPlayerHost { attachHostSurface(playbackHost, surface, generation) }
                    },
                    onSurfaceSizeChanged = { generation, width, height ->
                        container.dispatchPlayerHost { resizeHostSurface(playbackHost, generation, width, height) }
                    },
                    onSurfaceDetached = { generation ->
                        container.dispatchPlayerHost { detachHostSurface(playbackHost, generation) }
                    },
                    onBack = { finish() },
                    onRetry = {
                        scope.launch {
                            container.playerController.openForHost(
                                playbackHost, target, playbackState.positionMs, paused = false, picker = videoPicker,
                            )
                            container.playerController.setSpeed(playbackSpeed)
                            container.playerController.setAspectMode(AspectMode.FIT)
                        }
                    },
                    onTogglePause = {
                        val shouldPause = playbackState.phase.offersPauseAction
                        scope.launch { container.playerController.setPaused(shouldPause) }
                    },
                    onSeekCommit = { targetMs ->
                        scope.launch { container.playerController.seekTo(targetMs) }
                    },
                    onSpeedChange = { nextSpeed ->
                        playbackSpeed = nextSpeed
                        scope.launch { container.playerController.setSpeed(nextSpeed) }
                    },
                    onToggleOrientation = {
                        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        requestedOrientation = if (isLandscape) {
                            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    },
                    onBrightnessChange = { fraction ->
                        val clamped = fraction.coerceIn(0.02f, 1f)
                        brightnessFraction = clamped
                        window.attributes = window.attributes.apply { screenBrightness = clamped }
                    },
                    onVolumeChange = { fraction ->
                        val clamped = fraction.coerceIn(0f, 1f)
                        volumeFraction = clamped
                        if (audioManager != null) {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            audioManager.setStreamVolume(
                                AudioManager.STREAM_MUSIC,
                                (clamped * maxVol).toInt().coerceIn(0, maxVol),
                                0,
                            )
                        }
                    },
                    onPinDownload = {
                        if (torrentTarget != null) {
                            scope.launch {
                                runCatching {
                                    container.torrentEngine.pinSingleFileDownload(torrentTarget.file)
                                }.onSuccess {
                                    Toast.makeText(
                                        this@PlayerActivity,
                                        "已转为永久下载（保持当前播放不断流）",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }.onFailure { err ->
                                    Toast.makeText(
                                        this@PlayerActivity,
                                        err.message ?: "加入书架失败",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        }
                    },
                    onSecondaryPosition = { percent ->
                        container.playerController.setSecondaryPosition(playbackHost, percent)
                    },
                    onSelectSecondarySubtitle = if (platformPlayer) null else { id ->
                        scope.launch {
                            if (!container.playerController.selectSecondarySubtitle(playbackHost, id)) {
                                Toast.makeText(this@PlayerActivity, "无法切换副字幕，请重新选择", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onToggleSubtitles = { container.playerController.toggleSubtitles(playbackHost) },
                    onSelectSubtitleTrack = { trackId ->
                        scope.launch { container.playerController.selectSubtitleTrack(trackId) }
                    },
                    onPickLocalSubtitle = {
                        subtitlePicker.launch(
                            arrayOf(
                                "application/x-subrip",
                                "text/vtt",
                                "text/plain",
                                "application/zip",
                                "*/*",
                            ),
                        )
                    },
                    onResetSubtitleSettings = { scope.launch { container.playerController.resetSubtitleSettings() } },
                    onSubtitleDelayChange = { change ->
                        scope.launch { container.playerController.updateSubtitleDelayMs(playbackHost, change) }
                    },
                    onSubtitleScaleChange = { scale ->
                        scope.launch { container.playerController.setSubtitleScale(scale) }
                    },
                    onOpenSubtitleTab = { query, tab ->
                        if (!subtitleBusy) scope.launch {
                            onlineKeyword = if (target is PlaybackTarget.Online) target.mediaKey.code
                            else if (torrentTarget == null) subtitleKeyword(query) else {
                                val name = container.playerController.torrentFileName(playbackHost, torrentTarget)
                                torrentSubtitleKeyword(name, query, torrentTarget.file.torrentId, torrentCard?.title)
                            }
                            subtitleTab = tab
                        }
                    },
                )
            }
        }
    }

    override fun onStop() {
        if (hasPlaybackTarget && !isChangingConfigurations && !isFinishing) {
            container.dispatchPlayerHost { pauseForBackground(playbackHost) }
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (hasPlaybackTarget) {
            val playback = container.playerController.state.value
            if (playback.target == parseTarget(intent)) {
                outState.putLong(STATE_POSITION_MS, playback.positionMs)
                outState.putBoolean(STATE_PAUSED, playback.phase == PlaybackPhase.PAUSED)
            } else {
                outState.putLong(STATE_POSITION_MS, intent.getLongExtra(EXTRA_RESUME_MS, 0L))
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (hasPlaybackTarget) container.dispatchPlayerHost { closeHost(playbackHost) }
        super.onDestroy()
    }

    private fun applySystemBars(immersive: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (immersive) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        private const val EXTRA_KIND = "btplayer.kind"
        private const val EXTRA_TORRENT_ID = "btplayer.torrentId"
        private const val EXTRA_FILE_INDEX = "btplayer.fileIndex"
        private const val EXTRA_ONLINE_KEY = "btplayer.onlineKey"
        private const val EXTRA_ONLINE_COVER = "btplayer.onlineCover"
        private const val EXTRA_LOCAL_ID = "btplayer.localId"
        private const val EXTRA_LOCAL_URI = "btplayer.localUri"
        private const val EXTRA_TITLE = "btplayer.title"
        private const val EXTRA_RESUME_MS = "btplayer.resumeMs"
        private const val STATE_POSITION_MS = "btplayer.savedPositionMs"
        private const val STATE_PAUSED = "btplayer.savedPaused"

        fun createIntent(
            context: Context,
            target: PlaybackTarget,
            title: String,
            resumeAtMs: Long = 0L,
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_RESUME_MS, resumeAtMs)
            when (target) {
                is PlaybackTarget.Torrent -> {
                    putExtra(EXTRA_KIND, "BT")
                    putExtra(EXTRA_TORRENT_ID, target.file.torrentId)
                    putExtra(EXTRA_FILE_INDEX, target.file.fileIndex)
                }
                is PlaybackTarget.Online -> {
                    putExtra(EXTRA_KIND, "ONLINE")
                    putExtra(EXTRA_ONLINE_KEY, target.mediaKey.encoded)
                    putExtra(EXTRA_ONLINE_COVER, onlineCoverValue(target.cover))
                }
                is PlaybackTarget.Local -> {
                    putExtra(EXTRA_KIND, "LOCAL")
                    putExtra(EXTRA_LOCAL_ID, target.importId)
                    putExtra(EXTRA_LOCAL_URI, target.uri.toString())
                }
            }
        }

        private fun parseTarget(intent: Intent?): PlaybackTarget? {
            if (intent == null) return null
            return when (intent.getStringExtra(EXTRA_KIND)) {
                "BT" -> {
                    val torrentId = intent.getStringExtra(EXTRA_TORRENT_ID)?.takeIf { it.isNotBlank() } ?: return null
                    val fileIndex = intent.getIntExtra(EXTRA_FILE_INDEX, -1).takeIf { it >= 0 } ?: return null
                    PlaybackTarget.Torrent(TorrentFileRef(torrentId, fileIndex))
                }
                "ONLINE" -> onlineTarget(intent.getStringExtra(EXTRA_ONLINE_KEY),
                    intent.getStringExtra(EXTRA_TITLE).orEmpty(), intent.getStringExtra(EXTRA_ONLINE_COVER))
                "LOCAL" -> {
                    val importId = intent.getStringExtra(EXTRA_LOCAL_ID)?.takeIf { it.isNotBlank() } ?: return null
                    val uriText = intent.getStringExtra(EXTRA_LOCAL_URI)?.takeIf { it.isNotBlank() } ?: return null
                    PlaybackTarget.Local(importId, Uri.parse(uriText))
                }
                else -> null
            }
        }
    }
}
