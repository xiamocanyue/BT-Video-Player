package com.btplayer.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.engine.player.DecodedSubtitle
import com.btplayer.app.engine.player.SubtitleDraft
import com.btplayer.app.engine.player.SubtitleEncoding
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleEncodingDialog(
    draft: SubtitleDraft,
    saving: Boolean,
    onDismiss: () -> Unit,
    onApply: (SubtitleEncoding, DecodedSubtitle) -> Unit,
) {
    val palette = LocalBtPalette.current
    val scroll = rememberScrollState()
    var selected by remember(draft) { mutableStateOf(draft.initialEncoding) }
    // Key the preview and the confirm action together, including while a new decode is in flight.
    val choice = selected
    var decoded by remember(draft, choice) { mutableStateOf<DecodedSubtitle?>(null) }
    var failed by remember(draft, choice) { mutableStateOf(false) }
    LaunchedEffect(draft, choice) {
        try {
            decoded = draft.decode(choice)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val preview = remember(decoded) { decoded?.let { subtitlePreview(it.text) } }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = palette.cardSurface,
        title = { Text("外挂字幕编码", color = palette.inkPrimary) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    draft.source.name.substringAfterLast('/'),
                    color = palette.inkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Column(
                    Modifier.fillMaxWidth().background(palette.insetSurface, RoundedCornerShape(12.dp)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        decoded?.let { "预览 · " + it.charset.name() } ?: "预览",
                        style = MaterialTheme.typography.labelMedium, color = palette.accent,
                    )
                    Text(
                        when {
                            failed -> "无法按此编码读取，请换一种编码"
                            preview == null -> "正在读取字幕…"
                            preview.isBlank() -> "没有可预览的台词"
                            else -> preview
                        },
                        style = MaterialTheme.typography.bodyMedium, color = palette.inkPrimary,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SubtitleEncoding.entries.forEach { encoding ->
                        FilterChipPill(encoding.label, selected == encoding, onClick = {
                            if (!saving) selected = encoding
                        })
                    }
                }
                Text("简体中文可试 GBK 或 GB18030，繁体中文可试 Big5。西欧语言可试 Windows-1252。", color = palette.inkMuted,
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            val result = decoded
            TextButton(
                enabled = !saving && result != null && result.text.isNotBlank(),
                onClick = { if (result != null && selected == choice) onApply(choice, result) },
            ) {
                Text(if (saving) "正在加载…" else if (draft.replacing != null) "应用编码" else "加载字幕")
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
    )
}

/** Omit timing and layout markup without changing the text written to the player. */
internal fun subtitlePreview(text: String): String {
    val head = text.take(64 * 1024)
    val ass = head.contains("[Events]", ignoreCase = true)
    return head.lineSequence().map { it.trim() }.mapNotNull { line ->
        when {
            line.isBlank() || "-->" in line || line.toLongOrNull() != null -> null
            line.startsWith("Dialogue:", ignoreCase = true) ->
                line.split(',', limit = 10).getOrNull(9)?.replace("\\N", " ")
            ass || line.startsWith("WEBVTT") || line.startsWith("NOTE ") -> null
            else -> line
        }
    }.map { it.take(512).replace(subtitleMarkup, "").trim() }
        .filter { it.isNotEmpty() }.take(3).joinToString("\n")
}

// Android's ICU regex parser requires the literal closing brace to be escaped too.
private val subtitleMarkup = Regex("""\{\\[^}]*\}|<[^>]+>""")
