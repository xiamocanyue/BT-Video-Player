package com.btplayer.app.ui.preview

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.PreviewEndReason
import com.btplayer.app.core.model.PreviewFrameItem
import com.btplayer.app.core.model.PreviewJobState
import com.btplayer.app.core.model.PreviewSlotState
import com.btplayer.app.core.model.PreviewSlotStatus
import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import com.btplayer.app.domain.PreviewState
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.formatBytes
import com.btplayer.app.ui.components.formatDuration
import com.btplayer.app.ui.components.formatSpeed
import com.btplayer.app.ui.components.progressFraction
import com.btplayer.app.ui.theme.LocalBtPalette
import com.btplayer.app.ui.waitingForDataHint
import com.btplayer.app.ui.waitingForDataText

/**
 * Pins preview frames to their fixed [PreviewFrameItem.sampleIndex] slots (0 until [targetCount]).
 * Legacy cached frames without [PreviewFrameItem.sampleIndex] fill remaining empty slots sequentially.
 */
internal fun mapPreviewFramesToSlots(frames: List<PreviewFrameItem>, targetCount: Int): List<PreviewFrameItem?> {
    if (targetCount <= 0) return emptyList()
    val slots = arrayOfNulls<PreviewFrameItem>(targetCount)
    val legacy = mutableListOf<PreviewFrameItem>()
    for (frame in frames) {
        val idx = frame.sampleIndex
        if (idx != null && idx in 0 until targetCount && slots[idx] == null) {
            slots[idx] = frame
        } else {
            legacy.add(frame)
        }
    }
    var legacyPos = 0
    for (i in 0 until targetCount) {
        if (slots[i] == null && legacyPos < legacy.size) {
            slots[i] = legacy[legacyPos++]
        }
    }
    return slots.toList()
}

