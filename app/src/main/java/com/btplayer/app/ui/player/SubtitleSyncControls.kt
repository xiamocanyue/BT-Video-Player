package com.btplayer.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.core.model.isPlatformSrt
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlin.math.abs

private const val MAX_DELAY_MS = 60_000L

internal typealias SubtitleDelayChange = (Long) -> Long

internal fun supportsSubtitleSync(platformPlayer: Boolean, tracks: List<SubtitleTrackInfo>): Boolean =
    !platformPlayer || tracks.any { it.isSelected && it.isPlatformSrt }

internal fun parseSubtitleDelayMs(text: String, early: Boolean): Long? {
    if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
    val ms = text.toLongOrNull()?.takeIf { it <= MAX_DELAY_MS } ?: return null
    return if (early) -ms else ms
}

internal fun nudgeSubtitleDelayMs(delayMs: Long, stepMs: Int): Long =
    (delayMs.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS) + stepMs).coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS)

internal fun subtitleDelayStep(stepMs: Int): SubtitleDelayChange = { current ->
    if (stepMs == 0) 0L else nudgeSubtitleDelayMs(current, stepMs)
}

private fun delayLabel(ms: Long) = when {
    ms < 0 -> "提前 " + abs(ms) + " 毫秒"
    ms > 0 -> "延后 $ms 毫秒"
    else -> "0 毫秒"
}

@Composable
internal fun SubtitleSyncControls(delayMs: Long, supported: Boolean, onChange: (SubtitleDelayChange) -> Unit) {
    val palette = LocalBtPalette.current
    if (!supported) {
        Text("当前没有可调整时间的字幕轨道", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
        return
    }
    var editing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        PlayerActionRow(leading = {
            Text("字幕同步 · " + delayLabel(delayMs),
                style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
        }) {
            TextButton(onClick = { editing = true }) { Text("精确设置") }
        }
        // Keep the two steps for each direction together when a large font needs a second line.
        val spacing = Arrangement.spacedBy(6.dp)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = spacing) {
            for (group in listOf(listOf(-500, -100), listOf(0), listOf(100, 500))) {
                Row(Modifier.weight(group.size.toFloat()), horizontalArrangement = spacing) {
                    for (step in group) {
                        val change = subtitleDelayStep(step)
                        val description = if (step == 0) "重置字幕时间" else "字幕" + delayLabel(step.toLong())
                        OutlinedButton(
                            enabled = change(delayMs) != delayMs,
                            onClick = { onChange(change) },
                            modifier = Modifier.weight(1f).widthIn(min = 48.dp)
                                .semantics { contentDescription = description },
                            contentPadding = PaddingValues(horizontal = 6.dp),
                        ) {
                            Text(when {
                                step == 0 -> "重置"
                                step > 0 -> "+$step"
                                else -> step.toString()
                            }, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
    if (editing) {
        SubtitleSyncDialog(delayMs, onDismiss = { editing = false }) { exact ->
            onChange { exact }
            editing = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubtitleSyncDialog(delayMs: Long, onDismiss: () -> Unit, apply: (Long) -> Unit) {
    var early by remember { mutableStateOf(delayMs < 0) }
    var amount by remember {
        val ms = abs(delayMs).toString()
        mutableStateOf(TextFieldValue(ms, selection = TextRange(0, ms.length)))
    }
    val result = parseSubtitleDelayMs(amount.text, early)
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(shape = AlertDialogDefaults.shape, color = LocalBtPalette.current.cardSurface) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                // Let the title scroll away so the keyboard cannot squeeze the digits out of the field.
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("精确调整字幕时间", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.headlineSmall)
                    Text("字幕比声音慢时选提前，比声音快时选延后。", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChipPill("提前", early, onClick = { early = true })
                        FilterChipPill("延后", !early, onClick = { early = false })
                    }
                    OutlinedTextField(
                        value = amount, onValueChange = { amount = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("偏移量（毫秒）") },
                        trailingIcon = {
                            if (amount.text.isNotEmpty()) {
                                TextButton(onClick = { amount = TextFieldValue() }) { Text("清空") }
                            }
                        },
                        isError = result == null,
                        supportingText = { Text("0 至 60000 毫秒，1000 毫秒等于 1 秒") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { result?.let(apply) }),
                    )
                }
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    TextButton(enabled = result != null, onClick = { result?.let(apply) }) { Text("应用") }
                }
            }
        }
    }
}
