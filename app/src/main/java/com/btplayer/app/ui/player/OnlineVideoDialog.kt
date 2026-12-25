package com.btplayer.app.ui.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.engine.player.OnlineVideoPicker
import com.btplayer.app.ui.components.formatDuration

@Composable
internal fun OnlineVideoDialog(request: OnlineVideoPicker.Request, onCancel: () -> Unit) {
    var resume by remember(request) { mutableStateOf(request.resumeMs > 0) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("选择播放内容") },
        text = {
            Column {
                if (request.resumeMs > 0) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(resume, role = Role.Checkbox) { resume = it },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = resume, onCheckedChange = null)
                        Text("从 ${formatDuration(request.resumeMs)} 继续播放")
                    }
                }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    itemsIndexed(request.labels) { index, label ->
                        TextButton(
                            onClick = { request.choose(index, resume) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(label, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}
