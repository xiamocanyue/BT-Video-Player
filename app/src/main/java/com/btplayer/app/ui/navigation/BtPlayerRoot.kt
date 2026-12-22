package com.btplayer.app.ui.navigation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import com.btplayer.app.core.model.downloadReport
import com.btplayer.app.ui.settings.SubtitleManagementDialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.lifecycle.viewmodel.compose.viewModel as entryViewModel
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
import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.domain.TorrentFileProgressItem
import com.btplayer.app.domain.SourceAction
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.TorrentInput
import com.btplayer.app.ui.BtPlayerViewModel
import com.btplayer.app.ui.browser.BrowserActivity
import com.btplayer.app.ui.browser.SearchSiteTemplate
import com.btplayer.app.ui.browser.browserDestination
import com.btplayer.app.ui.home.extractMagnetInputs
import com.btplayer.app.ui.components.SourcePageHeader
import com.btplayer.app.ui.detail.ImageViewerScreen
import com.btplayer.app.ui.detail.MediaDetailScreen
import com.btplayer.app.ui.detail.TorrentDetailScreen
import com.btplayer.app.ui.detail.ViewerImageItem
import com.btplayer.app.ui.detail.isDetailImage
import com.btplayer.app.ui.history.HistoryScreen
import com.btplayer.app.ui.home.HomeDownloadsScreen
import com.btplayer.app.ui.home.ParseTorrentScreen
import com.btplayer.app.ui.home.BatchMagnetScreen
import com.btplayer.app.ui.preview.PreviewFramesScreen
import com.btplayer.app.ui.search.SearchRankScreen
import com.btplayer.app.ui.search.ActorWorksScreen
import com.btplayer.app.ui.settings.SettingsScreen
import com.btplayer.app.ui.settings.StorageCleanupScreen
import com.btplayer.app.ui.source.SourceLicensesScreen
import com.btplayer.app.ui.source.SourceManagementScreen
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
    val sources by viewModel.sourceCatalog.sources.collectAsState()
    val storageSummary by viewModel.storageSummary.collectAsState()
    val parseState by viewModel.parseState.collectAsState()
    val pendingParse by viewModel.pendingParse.collectAsState()
    val requestedParseAction by viewModel.requestedParseAction.collectAsState()
    val initialMagnetText by viewModel.initialMagnetText.collectAsState()
    val previewState by viewModel.previewState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.messages.collect { text ->
            snackbarHostState.showSnackbar(text)
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val currentMainTab = MainTab.entries.firstOrNull { it.route == currentRoute }
    val openParse = { navController.navigate(SecondaryRoutes.PARSE) { launchSingleTop = true } }
    val openSources = { navController.navigate(SecondaryRoutes.SOURCE_MANAGEMENT) { launchSingleTop = true } }
    val sourceName: (String) -> String = { id -> sources.firstOrNull { it.rule.sourceId == id }?.name ?: id }
    val openMedia: (DiscoverFeedItem) -> Unit = { item ->
        navController.navigate(SecondaryRoutes.sourceMedia(viewModel.mediaRouteKey(item))) { launchSingleTop = true }
    }
    val openCode: (String, String?) -> Unit = { code, rawQuery ->
        navController.navigate(SecondaryRoutes.sourceMedia(viewModel.codeRouteKey(code, rawQuery))) { launchSingleTop = true }
    }
    val openActor: (ActorCandidate) -> Unit = { actor ->
        navController.navigate(SecondaryRoutes.actorWorks(viewModel.actorRouteKey(actor))) { launchSingleTop = true }
    }
    val goBack: () -> Unit = { navController.popBackStack() }
    val copyMagnet: (String) -> Unit = copy@{ text ->
        val clipboard = context.getSystemService(ClipboardManager::class.java)
            ?: return@copy viewModel.emitMessage("剪贴板不可用")
        clipboard.setPrimaryClip(ClipData.newPlainText("磁力链接", text))
        if (Build.VERSION.SDK_INT < 33) viewModel.emitMessage("已复制磁力链接")
    }
    fun browse(input: String, site: SearchSiteTemplate? = null) {
        val trimmed = input.trim()
        val target = browserDestination(trimmed, site)
        if (target == null) {
            viewModel.emitMessage("请输入有效的公网 HTTP 或 HTTPS 网址")
        } else if (target.initialKeyword.contains("magnet:?", true) || extractMagnetInputs(target.initialKeyword).isNotEmpty()) {
            viewModel.emitMessage("请用搜索按钮直接解析磁力")
        } else {
            BrowserActivity.open(context, target.initialKeyword, initialUrl = target.initialUrl)
        }
    }

    fun handleSourceError(error: SourceError, retry: () -> Unit) {
        when (error.action) {
            SourceAction.VERIFY_IN_BROWSER -> if (error is SourceError.Challenge) browse(error.request.url)
            SourceAction.MANAGE_SOURCE -> openSources()
            SourceAction.RETRY_LATER -> retry()
        }
    }

    DisposableEffect(navController) {
        var previousRoute = navController.currentDestination?.route
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            val route = destination.route
            if (previousRoute == SecondaryRoutes.PARSE && route != SecondaryRoutes.PARSE) viewModel.leaveParse()
            // A tab change or Back to Home ends the search. A trip to details does not.
            if (previousRoute == MainTab.SEARCH.route && route != previousRoute &&
                MainTab.entries.any { it.route == route }
            ) viewModel.clearDiscoverSearch()
            previousRoute = route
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
                    onTorrentCardClick = {
                        navController.navigate(SecondaryRoutes.detail(it.torrentId)) { launchSingleTop = true }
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

            composable(MainTab.SEARCH.route) { entry ->
                val query by viewModel.discoverQuery.collectAsState()
                val literalKeyword by viewModel.literalKeywordSearch.collectAsState()
                val recent by viewModel.recentSourceSearches.collectAsState(initial = emptyList())
                val page by viewModel.discoverPager.state.collectAsState()
                val builtinStatus by viewModel.sourceCatalog.builtinRuleLoadStatus.collectAsState()
                val activeSources = sources.filter { it.rule.enabled }
                val sourceVersions = activeSources.map { it.rule.sourceId to "${it.rule.activeRevision}@${it.currentMirror}" }
                LaunchedEffect(sourceVersions) { viewModel.ensureSearch(sourceVersions) }
                SearchRankScreen(
                    page = page,
                    activeSourceCount = activeSources.count {
                        it.capabilities.search || it.capabilities.magnetSearch || it.capabilities.actorSearch
                    },
                    mediaSearchAvailable = activeSources.any { it.capabilities.search || it.capabilities.actorSearch },
                    magnetSearchAvailable = activeSources.any { it.capabilities.magnetSearch },
                    keywordMagnets = viewModel.keywordMagnets,
                    onBrowse = ::browse,
                    onCopy = copyMagnet,
                    loadingSources = builtinStatus.loading,
                    submittedQuery = query,
                    literalKeywordSearch = literalKeyword,
                    onSearchLiteral = viewModel::searchLiteralKeyword,
                    sourceName = sourceName,
                    onSearchSubmit = submit@{ input ->
                        if (navController.currentBackStackEntry != entry) return@submit
                        val text = input.trim()
                        val target = browserDestination(text)
                        when {
                            target?.initialUrl != null -> BrowserActivity.open(context, initialUrl = target.initialUrl)
                            target == null && !text.contains("magnet:?", true) ->
                                viewModel.emitMessage("请输入有效的公网 HTTP 或 HTTPS 网址")
                            else -> viewModel.submitDiscoverSearch(text)?.let { openCode(it, text) }
                        }
                    },
                    recentSearches = recent,
                    onClearRecent = viewModel::clearSourceSearchHistory,
                    onRefresh = viewModel::refreshSearch,
                    onLoadMore = viewModel.discoverPager::loadMore,
                    onOpenItem = openMedia,
                    onOpenActor = openActor,
                    onOpenSources = openSources,
                    onSourceError = { handleSourceError(it, viewModel::refreshSearch) },
                    onDirectParse = { magnet, action ->
                        viewModel.receiveTorrent(TorrentInput.Magnet(android.net.Uri.parse(magnet)), action)
                    },
                    onDirectShare = { item ->
                        item.uniqueMagnet?.let(::shortMagnet)?.let { magnet ->
                            sharePlainText(context, listOfNotNull(item.code, item.title, magnet).joinToString("\n"))
                        }
                    },
                )
            }

            composable(SecondaryRoutes.SOURCE_MEDIA, arguments = listOf(navArgument("key") { type = NavType.StringType })) { entry ->
                val model = entryViewModel(viewModelStoreOwner = entry) {
                    viewModel.mediaRoute(entry.arguments?.getString("key"))
                }
                val state by model.state.collectAsState()
                MediaDetailScreen(
                    state.detail, model.magnetPager, sourceName, goBack, openActor,
                    onCopy = copyMagnet,
                    onShare = { sharePlainText(context, it) },
                    onParseMagnet = { magnet, action ->
                        viewModel.receiveTorrent(TorrentInput.Magnet(android.net.Uri.parse(magnet)), action)
                    },
                    onSourceError = { error -> handleSourceError(error, model::load) },
                    onBrowse = ::browse,
                    code = state.code,
                    rawQuery = state.rawQuery,
                    onSearchLiteral = { raw ->
                        viewModel.searchLiteralKeyword(raw)
                        goBack()
                    },
                )
            }

            composable(SecondaryRoutes.ACTOR_WORKS, arguments = listOf(navArgument("key") { type = NavType.StringType })) { entry ->
                val model = entryViewModel(viewModelStoreOwner = entry) {
                    viewModel.actorRoute(entry.arguments?.getString("key"))
                }
                val actor = model.actor
                val pager = model.pager
                if (actor == null || pager == null) {
                    Column(Modifier.fillMaxSize().statusBarsPadding()) {
                        SourcePageHeader("演员作品", goBack)
                        Text("演员入口已失效，请返回搜索", Modifier.padding(16.dp))
                    }
                } else {
                    val page by pager.state.collectAsState()
                    ActorWorksScreen(actor, page, sourceName, goBack, pager::refresh, pager::loadMore, openMedia) {
                        handleSourceError(it, pager::refresh)
                    }
                }
            }

            composable(SecondaryRoutes.SOURCE_MANAGEMENT) {
                SourceManagementScreen(viewModel.sourceCatalog, goBack,
                    onOpenLicenses = { navController.navigate(SecondaryRoutes.SOURCE_LICENSES) },
                    onMessage = viewModel::emitMessage,
                    onConfirmSubscription = viewModel::confirmSourceSubscription)
            }

            composable(SecondaryRoutes.SOURCE_LICENSES) {
                SourceLicensesScreen(sources, goBack)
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
                var manageSubtitles by remember { mutableStateOf(false) }
                if (manageSubtitles) {
                    val providers by viewModel.subtitleProviders.collectAsState(initial = emptyMap())
                    SubtitleManagementDialog(
                        appearance = settings.subtitleAppearance,
                        preference = settings.btSubtitlePreference,
                        library = viewModel.subtitleLibrary,
                        providers = providers,
                        saveAppearance = viewModel::saveSubtitleAppearance,
                        selectPreference = { choice -> viewModel.updateSettings { it.copy(btSubtitlePreference = choice) } },
                        saveKey = viewModel::saveSubtitleKey,
                        dismiss = { manageSubtitles = false },
                    )
                }
                SettingsScreen(
                    settings = settings,
                    storageSummary = storageSummary,
                    sourceRuleCount = sources.count(),
                    onUpdateSettings = viewModel::updateSettings,
                    onOpenStorageCleanup = {
                        viewModel.refreshStorageSummary()
                        navController.navigate(SecondaryRoutes.STORAGE_CLEANUP)
                    },
                    onOpenShareReceive = openParse,
                    onOpenSourceRules = openSources,
                    onOpenSourceLicenses = { navController.navigate(SecondaryRoutes.SOURCE_LICENSES) },
                    onOpenSubtitleManagement = { manageSubtitles = true },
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
                val batch by viewModel.batchMagnets.collectAsState()
                val temporaryTitle by viewModel.parseTemporaryTitle.collectAsState()
                if (batch.isNotEmpty()) {
                    BatchMagnetScreen(
                        rows = batch,
                        onBack = { navController.popBackStack() },
                        onChangeLink = viewModel::resetParse,
                        onRetryItem = viewModel::retryBatchItem,
                        onStopItem = viewModel::stopBatchItem,
                        onPreviewFile = { torrentId, index ->
                            navController.navigate(SecondaryRoutes.preview(torrentId, index))
                        },
                        onStreamFile = { torrentId, index ->
                            val title = cards.firstOrNull { it.torrentId == torrentId }?.title.orEmpty()
                            parseScope.launch {
                                playTorrentVideo(entry, torrentId, index, title.ifBlank { torrentId })
                            }
                        },
                    ) { selections ->
                        val allAdded = viewModel.pinBatch(selections)
                        if (allAdded && viewModel.batchMagnets.value.isEmpty() && navController.currentBackStackEntry == entry) {
                            navController.popBackStack()
                        }
                    }
                    return@composable
                }
                ParseTorrentScreen(
                    initialMagnetText = initialMagnetText,
                    temporaryTitle = temporaryTitle,
                    parseState = parseState,
                    onBack = { navController.popBackStack() },
                    onChangeLink = viewModel::resetParse,
                    onRetryParse = viewModel::retryLastParse,
                    onStopParse = viewModel::stopCurrentParse,
                    requestedAction = requestedParseAction,
                    onConsumeRequestedAction = viewModel::consumeParseAction,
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
                val diagnostics by viewModel.engineDiagnostics.collectAsState()
                var refresh by remember { mutableIntStateOf(0) }
                val files = liveTorrentFiles(entry, torrentId, viewModel, refresh)
                TorrentDetailScreen(
                    card = card,
                    files = files,
                    onBack = { navController.popBackStack() },
                    onRefresh = { refresh++ },
                    onCopyDownloadDiagnostics = copy@{
                        val report = diagnostics.torrents.firstOrNull { it.torrentId == torrentId }.downloadReport()
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                            ?: return@copy viewModel.emitMessage("剪贴板不可用")
                        clipboard.setPrimaryClip(ClipData.newPlainText("下载诊断", report))
                        if (Build.VERSION.SDK_INT < 33) viewModel.emitMessage("已复制下载诊断")
                    },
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
                val diagnostics by viewModel.engineDiagnostics.collectAsState()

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
                    downloadDiagnostics = diagnostics.torrents.firstOrNull { it.torrentId == torrentId },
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
                onSelect = select@{ tab ->
                    if (currentMainTab == MainTab.SEARCH && tab == currentMainTab) return@select
                    navController.navigate(tab.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            // Do not restore a previous search draft or mode after switching tabs.
                            saveState = currentMainTab != MainTab.SEARCH
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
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
