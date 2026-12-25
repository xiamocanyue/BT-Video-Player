package com.btplayer.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleColor
import com.btplayer.app.data.settings.SubtitleLockBounds
import com.btplayer.app.data.settings.SubtitlePosition
import com.btplayer.app.data.settings.SubtitleRenderStyle
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val subtitleMargin = 16.dp
private val boxPaddingX = 8.dp
private val boxPaddingY = 3.dp
private const val MIN_FONT_SP = 10.8f // 18 sp at the slider's 60% minimum

private val scaleRange = 0.6f..1.8f

// Round both the label and the slider input so e.g. 1.05f never truncates to 104%.
internal fun subtitleScalePercent(scale: Float): Int = (scale.coerceIn(scaleRange) * 100).roundToInt()

internal fun subtitleTextSizeSp(scale: Float): Float = 18f * scale.coerceIn(scaleRange)

@Composable
private fun SubtitleScalePreview(scale: Float, appearance: SubtitleAppearance, modifier: Modifier) {
    // Reserve a full line at 180% so dragging the slider never moves it down.
    val previewHeight = with(LocalDensity.current) { 48.sp.toDp() } + boxPaddingY * 2
    Box(
        modifier.heightIn(min = maxOf(48.dp, previewHeight)).background(
            Brush.horizontalGradient(listOf(Color(0xFF203455), Color(0xFF406478))),
            RoundedCornerShape(10.dp),
        ),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            "字幕预览",
            style = TextStyle(
                fontSize = subtitleTextSizeSp(scale).sp, lineHeight = (23f / 18f).em,
                color = Color(appearance.color.argb), shadow = Shadow(color = Color.Black, blurRadius = 5f),
            ),
            modifier = Modifier.background(
                if (appearance.darkBackground) Color(0xB8000000) else Color.Transparent, RoundedCornerShape(4.dp),
            ).padding(horizontal = boxPaddingX, vertical = boxPaddingY),
        )
    }
}

@Composable
internal fun SubtitleScaleControls(scale: Float, appearance: SubtitleAppearance, onChange: (Float) -> Unit) {
    val percent = subtitleScalePercent(scale)
    Column(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Keep the slider and encoding action within reach in short landscape windows.
            val inline = maxWidth >= 440.dp * LocalDensity.current.fontScale
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "字号缩放：$percent%",
                        modifier = if (inline) Modifier.padding(end = 12.dp) else Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = LocalBtPalette.current.inkPrimary,
                    )
                    if (inline) SubtitleScalePreview(scale, appearance, Modifier.weight(1f))
                    TextButton(enabled = scale != 1f, onClick = { onChange(1f) }) { Text("重置字号") }
                }
                if (!inline) SubtitleScalePreview(scale, appearance, Modifier.fillMaxWidth())
            }
        }
        Slider(
            value = scale,
            onValueChange = { onChange(subtitleScalePercent(it) / 100f) },
            valueRange = scaleRange,
            modifier = Modifier.semantics {
                contentDescription = "字幕字号缩放"
                stateDescription = "$percent%"
            },
        )
    }
}

@Composable
internal fun BoxScope.StyledSubtitle(
    text: String,
    appearance: SubtitleRenderStyle,
    scale: Float,
    modifier: Modifier,
    lock: SubtitleLockBounds? = null,
) {
    BoxWithConstraints(
        modifier = modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = subtitleMargin),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val style = TextStyle(
            color = Color(appearance.color.argb), fontSize = subtitleTextSizeSp(scale).sp,
            lineHeight = (23f / 18f).em, textAlign = TextAlign.Center,
            shadow = Shadow(color = Color.Black, blurRadius = 5f),
        )
        var inset = 0.dp
        var requested = subtitleTextSizeSp(scale)
        if (lock != null) {
            val measurer = rememberTextMeasurer()
            with(LocalDensity.current) {
                val width = (constraints.maxWidth - 2 * boxPaddingX.roundToPx()).coerceAtLeast(0)
                val size = measurer.measure(text, style, constraints = Constraints(maxWidth = width)).size
                val extra = lock.sideInset(
                    size.height + 2 * boxPaddingY.roundToPx(), subtitleMargin.roundToPx(), size.width, width,
                )
                if (extra > 0) {
                    // Keep the cue centered and preserve its line breaks before wrapping again.
                    inset = extra.toDp()
                    val ratio = (width - 2 * extra - 1).coerceAtLeast(0).toFloat() / size.width
                    requested = (requested * ratio).coerceAtLeast(MIN_FONT_SP)
                }
            }
        }
        BasicText(
            text = text,
            style = style.copy(fontSize = requested.sp),
            // Keep the slider value as the ceiling and scale line spacing with the text.
            autoSize = if (requested > MIN_FONT_SP) TextAutoSize.StepBased(
                minFontSize = MIN_FONT_SP.sp, maxFontSize = requested.sp, stepSize = 0.5.sp,
            ) else null,
            modifier = Modifier.padding(horizontal = inset)
                .background(if (appearance.darkBackground) Color(0xB8000000) else Color.Transparent, RoundedCornerShape(4.dp))
                .padding(horizontal = boxPaddingX, vertical = boxPaddingY),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleAppearanceDialog(
    current: SubtitleAppearance,
    save: suspend (SubtitleAppearance) -> Unit,
    dismiss: () -> Unit,
) {
    val palette = LocalBtPalette.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(current) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        containerColor = palette.cardSurface,
        title = { Text("字幕样式", color = palette.inkPrimary) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.fillMaxWidth().height(112.dp).background(
                        Brush.linearGradient(listOf(Color(0xFF203455), Color(0xFF658C9E), Color(0xFF33445A))),
                        RoundedCornerShape(12.dp),
                    ),
                ) {
                    StyledSubtitle(
                        "字幕效果预览", draft.renderStyle(), 1f,
                        Modifier.fillMaxHeight(draft.position.percent / 100f).padding(vertical = 10.dp),
                    )
                }
                Text("文字颜色", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitleColor.entries.forEach { color ->
                        FilterChipPill(color.label, color == draft.color, onClick = {
                            if (!saving) draft = draft.copy(color = color)
                        })
                    }
                }
                Text("字幕位置", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitlePosition.entries.forEach { position ->
                        FilterChipPill(position.label, position == draft.position, onClick = {
                            if (!saving) draft = draft.copy(position = position)
                        })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("半透明黑底", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(checked = draft.darkBackground, enabled = !saving,
                        onCheckedChange = { draft = draft.copy(darkBackground = it) })
                }
                Text("应用到所有视频。ASS 等自带样式的字幕可能保留原有颜色和排版。",
                    color = palette.inkSecondary, style = MaterialTheme.typography.bodySmall)
                if (failed) Text("保存失败，请重试", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { draft = SubtitleAppearance() }) { Text("恢复默认") }
            TextButton(enabled = !saving, onClick = dismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                failed = false
                scope.launch {
                    try {
                        save(draft)
                        dismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            }) { Text(if (saving) "保存中…" else "应用") }
        },
    )
}
