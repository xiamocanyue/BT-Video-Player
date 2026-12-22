package com.btplayer.app.ui.player

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.engine.player.secondaryChoices
import com.btplayer.app.ui.theme.LocalBtPalette

@Composable
internal fun SecondarySubtitlePicker(tracks: List<SubtitleTrackInfo>, onSelect: (Long?) -> Unit) {
    val palette = LocalBtPalette.current
    val labels = remember(tracks) { subtitleTrackLabels(tracks) }
    val choices = tracks.secondaryChoices()
    val second = choices.firstOrNull { it.isSecondary }
    var expanded by remember(tracks) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("双语字幕", style = MaterialTheme.typography.titleSmall, color = palette.inkPrimary)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (choices.isEmpty()) {
                Text("请先选择主字幕", style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
            } else {
                TextButton(onClick = { expanded = true }) {
                    Text(
                        second?.let { "副字幕 · " + labels.getValue(it.trackId) } ?: "选择副字幕",
                        modifier = Modifier.weight(1f, fill = false),
                        color = palette.accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, tint = palette.accent)
                }
                DropdownMenu(
                    expanded = expanded, onDismissRequest = { expanded = false },
                    containerColor = palette.cardSurface,
                ) {
                    for (track in listOf(null) + choices) {
                        val active = track == second
                        DropdownMenuItem(
                            modifier = Modifier.semantics { selected = active },
                            text = {
                                Text(track?.let { labels.getValue(it.trackId) } ?: "关闭副字幕",
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    color = if (active) palette.accent else palette.inkPrimary)
                            },
                            trailingIcon = {
                                if (active) Icon(Icons.Outlined.Check, contentDescription = null, tint = palette.accent)
                            },
                            onClick = {
                                expanded = false
                                if (!active) onSelect(track?.trackId)
                            },
                        )
                    }
                }
            }
        }
    }
}
