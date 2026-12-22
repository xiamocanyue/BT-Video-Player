package com.btplayer.app.ui.player

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AspectRatio
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FastForward
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Forward10
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Replay10
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleLockBounds
import com.btplayer.app.data.settings.SubtitleRenderStyle
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.domain.PlaybackState
import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import com.btplayer.app.engine.player.secondarySubtitlePosition
import com.btplayer.app.ui.playbackBufferDetail
import com.btplayer.app.ui.playbackPlayableLabel
import com.btplayer.app.ui.playbackWaitingTitle
import com.btplayer.app.ui.waitingForDataHint
import com.btplayer.app.ui.waitingForDataText
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.components.formatDuration
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong

enum class PlayerAspectMode(val label: String) { FIT("适应"), CROP("裁剪铺满"), STRETCH("拉伸铺满") }

private enum class DragGestureAxis { NONE, BRIGHTNESS, VOLUME, SEEK }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PlayerScreen(
    title: String,
    subtitleAppearance: SubtitleAppearance,
    applySubtitleStyle: suspend (SubtitleRenderStyle) -> Unit,
    saveSubtitleAppearance: suspend (SubtitleAppearance) -> Unit,
    state: PlaybackState,
    subtitleTracks: List<SubtitleTrackInfo>,
    platformSubtitle: String?,
    supportsSubtitleSync: Boolean,
    isPinnedToBookshelf: Boolean,
    isDownloadPausedWhileStreaming: Boolean,
    brightnessFraction: Float,
    volumeFraction: Float,
    playbackSpeed: Float,
    aspectMode: PlayerAspectMode,
    subtitleDelayMs: Long,
    subtitleScale: Float,
    surfaceEpoch: Long,
    cachedRanges: List<CachedRangeSegment> = emptyList(),
    cachedRangesEstimated: Boolean = false,
    snapRanges: List<CachedRangeSegment>? = null,
    onSurfaceAttached: (Surface, Long) -> Unit,
    onSurfaceSizeChanged: (Long, Int, Int) -> Unit,
    onSurfaceDetached: (Long) -> Unit,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onTogglePause: () -> Unit,
    onSeekCommit: (Long) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onAspectModeCycle: () -> Unit,
    onToggleOrientation: () -> Unit,
    onBrightnessChange: (Float) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onPinDownload: () -> Unit,
    onSecondaryPosition: suspend (Int) -> Unit,
    onSelectSecondarySubtitle: ((Long?) -> Unit)?,
    onSelectSubtitleTrack: (Long?) -> Unit,
    onResetSubtitleSettings: () -> Unit,
    onPickLocalSubtitle: () -> Unit,
    onChangeSubtitleEncoding: (Long) -> Unit,
    onSubtitleDelayChange: (Long) -> Unit,
    onSubtitleScaleChange: (Float) -> Unit,
    onSearchOnlineSubtitles: (String) -> Unit,
    modifier: Modifier = Modifier,
    torrentPlayback: Boolean = false,
    downloadDiagnostics: TorrentRuntimeDiagnostics? = null,
) {
    val palette = LocalBtPalette.current
    val density = LocalDensity.current
    val edgeSafePx = with(density) { 24.dp.toPx() }
    val surfaceGenCounter = remember { AtomicLong(0L) }

    var hudVisible by remember { mutableStateOf(true) }
    var playerHeight by remember { mutableIntStateOf(0) }
    var controlsHeight by remember { mutableIntStateOf(0) }
    var platformTopHeight by remember { mutableIntStateOf(0) }
    var lockSize by remember { mutableStateOf(IntSize.Zero) }
    val subtitleStyle = subtitleAppearance.renderStyle(playerHeight, controlsHeight)
    LaunchedEffect(subtitleStyle) { applySubtitleStyle(subtitleStyle) }
    var isLocked by remember { mutableStateOf(false) }
    var showSubtitleSheet by remember { mutableStateOf(false) }
    var showSubtitleAppearance by remember { mutableStateOf(false) }
    var showSpeedPicker by remember { mutableStateOf(false) }
    var isLongPressBoost by remember { mutableStateOf(false) }
    var preBoostSpeed by remember { mutableFloatStateOf(1.0f) }

    // Seek scrubbing with preview bubble + release commit
    var draggingSlider by remember { mutableStateOf(false) }
    var previewSeekMs by remember { mutableLongStateOf(0L) }
    var seekDeltaMs by remember { mutableLongStateOf(0L) }
    var previewSnappedToCached by remember { mutableStateOf(false) }
    var hudOverlayHint by remember { mutableStateOf<String?>(null) }

    var overlayHeight by remember { mutableIntStateOf(0) }
    var topBarHeight by remember { mutableIntStateOf(0) }
    if (subtitleTracks.any { it.isSecondary }) {
        val position = secondarySubtitlePosition(overlayHeight, topBarHeight)
        LaunchedEffect(position) { onSecondaryPosition(position) }
    }

    val durationMs = state.durationMs?.takeIf { it > 0L } ?: 0L
    val shownPositionMs = if (draggingSlider) previewSeekMs else state.positionMs

    val latestPhase by rememberUpdatedState(state.phase)
    val latestPositionMs by rememberUpdatedState(state.positionMs)
    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestSpeed by rememberUpdatedState(playbackSpeed)
    val latestBrightness by rememberUpdatedState(brightnessFraction)
    val latestVolume by rememberUpdatedState(volumeFraction)
    val latestOnTogglePause by rememberUpdatedState(onTogglePause)
    val latestOnSpeedChange by rememberUpdatedState(onSpeedChange)
    val latestOnSeekCommit by rememberUpdatedState(onSeekCommit)
    val latestOnBrightnessChange by rememberUpdatedState(onBrightnessChange)
    val latestOnVolumeChange by rememberUpdatedState(onVolumeChange)

    val triggerAspectCycle: () -> Unit = {
        val values = PlayerAspectMode.entries
        val next = values[(values.indexOf(aspectMode) + 1) % values.size]
        hudOverlayHint = "画面：${next.label}"
        onAspectModeCycle()
    }

    val quickJump: (Long) -> Unit = { deltaMs ->
        if (durationMs > 0L) {
            // V7-38: same snapping as scrubbing, limited to the button's direction and one step from the raw target.
            val jump = snapQuickJumpTarget(shownPositionMs, deltaMs, durationMs, cachedRanges, snapRanges)
            val target = jump.targetMs
            onSeekCommit(target)
            hudOverlayHint = if (jump.snapped) {
                if (cachedRangesEstimated) {
                    "已吸附至已缓冲片段 ${formatDuration(target)} · 位置为估算"
                } else {
                    "已吸附至已缓冲片段 ${formatDuration(target)}"
                }
            } else if (deltaMs >= 0L) "+${deltaMs / 1000L}s · ${formatDuration(target)}"
            else "${deltaMs / 1000L}s · ${formatDuration(target)}"
        }
    }

    LaunchedEffect(hudVisible, state.phase, isLocked, draggingSlider, showSpeedPicker) {
        if (hudVisible && state.phase == PlaybackPhase.PLAYING && !isLocked && !draggingSlider && !showSpeedPicker) {
            delay(4_500L)
            hudVisible = false
        }
    }

    LaunchedEffect(hudOverlayHint) {
        if (hudOverlayHint != null) {
            delay(1_200L)
            hudOverlayHint = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            // Keep both libmpv's in-surface subtitles and controls clear of bottom or side navigation.
            .navigationBarsPadding(),
    ) {
        // Video SurfaceView with monotonic surface generation tracking
        key(surfaceEpoch) {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            private var currentGen = 0L
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                currentGen = surfaceGenCounter.incrementAndGet()
                                onSurfaceAttached(holder.surface, currentGen)
                            }
                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                if (currentGen > 0L) onSurfaceSizeChanged(currentGen, width, height)
                            }
                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                if (currentGen > 0L) onSurfaceDetached(currentGen)
                            }
                        })
                    }
                },
                modifier = Modifier.fillMaxSize().onSizeChanged { playerHeight = it.height },
            )
        }

        // libmpv renders its own subtitles. MediaPlayer delivers external SRT via timed text.
        if (!platformSubtitle.isNullOrBlank()) {
            val available = subtitleStyle.platformHeightPx(playerHeight, platformTopHeight, controlsHeight)
            val bottomGap = if (controlsHeight > 0) 8.dp else 36.dp
            val lock = if (lockSize.width > 0) {
                val captionBottom = platformTopHeight + available - with(density) { bottomGap.roundToPx() }
                val top = (playerHeight - lockSize.height) / 2 - captionBottom
                SubtitleLockBounds(lockSize.width, top, top + lockSize.height)
            } else null
            // BasicText can reuse the smaller font for an unchanged cue when the bars close.
            key(available, lock) {
                StyledSubtitle(
                    platformSubtitle, subtitleStyle, subtitleScale,
                    Modifier.padding(top = with(density) { platformTopHeight.toDp() })
                        .height(with(density) { available.toDp() })
                        .padding(bottom = bottomGap),
                    lock = lock,
                )
            }
        }

        // Gesture overlay with 24dp edge safe zone so system back swipe is never hijacked
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(isLocked) {
                    detectTapGestures(
                        onTap = {
                            if (showSpeedPicker) {
                                showSpeedPicker = false
                            } else {
                                hudVisible = !hudVisible
                            }
                        },
                        onDoubleTap = {
                            if (!isLocked) latestOnTogglePause()
                        },
                        onLongPress = {
                            if (!isLocked && (latestPhase == PlaybackPhase.PLAYING || latestPhase == PlaybackPhase.BUFFERING)) {
                                preBoostSpeed = latestSpeed
                                isLongPressBoost = true
                                latestOnSpeedChange(2.0f)
                            }
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (isLongPressBoost) {
                                isLongPressBoost = false
                                latestOnSpeedChange(preBoostSpeed)
                            }
                        },
                    )
                }
                .pointerInput(isLocked) {
                    var axis = DragGestureAxis.NONE
                    var startX = 0f
                    var dragStartSeekMs = 0L
                    var accumSeekMs = 0L
                    var localBrightness = 0.5f
                    var localVolume = 0.5f
                    detectDragGestures(
                        onDragStart = { offset ->
                            axis = DragGestureAxis.NONE
                            startX = offset.x
                            dragStartSeekMs = latestPositionMs
                            accumSeekMs = latestPositionMs
                            localBrightness = latestBrightness
                            localVolume = latestVolume
                        },
                        onDragEnd = {
                            if (axis == DragGestureAxis.SEEK && !isLocked && latestDurationMs > 0L) {
                                draggingSlider = false
                                seekDeltaMs = 0L
                                latestOnSeekCommit(previewSeekMs)
                            }
                            axis = DragGestureAxis.NONE
                        },
                        onDragCancel = {
                            draggingSlider = false
                            seekDeltaMs = 0L
                            axis = DragGestureAxis.NONE
                        },
                        onDrag = { change, dragAmount ->
                            if (isLocked) return@detectDragGestures
                            val width = size.width.toFloat().coerceAtLeast(1f)
                            val height = size.height.toFloat().coerceAtLeast(1f)
                            // Ignore edge-back safe zone on initial touch
                            if (axis == DragGestureAxis.NONE && (startX < edgeSafePx || startX > width - edgeSafePx)) {
                                return@detectDragGestures
                            }
                            if (axis == DragGestureAxis.NONE) {
                                axis = if (abs(dragAmount.x) > abs(dragAmount.y)) {
                                    DragGestureAxis.SEEK
                                } else if (startX < width / 2f) {
                                    DragGestureAxis.BRIGHTNESS
                                } else {
                                    DragGestureAxis.VOLUME
                                }
                            }
                            change.consume()
                            when (axis) {
                                DragGestureAxis.BRIGHTNESS -> {
                                    localBrightness = (localBrightness - dragAmount.y / (height * 0.7f)).coerceIn(0.05f, 1f)
                                    latestOnBrightnessChange(localBrightness)
                                    hudOverlayHint = "亮度 ${(localBrightness * 100).toInt()}%"
                                }
                                DragGestureAxis.VOLUME -> {
                                    localVolume = (localVolume - dragAmount.y / (height * 0.7f)).coerceIn(0f, 1f)
                                    latestOnVolumeChange(localVolume)
                                    hudOverlayHint = "音量 ${(localVolume * 100).toInt()}%"
                                }
                                DragGestureAxis.SEEK -> {
                                    val totalMs = latestDurationMs
                                    if (totalMs > 0L) {
                                        draggingSlider = true
                                        val spanMs = (totalMs * 0.15f).coerceIn(30_000f, 180_000f)
                                        val deltaMs = (dragAmount.x / width * spanMs).roundToLong()
                                        accumSeekMs = (accumSeekMs + deltaMs).coerceIn(0L, totalMs)
                                        previewSeekMs = accumSeekMs
                                        seekDeltaMs = accumSeekMs - dragStartSeekMs
                                    }
                                }
                                DragGestureAxis.NONE -> Unit
                            }
                        },
                    )
                },
        )

        // Buffering / Opening indicator or Error notice
        if (state.phase == PlaybackPhase.OPENING || state.phase == PlaybackPhase.BUFFERING) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CircularProgressIndicator(color = palette.accent, strokeWidth = 3.dp)
                Text(
                    text = if (torrentPlayback) playbackWaitingTitle(state, downloadDiagnostics)
                    else if (state.phase == PlaybackPhase.OPENING) "正在缓冲起播…" else "缓冲分片中…",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (torrentPlayback) {
                    Text(
                        text = playbackBufferDetail(state, downloadDiagnostics),
                        color = Color.White.copy(alpha = 0.88f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    waitingForDataHint(downloadDiagnostics)?.let {
                        Text(it, color = Color.White.copy(alpha = 0.75f), fontSize = 11.sp)
                    }
                }
            }
        } else if (state.phase == PlaybackPhase.FAILED && state.error != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("播放失败", color = Color(0xFFF87171), fontWeight = FontWeight.SemiBold)
                Text(
                    text = state.error.message ?: state.error.code,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp,
                )
                TextButton(onClick = onRetry) { Text("从当前位置重试", color = palette.accent) }
            }
        }

        // Prominent centered Seek Preview Bubble while scrubbing bar or swiping horizontally
        if (draggingSlider && durationMs > 0L) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "${formatDuration(previewSeekMs)} / ${formatDuration(durationMs)}",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                if (abs(seekDeltaMs) >= 1_000L) {
                    val deltaSec = seekDeltaMs / 1_000L
                    Text(
                        text = if (deltaSec > 0) "+${deltaSec}s" else "${deltaSec}s",
                        color = palette.accent,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    )
                }
                if (previewSnappedToCached) {
                    Text(
                        text = if (cachedRangesEstimated) "已吸附至已缓冲片段 · 位置为估算" else "已吸附至已缓冲片段",
                        color = Color(0xFF4ADE80),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                } else if (cachedRangesEstimated && cachedRanges.isNotEmpty()) {
                    Text(
                        text = "缓冲位置为估算",
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 11.sp,
                    )
                }
            }
        }

        // 2x Long-Press Speed Pill or Gesture Hint Pill
        val centerHint = if (isLongPressBoost) "2.0x 倍速播放中" else hudOverlayHint
        if (centerHint != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 56.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (isLongPressBoost) {
                    Icon(Icons.Outlined.FastForward, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
                }
                Text(centerHint, color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
        }

        // Download paused while streaming banner
        if (isDownloadPausedWhileStreaming && state.phase == PlaybackPhase.PLAYING && centerHint == null) {
            Text(
                text = "仅下载播放所需分片",
                color = Color(0xFFFBBF24),
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 12.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }

        // HUD Overlay
        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(modifier = Modifier.fillMaxSize().onSizeChanged { overlayHeight = it.height }) {
                if (!isLocked) {
                    // Top Bar
                    DisposableEffect(Unit) { onDispose { topBarHeight = 0 } }
                    Row(
                        modifier = Modifier
                            .onSizeChanged { platformTopHeight = it.height }
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .onSizeChanged { topBarHeight = it.height }
                            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)))
                            .statusBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = Color.White)
                        }
                        Text(
                            text = title,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (!isPinnedToBookshelf) {
                            CompactPillButton(
                                label = "存到书架",
                                icon = Icons.Outlined.Download,
                                primary = true,
                                onClick = onPinDownload,
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        IconButton(onClick = { showSubtitleSheet = true }) {
                            Icon(Icons.Outlined.Subtitles, contentDescription = "字幕", tint = Color.White)
                        }
                        IconButton(onClick = triggerAspectCycle) {
                            Icon(Icons.Outlined.AspectRatio, contentDescription = aspectMode.label, tint = Color.White)
                        }
                        IconButton(onClick = onToggleOrientation) {
                            Icon(Icons.Outlined.ScreenRotation, contentDescription = "横竖屏切换", tint = Color.White)
                        }
                    }

                    // Bottom Control Bar
                    // Wait for the fade-out to finish before returning captions to the saved position.
                    DisposableEffect(Unit) {
                        onDispose {
                            controlsHeight = 0
                            platformTopHeight = 0
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .onSizeChanged { controlsHeight = it.height }
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.86f))))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        if (showSpeedPicker) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.72f))
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speedOption ->
                                        val selected = abs(speedOption - playbackSpeed) < 0.05f
                                        Text(
                                            text = "${speedOption}x",
                                            color = if (selected) Color.White else Color.White.copy(alpha = 0.78f),
                                            fontSize = 12.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(if (selected) palette.accent else Color.Transparent)
                                                .clickable {
                                                    showSpeedPicker = false
                                                    onSpeedChange(speedOption)
                                                    hudOverlayHint = "倍速：${speedOption}x"
                                                }
                                                .padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                        }

                        if (torrentPlayback && (state.continuousPlayableMs != null || cachedRangesEstimated && cachedRanges.isNotEmpty())) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = playbackPlayableLabel(state.continuousPlayableMs, state.continuousPlayableEstimated),
                                    color = Color.White.copy(alpha = 0.78f),
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                                if (cachedRangesEstimated && cachedRanges.isNotEmpty()) {
                                    Text(
                                        text = "已缓冲区间位置为估算",
                                        color = Color.White.copy(alpha = 0.65f),
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                        } else if (cachedRangesEstimated && cachedRanges.isNotEmpty()) {
                            Text(
                                text = "已缓冲区间位置为估算",
                                color = Color.White.copy(alpha = 0.68f),
                                fontSize = 10.sp,
                                modifier = Modifier.padding(bottom = 2.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = formatDuration(shownPositionMs),
                                color = Color.White,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                            PlayerSeekBar(
                                fraction = if (durationMs > 0L) (shownPositionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
                                cachedRanges = cachedRanges,
                                enabled = durationMs > 0L,
                                isDragging = draggingSlider,
                                accentColor = palette.accent,
                                onScrubStart = { frac ->
                                    if (durationMs > 0L) {
                                        draggingSlider = true
                                        val snap = snapSeekFractionToCached(frac, cachedRanges, snapRanges)
                                        val target = (snap.fraction * durationMs).roundToLong().coerceIn(0L, durationMs)
                                        previewSeekMs = target
                                        previewSnappedToCached = snap.snapped
                                        seekDeltaMs = target - state.positionMs
                                    }
                                },
                                onScrubMove = { frac ->
                                    if (durationMs > 0L) {
                                        val snap = snapSeekFractionToCached(frac, cachedRanges, snapRanges)
                                        val target = (snap.fraction * durationMs).roundToLong().coerceIn(0L, durationMs)
                                        previewSeekMs = target
                                        previewSnappedToCached = snap.snapped
                                        seekDeltaMs = target - state.positionMs
                                    }
                                },
                                onScrubCommit = { frac ->
                                    if (durationMs > 0L) {
                                        val snap = snapSeekFractionToCached(frac, cachedRanges, snapRanges)
                                        val target = (snap.fraction * durationMs).roundToLong().coerceIn(0L, durationMs)
                                        previewSeekMs = target
                                        draggingSlider = false
                                        previewSnappedToCached = false
                                        seekDeltaMs = 0L
                                        if (snap.snapped) {
                                            hudOverlayHint = if (cachedRangesEstimated) {
                                                "已吸附至已缓冲片段 ${formatDuration(target)} · 位置为估算"
                                            } else {
                                                "已吸附至已缓冲片段 ${formatDuration(target)}"
                                            }
                                        }
                                        onSeekCommit(target)
                                    }
                                },
                                onScrubCancel = {
                                    draggingSlider = false
                                    previewSnappedToCached = false
                                    seekDeltaMs = 0L
                                },
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatDuration(state.durationMs),
                                color = Color.White.copy(alpha = 0.78f),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                IconButton(onClick = { quickJump(-QUICK_JUMP_STEP_MS) }) {
                                    Icon(
                                        imageVector = Icons.Outlined.Replay10,
                                        contentDescription = "快退 10 秒",
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                                IconButton(onClick = onTogglePause) {
                                    val pause = state.phase.offersPauseAction
                                    Icon(
                                        imageVector = if (pause) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                        contentDescription = if (pause) "暂停" else "播放",
                                        tint = Color.White,
                                        modifier = Modifier.size(30.dp),
                                    )
                                }
                                IconButton(onClick = { quickJump(QUICK_JUMP_STEP_MS) }) {
                                    Icon(
                                        imageVector = Icons.Outlined.Forward10,
                                        contentDescription = "快进 10 秒",
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = aspectMode.label,
                                    color = Color.White.copy(alpha = 0.9f),
                                    fontSize = 12.sp,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.14f))
                                        .clickable(onClick = triggerAspectCycle)
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                                Text(
                                    text = "${playbackSpeed}x",
                                    color = if (showSpeedPicker) Color.White else palette.accent,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (showSpeedPicker) palette.accent else Color.White.copy(alpha = 0.14f))
                                        .clickable { showSpeedPicker = !showSpeedPicker }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                // Screen Lock Toggle on left center
                DisposableEffect(Unit) { onDispose { lockSize = IntSize.Zero } }
                IconButton(
                    onClick = { isLocked = !isLocked },
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .onSizeChanged { lockSize = it }
                        .padding(start = 14.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                ) {
                    Icon(
                        imageVector = if (isLocked) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                        contentDescription = if (isLocked) "解锁屏幕" else "锁定屏幕",
                        tint = if (isLocked) palette.accent else Color.White,
                    )
                }
            }
        }
    }

    if (showSubtitleAppearance) {
        SubtitleAppearanceDialog(subtitleAppearance, saveSubtitleAppearance) { showSubtitleAppearance = false }
    }
    if (showSubtitleSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSubtitleSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.cardSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("字幕控制", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = palette.inkPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactPillButton(
                            label = "本地外挂",
                            icon = Icons.Outlined.FolderOpen,
                            onClick = {
                                showSubtitleSheet = false
                                onPickLocalSubtitle()
                            },
                        )
                        CompactPillButton(
                            label = "搜在线字幕",
                            icon = Icons.Outlined.Search,
                            primary = true,
                            onClick = {
                                showSubtitleSheet = false
                                onSearchOnlineSubtitles(title)
                            },
                        )
                    }
                }

                if (onSelectSecondarySubtitle != null && subtitleTracks.size >= 2) {
                    SecondarySubtitlePicker(subtitleTracks, onSelectSecondarySubtitle)
                }

                // Track List
                val trackLabels = remember(subtitleTracks) { subtitleTrackLabels(subtitleTracks) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    FilterChipPill(
                        label = "关闭字幕",
                        selected = subtitleTracks.none { it.isSelected },
                        onClick = { onSelectSubtitleTrack(null) },
                    )
                    FilterChipPill("重置本片字幕", selected = false, onClick = onResetSubtitleSettings)
                    subtitleTracks.filterNot { it.isBtCompanion }.forEach { track ->
                        FilterChipPill(
                            label = trackLabels.getValue(track.trackId),
                            selected = track.isSelected,
                            onClick = { onSelectSubtitleTrack(track.trackId) },
                        )
                    }
                }

                val companions = subtitleTracks.filter { it.isBtCompanion }
                if (companions.isNotEmpty()) {
                    Text("BT 同名字幕", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        companions.forEach { track ->
                            val name = track.title.orEmpty()
                            FilterChipPill(
                                label = if (name.length > 28) "…" + name.takeLast(27) else name,
                                selected = track.isSelected,
                                onClick = { onSelectSubtitleTrack(track.trackId) },
                            )
                        }
                    }
                }

                val external = subtitleTracks.firstOrNull { it.isSelected && it.isExternal }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        if (external != null) {
                            CompactPillButton(
                                label = "更改外挂字幕编码",
                                primary = true,
                                onClick = {
                                    showSubtitleSheet = false
                                    onChangeSubtitleEncoding(external.trackId)
                                },
                            )
                        } else {
                            Text("选择「本地外挂」后可预览并设置编码", style = MaterialTheme.typography.bodySmall,
                                color = palette.inkMuted)
                        }
                    }
                    CompactPillButton(
                        label = "字幕样式",
                        onClick = {
                            showSubtitleSheet = false
                            showSubtitleAppearance = true
                        },
                    )
                }
                HorizontalDivider(color = palette.hairline)

                SubtitleSyncControls(subtitleDelayMs, supportsSubtitleSync, onSubtitleDelayChange)

                // Scale slider
                Column {
                    Text(
                        text = "字号缩放：${(subtitleScale * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = palette.inkPrimary,
                    )
                    Slider(
                        value = subtitleScale,
                        onValueChange = onSubtitleScaleChange,
                        valueRange = 0.6f..1.8f,
                    )
                }

                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun PlayerSeekBar(
    fraction: Float,
    cachedRanges: List<CachedRangeSegment>,
    enabled: Boolean,
    isDragging: Boolean,
    accentColor: Color,
    onScrubStart: (Float) -> Unit,
    onScrubMove: (Float) -> Unit,
    onScrubCommit: (Float) -> Unit,
    onScrubCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnStart by rememberUpdatedState(onScrubStart)
    val latestOnMove by rememberUpdatedState(onScrubMove)
    val latestOnCommit by rememberUpdatedState(onScrubCommit)
    val latestOnCancel by rememberUpdatedState(onScrubCancel)

    Box(
        modifier = modifier
            .height(40.dp)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { offset ->
                        if (!latestEnabled) return@detectTapGestures
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        latestOnCommit((offset.x / width).coerceIn(0f, 1f))
                    },
                )
            }
            .pointerInput(Unit) {
                var lastFrac = 0f
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (!latestEnabled) return@detectHorizontalDragGestures
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        lastFrac = (offset.x / width).coerceIn(0f, 1f)
                        latestOnStart(lastFrac)
                    },
                    onHorizontalDrag = { change, _ ->
                        if (!latestEnabled) return@detectHorizontalDragGestures
                        change.consume()
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        lastFrac = (change.position.x / width).coerceIn(0f, 1f)
                        latestOnMove(lastFrac)
                    },
                    onDragEnd = {
                        if (!latestEnabled) return@detectHorizontalDragGestures
                        latestOnCommit(lastFrac)
                    },
                    onDragCancel = {
                        latestOnCancel()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
        ) {
            val clamped = fraction.coerceIn(0f, 1f)
            val trackHeight = (if (isDragging) 6.dp else 4.5.dp).toPx()
            val thumbRadius = (if (isDragging) 9.dp else 7.dp).toPx()
            val centerY = size.height / 2f
            val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

            drawRoundRect(
                color = Color.White.copy(alpha = 0.22f),
                topLeft = Offset(0f, centerY - trackHeight / 2f),
                size = Size(size.width, trackHeight),
                cornerRadius = corner,
            )

            // Downloaded / cached BT piece segments (clearly marks regions ready for instant local scrub)
            cachedRanges.forEach { seg ->
                val startX = (size.width * seg.startFraction.coerceIn(0f, 1f))
                val endX = (size.width * seg.endFraction.coerceIn(0f, 1f))
                val segWidth = endX - startX
                if (segWidth > 0f) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.65f),
                        topLeft = Offset(startX, centerY - trackHeight / 2f),
                        size = Size(segWidth, trackHeight),
                        cornerRadius = corner,
                    )
                }
            }

            val activeWidth = (size.width * clamped).coerceIn(0f, size.width)
            if (activeWidth > 0f) {
                drawRoundRect(
                    color = accentColor,
                    topLeft = Offset(0f, centerY - trackHeight / 2f),
                    size = Size(activeWidth, trackHeight),
                    cornerRadius = corner,
                )
            }

            val thumbX = activeWidth.coerceIn(thumbRadius, (size.width - thumbRadius).coerceAtLeast(thumbRadius))
            drawCircle(
                color = Color.White,
                radius = thumbRadius,
                center = Offset(thumbX, centerY),
            )
            drawCircle(
                color = accentColor,
                radius = thumbRadius * 0.55f,
                center = Offset(thumbX, centerY),
            )
        }
    }
}
