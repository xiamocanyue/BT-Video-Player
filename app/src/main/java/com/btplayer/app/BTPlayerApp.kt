package com.btplayer.app

import android.app.Application
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Process
import coil.Coil
import com.btplayer.app.core.diagnostics.CrashLog
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.network.NetworkPolicyMonitor
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.core.network.SourceProxy
import com.btplayer.app.core.network.PublicTrackerCatalog
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.data.db.BtPlayerDatabase
import com.btplayer.app.data.db.SourceRuleRepository
import com.btplayer.app.data.db.TorrentRepository
import com.btplayer.app.data.settings.AppSettingsStore
import com.btplayer.app.data.settings.ProxyMode
import com.btplayer.app.data.storage.AtomicSnapshot
import com.btplayer.app.domain.TorrentCoordinatorApi
import com.btplayer.app.domain.DiscoverApi
import com.btplayer.app.domain.SourceCatalogApi
import com.btplayer.app.domain.SubtitleSearchApi
import com.btplayer.app.engine.bt.PieceScheduler
import com.btplayer.app.engine.bt.ResumeDataStore
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.player.MpvPlayerController
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import com.btplayer.app.engine.preview.FramePreviewEngine
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.source.BuiltinRulesLoader
import com.btplayer.app.engine.source.DataStoreMirrors
import com.btplayer.app.engine.source.DataStoreSubscriptionPins
import com.btplayer.app.engine.source.DiscoverService
import com.btplayer.app.engine.source.SubtitleService
import com.btplayer.app.engine.source.SourceCatalog
import com.btplayer.app.engine.source.SourceMirrors
import com.btplayer.app.engine.source.sourceCoverLoader
import com.btplayer.app.engine.source.SourceServices
import com.btplayer.app.engine.source.SourceServicesProvider
import java.io.File
import kotlin.system.exitProcess
import com.btplayer.app.torrent.TorrentForegroundService
import com.btplayer.app.ui.home.ParseQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map

class BtPlayerApp : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                runCatching { CrashLog.append(filesDir, failure) }
                runCatching { DiagnosticLog.recordCrash(failure) }
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, failure)
                } else {
                    Process.killProcess(Process.myPid())
                    exitProcess(10)
                }
            }
        }
        DiagnosticLog.install(this)
        Coil.setImageLoader(container.coverImageLoader)
        container.startup()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var visibleActivities = 0

            override fun onActivityStarted(activity: Activity) { visibleActivities++ }
            override fun onActivityStopped(activity: Activity) {
                visibleActivities = (visibleActivities - 1).coerceAtLeast(0)
                if (visibleActivities == 0 && !activity.isChangingConfigurations) container.onBackground()
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

typealias BTPlayerApp = BtPlayerApp

class AppContainer(context: Context) {
    private val app = context.applicationContext
    private val database by lazy { BtPlayerDatabase.open(app) }

    val torrents by lazy { TorrentRepository(database) }
    val sourceRules by lazy { SourceRuleRepository(database) }
    private val sourceServices by lazy {
        SourceServicesProvider.create(app) {
            val mirrors = sourceMirrors
            val catalog = SourceCatalog(sourceRules, sourceNetwork, DataStoreSubscriptionPins(app), engineScope, mirrors) {
                BuiltinRulesLoader.load(app.assets)
            }
            val subtitles = SubtitleService(sourceNetwork, catalog.activeRules,
                mirrors, subtitleCharsetHelper, storage.btSubtitleWrites) { key ->
                when (key) {
                    is PlaybackMediaKey.Local, is PlaybackMediaKey.Online -> storage.subtitleDirectory(key)
                    is PlaybackMediaKey.Bt -> {
                        val task = torrents.find(key.torrentId)?.takeUnless { it.forgetRequested }
                            ?: throw java.io.IOException("Task unavailable")
                        storage.subtitleDirectory(task.storageIdentity(), key.fileIndex)
                    }
                }
            }
            SourceServices(catalog, DiscoverService(catalog, sourceNetwork, mirrors), subtitles)
        }
    }
    val sourceCatalog: SourceCatalogApi get() = sourceServices.catalog
    val discover: DiscoverApi get() = sourceServices.discover
    val subtitleSearch: SubtitleSearchApi get() = sourceServices.subtitles
    val settings = AppSettingsStore(app)
    internal val sourceNetwork by lazy {
        NetworkStack(settings.settings.map { config ->
            val proxy = when (config.proxyMode) {
                ProxyMode.DIRECT -> SourceProxy.DIRECT
                ProxyMode.HTTP -> SourceProxy.HTTP_CONNECT
                ProxyMode.SOCKS5 -> SourceProxy.SOCKS5
            }
            SourceNetworkSettings(proxy, config.proxyHost, config.proxyPort, config.dohEnabled, config.dohUrl)
        }, activeVpn = networkMonitor::activeSourceVpn) { line ->
            engineScope.launch(Dispatchers.IO) { DiagnosticLog.i("BtSource", line) }
        }
    }
    private val sourceMirrors by lazy { SourceMirrors(sourceNetwork, DataStoreMirrors(app)) }
    internal val coverImageLoader by lazy {
        sourceCoverLoader(app, sourceNetwork, sourceMirrors) { id ->
            (sourceCatalog as? SourceCatalog)?.activeRules?.value?.firstOrNull { it.sourceId == id }
        }
    }
    val snapshots = AtomicSnapshot()
    val storage = StorageManager(app, snapshots)
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default +
        CoroutineExceptionHandler { _, error ->
            DiagnosticLog.e("BtEngine", "Uncaught engine coroutine · ${DiagnosticLog.errorSummary(error)}")
        })
    val networkMonitor by lazy { NetworkPolicyMonitor(app, engineScope) }
    val publicTrackerCatalog by lazy { PublicTrackerCatalog(app) }
    val resumeDataStore by lazy { ResumeDataStore(snapshots, File(app.noBackupFilesDir, "dht_state")) }
    internal val torrentEngine by lazy {
        TorrentCoordinator(
            app, engineScope, torrents, settings, storage, snapshots, networkMonitor,
            publicTrackerCatalog, resumeDataStore, ::PieceScheduler,
        )
    }
    val coordinator: TorrentCoordinatorApi get() = torrentEngine
    internal val parseQueue by lazy {
        ParseQueue(CoroutineScope(engineScope.coroutineContext + Dispatchers.Main.immediate)) {
            TorrentForegroundService.start(app, parsing = true)
        }
    }
    val pieceReader get() = torrentEngine.pieceReader
    val rangeServer by lazy { LocalRangeServer(engineScope, torrentEngine) }
    val subtitleCharsetHelper = SubtitleCharsetHelper()
    private val playerInstance = lazy {
        MpvPlayerController(app, engineScope, rangeServer, torrentEngine, torrents, storage, subtitleCharsetHelper, settings, snapshots, sourceNetwork)
    }
    val playerController by playerInstance
    val previewEngine by lazy {
        FramePreviewEngine(engineScope, rangeServer, torrentEngine, storage, settings)
    }

    internal fun startup() {
        sourceCatalog
        engineScope.launch {
            try {
                torrentEngine.reconcileOnStartup()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next explicit engine action can retry initialization.
            }
        }
    }

    internal fun onBackground() {
        torrentEngine.onAppBackgrounded()
        if (playerInstance.isInitialized()) {
            engineScope.launch(Dispatchers.Main.immediate) { playerController.onAppBackgrounded() }
        }
    }

    internal fun dispatchPlayerHost(action: suspend MpvPlayerController.() -> Unit) {
        engineScope.launch(Dispatchers.Main.immediate) { playerController.action() }
    }
}