@Composable
fun PreviewFramesScreen(
    title: String,
    code: String?,
    previewState: PreviewState,
    onBack: () -> Unit,
    onCancelPreview: () -> Unit,
    onRetryPreview: () -> Unit = {},
    onRelaxBudgetPreview: () -> Unit = {},
    onPlayNow: () -> Unit,
    onPinDownload: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
    downloadDiagnostics: TorrentRuntimeDiagnostics? = null,
) {
    val palette = LocalBtPalette.current
    var zoomFrame by remember { mutableStateOf<PreviewFrameItem?>(null) }

    val job: PreviewJobState? = when (previewState) {
        is PreviewState.Running -> previewState.job
        is PreviewState.Finished -> previewState.job
        else -> null
    }
    val frames = job?.frames.orEmpty()
    val targetCount = job?.targetCount ?: 10
    val pinnedSlots = remember(frames, targetCount) { mapPreviewFramesToSlots(frames, targetCount) }
    val slotStateByIndex = remember(job?.slotStates) {
        job?.slotStates?.associateBy { it.slotIndex }.orEmpty()
    }
    val uiLoadOutcome = remember(job?.file) { mutableStateMapOf<Int, Boolean>() }
    val uiLoadedCount = uiLoadOutcome.values.count { it }
    val uiFailedCount = uiLoadOutcome.values.count { !it }

    val isRunning = previewState is PreviewState.Running
    val waitingForData = isRunning && job != null && (job.waitingForData ||
        downloadDiagnostics?.download?.waitingFiles?.contains(job.file.fileIndex) == true)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = palette.inkPrimary)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title.ifBlank { "10 帧预览" },
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = code?.let { "$it · 10 帧渐进预览" } ?: "10 帧渐进预览",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
            IconButton(onClick = onShare) {
                Icon(Icons.Outlined.Share, contentDescription = "分享", tint = palette.accent)
            }
        }

        // Budget & Status Header
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            BtSectionCard(padding = PaddingValues(12.dp)) {
                val used = job?.budgetBytesUsed ?: 0L
                val limit = job?.budgetBytesLimit ?: (32L * 1024 * 1024)
                val unlimited = job?.unlimitedBudget == true
                val expandedHeadTailBytes = job?.expandedHeadTailBudgetBytes
                val pieceLen = job?.pieceLengthBytes
                val speed = job?.downloadBytesPerSecond ?: 0L
                val isUnsupportedFormat = previewState is PreviewState.Failed &&
                    previewState.error.code == "PREVIEW_UNSUPPORTED"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (waitingForData) waitingForDataText(downloadDiagnostics, speed)
                        else statusText(previewState, frames.size, targetCount),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = if (previewState is PreviewState.Failed) palette.danger else palette.inkPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (isRunning) {
                        Text(
                            text = "取消",
                            fontSize = 12.sp,
                            color = palette.danger,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(onClick = onCancelPreview)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                if (waitingForData) job?.statusHint?.let {
                    Text(it, color = palette.inkPrimary, fontSize = 12.sp)
                }
                if (waitingForData) waitingForDataHint(downloadDiagnostics)?.let {
                    Text(it, color = palette.inkMuted, fontSize = 11.sp)
                }
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = {
                        if (unlimited) progressFraction(frames.size.toLong(), targetCount.toLong())
                        else progressFraction(used, limit)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    color = palette.accent,
                    trackColor = palette.insetSurface,
                )
                Spacer(Modifier.height(5.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (unlimited) {
                            "不限预算（复用下载）· 已拉 ${formatBytes(used)}"
                        } else {
                            "预算 ${formatBytes(used)} / ${formatBytes(limit)}"
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.inkMuted,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val uiBadge = if (uiFailedCount > 0) " · 显示失败 $uiFailedCount"
                    else if (uiLoadedCount > 0 && uiLoadedCount != frames.size) " · 已显 $uiLoadedCount"
                    else ""
                    Text(
                        text = if (isRunning && speed > 0L) "${formatSpeed(speed)} · ${frames.size}/$targetCount$uiBadge"
                        else "${frames.size}/$targetCount 帧$uiBadge",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.accent,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (expandedHeadTailBytes != null && expandedHeadTailBytes > 0L && !unlimited) {
                    val expandedMb = ((expandedHeadTailBytes + 512L * 1024L) / (1024L * 1024L)).coerceAtLeast(1L)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "已自动放宽预算以下载头尾，约 $expandedMb MB（抽帧部分仍受原预算限制）",
                        fontSize = 11.sp,
                        color = palette.accent,
                    )
                }
                if (pieceLen != null && pieceLen >= 8L * 1024 * 1024) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (unlimited) {
                            "当前视频单分片 ${formatBytes(pieceLen)}（大视频分片），拉取分片将直接保留为下载进度。"
                        } else {
                            "当前视频单分片高达 ${formatBytes(pieceLen)}，默认预览预算可能仅够部分帧；可放宽预算或直接加入下载。"
                        },
                        fontSize = 11.sp,
                        color = palette.warning,
                    )
                }
                if (isUnsupportedFormat) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "当前容器或编码不被系统预览解码器支持（常见于 AVI/FLV/RMVB/WMV/VOB 或部分 10-bit HEVC），可直接使用内置 mpv 播放器播放。",
                        fontSize = 11.sp,
                        color = palette.warning,
                    )
                }
                val canRelax = previewState is PreviewState.Finished &&
                    previewState.job.endReason == PreviewEndReason.BYTE_BUDGET &&
                    !unlimited
                val canRetry = (previewState is PreviewState.Failed && !isUnsupportedFormat) ||
                    (previewState is PreviewState.Finished && frames.size < targetCount && previewState.job.endReason != PreviewEndReason.COMPLETE)
                if (isUnsupportedFormat || canRelax || canRetry) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isUnsupportedFormat) {
                            CompactPillButton(
                                label = "直接播放",
                                icon = Icons.Outlined.PlayArrow,
                                primary = true,
                                onClick = onPlayNow,
                            )
                        }
                        if (canRelax) {
                            CompactPillButton(
                                label = "放宽预算加载全部 $targetCount 帧",
                                icon = Icons.Outlined.Download,
                                primary = true,
                                onClick = onRelaxBudgetPreview,
                            )
                        }
                        if (canRetry) {
                            CompactPillButton(
                                label = if (frames.isEmpty()) "重试预览" else "重试缺失画面",
                                icon = Icons.Outlined.Refresh,
                                primary = !canRelax && !isUnsupportedFormat,
                                onClick = onRetryPreview,
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // 2x5 Fixed-Slot Progressive Frame Grid (pinned by sampleIndex)
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(targetCount) { slotIndex ->
                val frame = pinnedSlots.getOrNull(slotIndex)
                val slotState = slotStateByIndex[slotIndex]
                FrameSlotCard(
                    slotIndex = slotIndex,
                    frame = frame,
                    slotState = slotState,
                    isRunning = isRunning,
                    uiLoadFailed = uiLoadOutcome[slotIndex] == false,
                    onImageLoaded = { success ->
                        val prev = uiLoadOutcome[slotIndex]
                        if (prev != success) {
                            uiLoadOutcome[slotIndex] = success
                            DiagnosticLog.i("BtPreview", "UI slot=$slotIndex displayed=$success")
                        }
                    },
                    onClick = { if (frame != null) zoomFrame = frame },
                )
            }
        }

        // Bottom Action Bar
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = palette.cardSurface,
            border = BorderStroke(1.dp, palette.hairline),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompactPillButton(
                    label = "立即边下边播",
                    icon = Icons.Outlined.PlayArrow,
                    primary = true,
                    onClick = onPlayNow,
                    modifier = Modifier.weight(1f),
                )
                CompactPillButton(
                    label = "下载到书架",
                    icon = Icons.Outlined.Download,
                    onClick = onPinDownload,
                )
                CompactPillButton(
                    label = "分享",
                    icon = Icons.Outlined.Share,
                    onClick = onShare,
                )
            }
        }
    }

    zoomFrame?.let { selected ->
        Dialog(
            onDismissRequest = { zoomFrame = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.92f))
                    .clickable { zoomFrame = null },
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = selected.imageUri,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                )
                IconButton(
                    onClick = { zoomFrame = null },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(12.dp),
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = Color.White)
                }
                Text(
                    text = formatDuration(selected.timestampMs),
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 24.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun FrameSlotCard(
    slotIndex: Int,
    frame: PreviewFrameItem?,
    slotState: PreviewSlotState?,
    isRunning: Boolean,
    uiLoadFailed: Boolean,
    onImageLoaded: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val palette = LocalBtPalette.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.insetSurface)
            .clickable(enabled = frame != null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            AsyncImage(
                model = frame.imageUri,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onSuccess = { onImageLoaded(true) },
                onError = { onImageLoaded(false) },
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                text = "#${slotIndex + 1}",
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                color = Color.White.copy(alpha = 0.9f),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
            Text(
                text = if (uiLoadFailed) "图片加载失败" else formatDuration(frame.timestampMs),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = if (uiLoadFailed) Color(0xFFF87171) else Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        } else if (isRunning && slotState?.status == PreviewSlotStatus.DECODING) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = palette.accent,
                )
                Text(
                    text = "#${slotIndex + 1} · 抽取中",
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = palette.accent,
                )
            }
        } else {
            val statusLabel = when (slotState?.status) {
                PreviewSlotStatus.READY -> if (isRunning) "待抽取" else "待重试"
                PreviewSlotStatus.RETRYABLE -> {
                    val miss = slotState.missingPieces.firstOrNull()
                    if (miss != null) "等片 #$miss · 重试" else "等待重试"
                }
                PreviewSlotStatus.PENDING_PIECES -> {
                    val miss = slotState.missingPieces.firstOrNull()
                    if (isRunning && miss != null) "等待片 #$miss" else if (isRunning) "等待分片" else "未就绪"
                }
                PreviewSlotStatus.TERMINAL -> "未出图"
                else -> if (isRunning) "等待分片" else "未出图"
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Icon(Icons.Outlined.Image, contentDescription = null, tint = palette.inkMuted, modifier = Modifier.size(18.dp))
                Text(
                    text = "#${slotIndex + 1} · $statusLabel",
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = palette.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun statusText(state: PreviewState, count: Int, target: Int): String = when (state) {
    PreviewState.Idle -> "准备开始预览"
    is PreviewState.Running -> state.job.statusHint?.takeIf { it.isNotBlank() }
        ?: "正在渐进抽帧 ($count/$target)…"
    is PreviewState.Failed -> "预览失败：${state.error.message ?: state.error.code}"
    is PreviewState.Finished -> when (state.job.endReason) {
        PreviewEndReason.PLAYBACK_ACTIVE -> "$count/$target · BT 流式播放中，请在播放结束后重试预览"
        PreviewEndReason.COMPLETE -> "$count/$target · 预览完成"
        PreviewEndReason.BYTE_BUDGET -> "$count/$target · 已达预览流量上限（可放宽预算或直接播放）"
        PreviewEndReason.DEADLINE,
        PreviewEndReason.PIECE_UNAVAILABLE -> "$count/$target · 节点长时间无新分片，可重试或直接播放"
        PreviewEndReason.CANCELLED -> "$count/$target · 已取消预览"
        PreviewEndReason.ERROR -> "$count/$target · 部分画面提取失败，已保留成功画面"
        null -> "$count/$target · 预览结束"
    }
}
