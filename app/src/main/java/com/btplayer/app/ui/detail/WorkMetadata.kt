package com.btplayer.app.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.domain.MediaDetail

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkMetadata(detail: MediaDetail, onSearch: (String) -> Unit) {
    listOf("片商" to detail.studio, "厂牌" to detail.label, "系列" to detail.series).forEach { (name, value) ->
        if (!value.isNullOrBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { onSearch(value) }) { Text(value) }
            }
        }
    }
    val tags = detail.tags
    if (tags.isNotEmpty()) {
        var expanded by remember(tags) { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("题材", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (tags.size > 1) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起" else "展开全部（${tags.size}）")
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), maxLines = if (expanded) Int.MAX_VALUE else 1) {
            tags.forEach { tag -> AssistChip(onClick = { onSearch(tag) }, label = { Text(tag, maxLines = 1) }) }
        }
    }
    if (detail.sampleImages.isNotEmpty()) SampleGallery(detail.sampleImages)
}

@Composable
private fun SampleGallery(images: List<CoverRef>) {
    var selected by remember(images) { mutableStateOf<Int?>(null) }
    Text("剧照", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(images) { index, image ->
            AsyncImage(
                model = image,
                contentDescription = "查看剧照 ${index + 1}",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(136.dp, 84.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { selected = index },
            )
        }
    }
    selected?.let { start ->
        val close = { selected = null }
        Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val items = remember(images) {
                images.mapIndexed { index, ref ->
                    ViewerImageItem(index, "剧照 ${index + 1}", localPath = null, isComplete = false, sourceCover = ref)
                }
            }
            ImageViewerScreen(items, start, close)
        }
    }
}
