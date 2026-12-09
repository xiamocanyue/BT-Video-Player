package com.btplayer.app.ui.navigation

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.ui.BtPlayerViewModel
import com.btplayer.app.ui.detail.ImageViewerScreen
import com.btplayer.app.ui.detail.TorrentDetailScreen
import com.btplayer.app.ui.detail.ViewerImageItem
import com.btplayer.app.ui.detail.isDetailImage
import com.btplayer.app.ui.detail.isDetailVideo
import com.btplayer.app.ui.following.FollowingScreen
import com.btplayer.app.ui.history.HistoryScreen
import com.btplayer.app.ui.home.HomeDownloadsScreen
import com.btplayer.app.ui.home.ParseTorrentScreen
import com.btplayer.app.ui.preview.PreviewFramesScreen
import com.btplayer.app.ui.search.SearchRankScreen
import com.btplayer.app.ui.settings.SettingsScreen
import com.btplayer.app.ui.settings.StorageCleanupScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun BtPlayerRoot(
    viewModel: BtPlayerViewModel,
    onOpenPlayer: (target: PlaybackTarget, title: String, resumeAtMs: Long) -> Unit,
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by viewModel.settings.collectAsState()
    val cards by viewModel.cards.collectAsState()
    val history by viewModel.history.collectAsState()
    val actors by viewModel.followedActors.collectAsState()
    val sourceRuleCount by viewModel.sourceRuleCount.collectAsState()
    val storageSummary by viewModel.storageSummary.collectAsState()
    val parseState by viewModel.parseState.collectAsState()
    val pendingParse by viewModel.pendingParse.collectAsState()
    val initialMagnetText by viewModel.initialMagnetText.collectAsState()
    val selectedDiscoverTab by viewModel.selectedDiscoverTab.collectAsState()
    val discoverItems by viewModel.discoverItems.collectAsState()
    val previewState by viewModel.previewState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.messages.collect { text ->
            snackbarHostState.showSnackbar(text)
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val currentMainTab = MainTab.entries.firstOrNull { it.route == currentRoute }
    val hasFollowingNews = actors.any { it.hasNewRelease }
    val openParse = { navController.navigate(SecondaryRoutes.PARSE) { launchSingleTop = true } }

    DisposableEffect(navController) {
        var wasParsing = navController.currentDestination?.route == SecondaryRoutes.PARSE
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            val parsing = destination.route == SecondaryRoutes.PARSE
            if (wasParsing && !parsing) viewModel.leaveParse()
            wasParsing = parsing
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    LaunchedEffect(pendingParse) {
        val input = pendingParse ?: return@LaunchedEffect
        if (navController.currentDestination?.route != SecondaryRoutes.PARSE) {
            openParse()
        }
        viewModel.startPendingParse(input)
    }

    suspend fun playTorrentVideo(entry: NavBackStackEntry, torrentId: String, fileIndex: Int, title: String): Boolean {
        val file = TorrentFileRef(torrentId, fileIndex)
        val position = viewModel.resolveResumePositionMs(PlaybackMediaKey.Bt(torrentId, fileIndex))
        if (navController.currentBackStackEntry != entry) return false
        onOpenPlayer(PlaybackTarget.Torrent(file), title, position)
        return true
    }

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = MainTab.HOME.route,
            modifier = Modifier.fillMaxSize(),
        ) {
            composable(MainTab.HOME.route) { entry ->
                val homeScope = rememberCoroutineScope()
                HomeDownloadsScreen(
                    cards = cards,
                    onOpenParseScreen = openParse,
                    onOpenTorrentDetail = { navController.navigate(SecondaryRoutes.detail(it.torrentId)) },
                    onTorrentCardClick = { card ->
                        homeScope.launch {
                            val files = try {
                                viewModel.listFiles(card.torrentId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                viewModel.emitMessage("暂时无法读取任务文件")
                                return@launch
                            }
                            if (navController.currentBackStackEntry != entry) return@launch
                            val video = files.filter { isDetailVideo(it.relativePath) }.singleOrNull()
                            if (video != null && files.none { isDetailImage(it.relativePath) }) {
                                playTorrentVideo(entry, card.torrentId, video.fileIndex, card.title.ifBlank { card.torrentId })
                            } else {
                                navController.navigate(SecondaryRoutes.detail(card.torrentId)) { launchSingleTop = true }
                            }
                        }
                    },
                    onPlayTorrent = { card ->
                        homeScope.launch {
                            val index = viewModel.resolvePrimaryFileIndex(card.torrentId)
                            if (index == null) viewModel.emitMessage("此任务没有可播放的视频")
                            else if (navController.currentBackStackEntry == entry) {
                                playTorrentVideo(entry, card.torrentId, index, card.title.ifBlank { card.torrentId })
                            }
                        }
                    },
                    onPreviewTorrent = { card ->
                        homeScope.launch {
                            val fileIndex = viewModel.resolvePrimaryFileIndex(card.torrentId)
                            if (fileIndex == null) viewModel.emitMessage("此任务没有可预览的视频")
                            else if (navController.currentBackStackEntry == entry) {
                                navController.navigate(SecondaryRoutes.preview(card.torrentId, fileIndex))
                            }
                        }
                    },
                    onToggleRunIntent = viewModel::toggleRunIntent,
                    onPauseAllDownloads = viewModel::pauseAllDownloads,
                    onResumeAllDownloads = viewModel::resumeAllDownloads,
                    onStopNetwork = viewModel::stopNetwork,
                    onDeleteTask = viewModel::forgetTorrent,
                    onRedownloadTask = viewModel::redownloadTask,
                )
            }

            composable(MainTab.SEARCH.route) {
                SearchRankScreen(
                    items = discoverItems,
                    activeSourceCount = sourceRuleCount,
                    selectedTab = selectedDiscoverTab,
                    onSelectTab = viewModel::selectDiscoverTab,
                    onSearchSubmit = viewModel::submitDiscoverSearch,
                    onRefresh = viewModel::refreshDiscover,
                    onPlayItem = { item ->
                        onOpenPlayer(
                            PlaybackTarget.Online(item.sourceId, item.stableMediaId),
                            item.title,
                            0L,
                        )
                    },
                    onDownloadItem = { item ->
                        viewModel.emitMessage("将在 Phase 2 源站详情解析后加入下载：${item.code ?: item.title}")
                    },
                    onShareItem = { item ->
                        val text = listOfNotNull(item.code, item.title, item.detailRef).joinToString("\n")
                        sharePlainText(context, text)
                    },
                    onOpenSources = {
                        navController.navigate(MainTab.SETTINGS.route) {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }

            composable(MainTab.FOLLOWING.route) {
                FollowingScreen(
                    actors = actors,
                    onRefreshAll = viewModel::refreshFollowedActors,
                    onOpenActor = { actor ->
                        viewModel.emitMessage("演员详情页将于 Phase 2 接入源站后展示：${actor.displayName}")
                    },
                    onUnfollowActor = viewModel::unfollowActor,
                )
            }

            composable(MainTab.HISTORY.route) { entry ->
                val historyScope = rememberCoroutineScope()
                val readdingMediaKey by viewModel.readdingHistoryMediaKey.collectAsState()
                val activeTorrentIds = remember(cards) { cards.map { it.torrentId }.toSet() }
                HistoryScreen(
                    items = history,
                    activeTorrentIds = activeTorrentIds,
                    readdingMediaKey = readdingMediaKey,
                    onResumeItem = { item ->
                        onOpenPlayer(item.target, item.title, item.positionMs)
                    },
                    onReaddAndResumeItem = { item ->
                        historyScope.launch {
                            val playback = viewModel.readdFromHistory(item)
                            if (playback != null && navController.currentBackStackEntry == entry) {
                                onOpenPlayer(
                                    PlaybackTarget.Torrent(playback.file),
                                    item.title,
                                    playback.positionMs,
                                )
                            }
                        }
                    },
                    onDeleteItem = viewModel::deleteHistory,
                    onClearAll = viewModel::clearAllHistory,
                )
            }

            composable(MainTab.SETTINGS.route) {
                SettingsScreen(
                    settings = settings,
                    storageSummary = storageSummary,
                    sourceRuleCount = sourceRuleCount,
                    onUpdateSettings = viewModel::updateSettings,
                    onOpenStorageCleanup = {
                        viewModel.refreshStorageSummary()
                        navController.navigate(SecondaryRoutes.STORAGE_CLEANUP)
                    },
                    onOpenShareReceive = openParse,
                    onOpenSourceRules = {
                        viewModel.emitMessage("远程 JSON 规则订阅与域名测速面板将在 Phase 2 接入")
                    },
                    onOpenSubtitleSources = {
                        viewModel.emitMessage("在线字幕多源管理将在 Phase 2 接入，当前已支持内封与本地 UTF-8/ZIP 外挂字幕")
                    },
                    engineDiagnosticsFlow = viewModel.engineDiagnostics,
                    cards = cards,
                )
            }

            composable(SecondaryRoutes.STORAGE_CLEANUP) {
                val pinnedTasks = cards.filter {
                    it.inDownloadList &&
                        it.retention == RetentionIntent.PINNED &&
                        it.lifecycle !in setOf(TorrentLifecycle.DELETED, TorrentLifecycle.DELETING)
                }
                val cleanedTasks = cards.filter {
                    it.inDownloadList &&
                        it.retention == RetentionIntent.PINNED && it.lifecycle == TorrentLifecycle.DELETED
                }
                StorageCleanupScreen(
                    summary = storageSummary,
                    pinnedTasks = pinnedTasks,
                    cleanedTasks = cleanedTasks,
                    onBack = { navController.popBackStack() },
                    onRefresh = viewModel::refreshStorageSummary,
                    onClearAllPinnedPayloads = viewModel::clearAllPinnedPayloads,
                    onCleanTaskData = viewModel::cleanVideoData,
                    onRedownloadTask = viewModel::redownloadTask,
                    onClearPreviewAndCoverCache = viewModel::clearPreviewAndCoverCache,
                    onClearShareExports = viewModel::clearShareExports,
                )
            }

            composable(SecondaryRoutes.PARSE) { entry ->
                val parseScope = rememberCoroutineScope()
                val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null && navController.currentBackStackEntry == entry) {
                        viewModel.startParseTorrentDocument(uri)
                    }
                }
                ParseTorrentScreen(
                    initialMagnetText = initialMagnetText,
                    parseState = parseState,
                    onBack = { navController.popBackStack() },
                    onChangeLink = viewModel::resetParse,
                    onRetryParse = viewModel::retryLastParse,
                    onStopParse = viewModel::stopCurrentParse,
                    onStartParseMagnet = viewModel::startParseMagnet,
                    onPickTorrentFile = {
                        picker.launch(arrayOf("application/x-bittorrent", "application/x-torrent", "application/octet-stream", "*/*"))
                    },
                    onPreviewFile = { torrentId, index ->
                        navController.navigate(SecondaryRoutes.preview(torrentId, index)) {
                            popUpTo(SecondaryRoutes.PARSE) { inclusive = true }
                        }
                    },
                    onStreamFile = { torrentId, index ->
                        val title = cards.firstOrNull { it.torrentId == torrentId }?.title.orEmpty()
                        parseScope.launch {
                            if (playTorrentVideo(entry, torrentId, index, title.ifBlank { torrentId })) {
                                navController.popBackStack()
                            }
                        }
                    },
                    onPinDownload = { torrentId, selected ->
                        parseScope.launch {
                            if (viewModel.pinSelectedFiles(torrentId, selected) && navController.currentBackStackEntry == entry) {
                                navController.popBackStack()
                            }
                        }
                    },
                )
            }

            composable(
                route = SecondaryRoutes.DETAIL,
                arguments = listOf(navArgument("torrentId") { type = NavType.StringType }),
            ) { entry ->
                val torrentId = requireNotNull(entry.arguments?.getString("torrentId"))
                val detailScope = rememberCoroutineScope()
                val card = cards.firstOrNull { it.torrentId == torrentId }
                var refresh by remember { mutableIntStateOf(0) }
                val files = liveTorrentFiles(entry, torrentId, viewModel, refresh)
                TorrentDetailScreen(
                    card = card,
                    files = files,
                    onBack = { navController.popBackStack() },
                    onRefresh = { refresh++ },
                    onToggleRunIntent = { card?.let(viewModel::toggleRunIntent) },
                    onShare = {
                        detailScope.launch {
                            val text = viewModel.buildSafeShareText(torrentId)
                            if (text != null && navController.currentBackStackEntry == entry) sharePlainText(context, text)
                        }
                    },
                    onPlayVideo = { index, title -> detailScope.launch { playTorrentVideo(entry, torrentId, index, title) } },
                    onPreviewVideo = { index -> navController.navigate(SecondaryRoutes.preview(torrentId, index)) },
                    onOpenImage = { index -> navController.navigate(SecondaryRoutes.imageViewer(torrentId, index)) },
                    onExportAll = {
                        val taskTitle = card?.title?.ifBlank { card.code ?: torrentId } ?: torrentId
                        viewModel.exportAllCompletedToDownloads(taskTitle, files)
                    },
                    onExportFile = { file ->
                        val taskTitle = card?.title?.ifBlank { card.code ?: torrentId } ?: torrentId
                        viewModel.exportSingleFileToDownloads(taskTitle, file)
                    },
                    onAddFileToDownload = { fileIndex ->
                        viewModel.setFileSelected(torrentId, fileIndex, true) { refresh++ }
                    },
                    onRemoveFileFromDownload = { fileIndex ->
                        viewModel.setFileSelected(torrentId, fileIndex, false) { refresh++ }
                    },
                )
            }

            composable(
                route = SecondaryRoutes.IMAGE_VIEWER,
                arguments = listOf(
                    navArgument("torrentId") { type = NavType.StringType },
                    navArgument("initialIndex") { type = NavType.IntType },
                ),
            ) { entry ->
                val torrentId = requireNotNull(entry.arguments?.getString("torrentId"))
                val initialIndex = entry.arguments?.getInt("initialIndex") ?: 0
                val card = cards.firstOrNull { it.torrentId == torrentId }
                val taskTitle = card?.title?.ifBlank { card.code ?: torrentId } ?: torrentId
                val files = liveTorrentFiles(entry, torrentId, viewModel)
                val images = remember(files) {
                    files.filter { isDetailImage(it.relativePath) }.map {
                        ViewerImageItem(it.fileIndex, it.relativePath.substringAfterLast('/'), it.localFilePath, it.isComplete)
                    }
                }
                ImageViewerScreen(
                    images = images,
                    initialIndex = initialIndex,
                    onBack = { navController.popBackStack() },
                    onSaveToGallery = { img ->
                        viewModel.saveImageToGallery(taskTitle, img.localPath, img.displayName)
                    },
                )
            }

            composable(
                route = SecondaryRoutes.PREVIEW,
                arguments = listOf(
                    navArgument("torrentId") { type = NavType.StringType },
                    navArgument("fileIndex") { type = NavType.IntType },
                ),
            ) { entry ->
                val torrentId = entry.arguments?.getString("torrentId").orEmpty()
                val fileIndex = entry.arguments?.getInt("fileIndex") ?: 0
                val card = cards.firstOrNull { it.torrentId == torrentId }

                LaunchedEffect(torrentId, fileIndex) {
                    if (torrentId.isNotBlank()) {
                        viewModel.startPreview(torrentId, fileIndex)
                    }
                }
                DisposableEffect(torrentId, fileIndex) {
                    onDispose {
                        viewModel.cancelPreview()
                    }
                }

                PreviewFramesScreen(
                    title = card?.title?.ifBlank { card.code ?: torrentId } ?: torrentId,
                    code = card?.code,
                    previewState = previewState,
                    onBack = { navController.popBackStack() },
                    onCancelPreview = viewModel::cancelPreview,
                    onRetryPreview = { viewModel.startPreview(torrentId, fileIndex, relaxBudget = false) },
                    onRelaxBudgetPreview = { viewModel.startPreview(torrentId, fileIndex, relaxBudget = true) },
                    onPlayNow = {
                        scope.launch {
                            val key = PlaybackMediaKey.Bt(torrentId, fileIndex)
                            val resumeMs = viewModel.resolveResumePositionMs(key)
                            onOpenPlayer(
                                PlaybackTarget.Torrent(TorrentFileRef(torrentId, fileIndex)),
                                card?.title?.ifBlank { card.code ?: torrentId } ?: torrentId,
                                resumeMs,
                            )
                        }
                    },
                    onPinDownload = { viewModel.pinSingleFileDownload(torrentId, fileIndex) },
                    onShare = {
                        scope.launch {
                            val shareText = viewModel.buildSafeShareText(torrentId)
                            if (shareText != null) {
                                sharePlainText(context, shareText)
                            }
                        }
                    },
                )
            }
        }

        if (currentMainTab != null) {
            FloatingBottomBar(
                currentTab = currentMainTab,
                onSelect = { tab ->
                    navController.navigate(tab.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                hasFollowingNews = hasFollowingNews,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = if (currentMainTab != null) 88.dp else 16.dp, start = 16.dp, end = 16.dp),
        )
    }

}

@Composable
private fun liveTorrentFiles(
    entry: NavBackStackEntry,
    torrentId: String,
    viewModel: BtPlayerViewModel,
    refresh: Int = 0,
): List<TorrentFileProgressItem> {
    val cache by viewModel.filesCache.collectAsState()
    val files = cache[torrentId].orEmpty()
    LaunchedEffect(entry, torrentId, refresh) {
        entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                try {
                    viewModel.listFiles(torrentId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the last successful snapshot and retry on the next poll.
                }
                delay(1_500)
            }
        }
    }
    return files
}

private fun sharePlainText(context: android.content.Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, "分享给好友"))
}
