package com.btplayer.app.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.domain.SourceError
import com.btplayer.app.ui.components.ListGridViewToggle
import com.btplayer.app.ui.components.SourcePageHeader
import com.btplayer.app.ui.theme.LocalBtPalette

@Composable
internal fun ActorWorksScreen(
    actor: ActorCandidate,
    page: DiscoverPageState,
    sourceName: (String) -> String,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenItem: (DiscoverFeedItem) -> Unit,
    onSourceError: (SourceError) -> Unit,
) {
    var isGrid by rememberSaveable { mutableStateOf(true) }
    Column(Modifier.fillMaxSize().background(LocalBtPalette.current.windowBg).statusBarsPadding()) {
        SourcePageHeader(actor.name, onBack) {
            TextButton(onClick = onRefresh) { Text("刷新") }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("${sourceName(actor.sourceId)}${alternateLabel(actor.alternateSources.size)}",
                Modifier.weight(1f))
            ListGridViewToggle(isGrid = isGrid, onToggle = { isGrid = it })
        }
        Box(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            DiscoverResults(page, isGrid, bottom + 16.dp, sourceName, onOpenItem, onLoadMore, onRefresh,
                onSourceError, "暂无作品，可刷新或返回搜索其他演员")
        }
    }
}
