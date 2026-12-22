package com.btplayer.app.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.btplayer.app.core.model.CoverRef
import java.io.File

data class ViewerImageItem(
    val fileIndex: Int,
    val displayName: String,
    val localPath: String?,
    val isComplete: Boolean,
    val sourceCover: CoverRef? = null,
)

@Composable
fun ImageViewerScreen(
    images: List<ViewerImageItem>,
    initialIndex: Int,
    onBack: () -> Unit,
    onSaveToGallery: (ViewerImageItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val safeInitial = initialIndex.coerceIn(0, (images.size - 1).coerceAtLeast(0))
    val pagerState = if (images.isNotEmpty()) rememberPagerState(initialPage = safeInitial, pageCount = { images.size }) else null

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (pagerState == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Outlined.BrokenImage, contentDescription = null, tint = Color.White.copy(alpha = 0.6f))
                Text("暂无可查看的图片", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
            }
        } else {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = images[page]
                val file = item.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
                var failed by remember(item) { mutableStateOf(false) }
                var scale by remember(page) { mutableFloatStateOf(1f) }
                var offset by remember(page) { mutableStateOf(Offset.Zero) }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(page) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.1f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        scale = 2.5f
                                    }
                                },
                            )
                        }
                        .pointerInput(item.fileIndex) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                do {
                                    val event = awaitPointerEvent()
                                    if (event.changes.any { it.isConsumed }) break
                                    if (event.changes.count { it.pressed } > 1 || scale > 1f) {
                                        scale = (scale * event.calculateZoom()).coerceIn(1f, 5f)
                                        offset = if (scale > 1f) offset + event.calculatePan() else Offset.Zero
                                        event.changes.filter { it.position != it.previousPosition }.forEach { it.consume() }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val model = item.sourceCover ?: file?.takeIf { item.isComplete }
                    if (model != null && !failed) {
                        AsyncImage(
                            model = model,
                            onError = { failed = true },
                            contentDescription = item.displayName,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = offset.x,
                                    translationY = offset.y,
                                ),
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(24.dp),
                        ) {
                            Icon(Icons.Outlined.BrokenImage, contentDescription = null, tint = Color.White.copy(alpha = 0.6f))
                            Text(
                                text = if (failed) "图片加载失败" else "该图片尚未下载完成，请等待下载完成后查看",
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
        }

        // Top Overlay Bar
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color(0x99000000))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = Color.White)
            }
            val current = pagerState?.let { images.getOrNull(it.currentPage) }
            Text(
                text = current?.displayName ?: "图片查看",
                color = Color.White,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (pagerState != null) {
                Text(
                    text = "${pagerState.currentPage + 1}/${images.size}",
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (current != null && current.isComplete && !current.localPath.isNullOrBlank()) {
                    IconButton(onClick = { onSaveToGallery(current) }) {
                        Icon(
                            imageVector = Icons.Outlined.Download,
                            contentDescription = "保存到相册",
                            tint = Color.White,
                        )
                    }
                }
            }
        }

        // Bottom hint
        Text(
            text = "双指缩放 · 双击放大 · 左右滑切换",
            color = Color.White.copy(alpha = 0.55f),
            fontSize = 11.sp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 14.dp),
        )
    }
}
