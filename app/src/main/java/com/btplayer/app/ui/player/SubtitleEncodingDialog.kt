package com.btplayer.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import com.btplayer.app.engine.player.isSubtitlePadding
import com.btplayer.app.engine.player.SubtitleDraft
import com.btplayer.app.engine.player.SubtitleEncoding
import com.btplayer.app.engine.player.plainSubtitleText
import com.btplayer.app.engine.player.srtTimingLine
import com.btplayer.app.engine.player.webVttLines
import com.btplayer.app.ui.components.FilterChipPill
import com.btplayer.app.ui.theme.LocalBtPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class EncodingPreview(val decoded: DecodedSubtitle) {
    val text = subtitlePreview(decoded.text)
    val canApply = decoded.text.isNotBlank()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleEncodingDialog(
    draft: SubtitleDraft,
    saving: Boolean,
    onPickEntry: (String) -> Unit,
    onDismiss: () -> Unit,
    onApply: (SubtitleEncoding, DecodedSubtitle) -> Unit,
) {
    val palette = LocalBtPalette.current
    val entries = draft.source.archiveEntries
    val path = draft.source.name
    var previewPath by remember(draft.uri) {
        mutableStateOf(if (draft.editing == null) null else draft.source.name)
    }
    if (entries.size > 1 && previewPath != path) {
        // Keep the picker open until the requested bytes arrive. An old preview cannot be applied.
        AlertDialog(
            onDismissRequest = { if (!saving) onDismiss() },
            containerColor = palette.cardSurface,
            title = { Text(if (saving) "正在读取字幕…" else "选择 ZIP 字幕 · " + entries.size, color = palette.inkPrimary) },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(entries, key = { it }) { entry ->
                        val folder = entry.substringBeforeLast('/', "")
                        val inUse = entry in draft.entriesOnOtherTracks
                        Column(
                            Modifier.fillMaxWidth().background(palette.insetSurface, RoundedCornerShape(12.dp))
                                .clickable(enabled = !saving && !inUse) {
                                    previewPath = entry
                                    if (entry != path) onPickEntry(entry)
                                }.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(entry.substringAfterLast('/'), color = palette.inkPrimary, style = MaterialTheme.typography.titleSmall)
                            if (folder.isNotEmpty()) {
                                Text(folder, color = palette.inkSecondary, style = MaterialTheme.typography.bodySmall)
                            }
                            if (inUse) {
                                Text("已加载，可在字幕控制中切换", color = palette.inkMuted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
        )
        return
    }
    val scroll = rememberScrollState()
    var selected by remember(draft) { mutableStateOf(draft.initialEncoding) }
    // Key the preview and the confirm action together, including while a new decode is in flight.
    val choice = selected
    var loaded by remember(draft, choice) { mutableStateOf<EncodingPreview?>(null) }
    var failed by remember(draft, choice) { mutableStateOf(false) }
    LaunchedEffect(draft, choice) {
        try {
            loaded = withContext(Dispatchers.Default) { EncodingPreview(draft.decode(choice)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val result = loaded
    val preview = result?.text
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = palette.cardSurface,
        title = { Text("外挂字幕编码", color = palette.inkPrimary) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (entries.size > 1) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(path, color = palette.inkSecondary, style = MaterialTheme.typography.bodySmall)
                        FilterChipPill("重新选择 ZIP 字幕", selected = false, onClick = { if (!saving) previewPath = null })
                    }
                } else {
                    Text(path.substringAfterLast('/'), color = palette.inkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(
                    Modifier.fillMaxWidth().background(palette.insetSurface, RoundedCornerShape(12.dp)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        result?.let { "预览 · " + it.decoded.charset.name() } ?: "预览",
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
            TextButton(
                enabled = !saving && result?.canApply == true,
                onClick = { if (result != null && selected == choice) onApply(choice, result.decoded) },
            ) {
                Text(if (saving) "正在加载…" else if (draft.replacing != null) "应用编码" else "加载字幕")
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
    )
}

/** Omit timing and layout markup without changing the text written to the player. */
internal fun subtitlePreview(text: String): String {
    // Long comments may precede the first cue. Read lazily until we have three lines of dialogue.
    val source = text.trimStart(::isSubtitlePadding)
    val lines = source.lineSequence().map { it.trim() }
    val webVtt = source.startsWith("WEBVTT", ignoreCase = true)
    val dialogue = when {
        webVtt -> previewWebVtt(webVttLines(source))
        source.startsWith("Dialogue:", true) -> previewAss(lines)
        // A literal [Events] in the body of a timed cue is dialogue, even on its own line.
        lines.takeWhile { !isPreviewTiming(it) }.any { it.equals("[Events]", true) } ->
            previewAss(lines.dropWhile { !it.equals("[Events]", true) }.drop(1))
        else -> previewSrt(lines)
    }
    return dialogue.flatMap { line ->
        val sample = line.take(512)
        plainSubtitleText(if (webVtt) sample.replace(vttMarkup, "") else sample).lineSequence()
    }.map { it.trim() }
        .filter { it.isNotEmpty() }.take(3).joinToString("\n")
}

private fun isPreviewTiming(line: String) = "-->" in line && srtTimingLine.matches(line)

private fun previewAss(events: Sequence<String>): Sequence<String> = sequence {
    var textColumn = 9 // Default for ASS and SSA when there is no Format declaration.
    for (line in events) {
        if (line.startsWith('[') && line.endsWith(']')) break
        if (line.startsWith("Format:", true)) {
            textColumn = line.substringAfter(':').splitToSequence(',').indexOfFirst { it.trim().equals("Text", true) }
        } else if (textColumn >= 0 && line.startsWith("Dialogue:", true)) {
            // Text is the last field and may contain commas.
            val text = line.substringAfter(':').splitToSequence(',', limit = textColumn + 1)
                .elementAtOrNull(textColumn) ?: continue
            yield(assPreviewText(text))
        }
    }
}

private val assOverrides = Regex("""\{[ \t]*\\[^{}]*\}""")
private val assDrawingMode = Regex("""\\p[ \t]*([0-9]+)""")

// Each Dialogue starts in text mode. A drawing may span several override blocks,
// and its closing \p0 may be well beyond the preview's character limit.
private fun assPreviewText(text: String): String = buildString {
    var drawing = false
    var start = 0
    for (block in assOverrides.findAll(text)) {
        if (!drawing) append(text, start, block.range.first)
        for (mode in assDrawingMode.findAll(block.value)) {
            drawing = mode.groupValues[1].any { it != '0' }
        }
        start = block.range.last + 1
    }
    if (!drawing) append(text, start, text.length)
}.replace("\\N", " ").replace("\\n", " ").replace("\\h", " ")

private val vttBlock = Regex("""NOTE(?:[ \t].*)?|STYLE|REGION""")

private fun previewWebVtt(lines: Sequence<String>): Sequence<String> = sequence {
    var metadata = false
    var inCue = false
    for (raw in lines) {
        val line = raw.trim(::isSubtitlePadding)
        when {
            raw.isEmpty() -> {
                metadata = false
                inCue = false
            }
            metadata -> continue
            !inCue && vttBlock.matches(line) -> metadata = true
            isPreviewTiming(line) -> inCue = true
            inCue -> yield(line)
        }
    }
}

private fun previewSrt(lines: Sequence<String>): Sequence<String> = sequence {
    // Ignore untimed credits, but still show a sample for an unrecognized local file.
    val timed = lines.any(::isPreviewTiming)
    var inCue = false
    var hasText = false
    var index: Int? = null
    var pending: String? = null
    // Hold one line until we know whether a timestamp follows it. In SRTs without
    // blank separators, only a consecutive number after dialogue starts a new cue.
    for (line in lines + "") {
        val timing = isPreviewTiming(line)
        val number = if (timing) {
            pending?.trim { it.isWhitespace() || it == '\uFEFF' || it == '\u200B' }
                ?.takeIf { it.all(Char::isDigit) }?.toIntOrNull()
                ?.takeIf { !inCue || (hasText && index == it - 1) }
        } else null
        if (pending != null && number == null && (inCue || !timed)) {
            yield(pending)
            hasText = true
        }
        if (timing || line.isEmpty()) {
            inCue = timing
            hasText = false
            index = number
            pending = null
        } else {
            pending = line
        }
    }
}

private val vttMarkup = Regex(
    """</?(?:c|i|b|u|ruby|rt)(?:\.[^\s<>]+)?>|</?(?:v|lang)(?:[. \t][^<>]*)?>|<(?:\d+:)?\d\d:\d\d\.\d{3}>""",
)
