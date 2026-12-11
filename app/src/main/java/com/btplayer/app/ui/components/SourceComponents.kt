package com.btplayer.app.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.btplayer.app.domain.SourceAction
import com.btplayer.app.domain.SourceError

internal fun SourceError.description(): String = when (this) {
    SourceError.Network -> "暂时无法连接"
    is SourceError.Challenge -> "需要浏览器验证"
    is SourceError.RuleBroken -> detail.ifBlank { "规则已失效" }
    is SourceError.RateLimited -> "请求过于频繁"
    is SourceError.Blocked -> reason.ifBlank { "当前不可用" }
}

internal fun SourceAction.label(): String = when (this) {
    SourceAction.VERIFY_IN_BROWSER -> "去验证"
    SourceAction.MANAGE_SOURCE -> "源管理"
    SourceAction.RETRY_LATER -> "稍后重试"
}

@Composable
internal fun SourceErrorRow(
    source: String?, error: SourceError, enabled: Boolean = true, label: String = error.action.label(),
    onAction: () -> Unit,
) {
    BtSectionCard(padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(source, error.description()).joinToString(" · "),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = onAction, enabled = enabled) { Text(label) }
        }
    }
}

@Composable
internal fun SourcePageHeader(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
        }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        actions()
    }
}
