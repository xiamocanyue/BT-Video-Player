package com.btplayer.app.torrent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.btplayer.app.BtPlayerApp
import com.btplayer.app.MainActivity
import com.btplayer.app.engine.bt.DownloadActivity
import com.btplayer.app.engine.bt.BatchResumeFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class TorrentForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container by lazy { (application as BtPlayerApp).container }
    private val notifications by lazy { requireNotNull(getSystemService(NotificationManager::class.java)) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var started = false
    private var timedOut = false
    private var stopping = false
    private var parseOnly = true

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "BT 下载", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (timedOut || stopping) return START_NOT_STICKY
        if (intent?.action != PARSE) parseOnly = false
        if (!started) {
            // The platform permits the service to start even when notification permission is denied.
            try {
                ServiceCompat.startForeground(
                    this, NOTIFICATION, notification(container.torrentEngine.downloadActivity.value),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                started = true
            } catch (_: RuntimeException) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            scope.launch {
                try {
                    container.torrentEngine.foregroundStarted()
                    val parsing = container.parseQueue.groups.map { groups -> groups.sumOf { it.activeMagnets } }
                        .distinctUntilChanged()
                    combine(
                        container.torrentEngine.downloadActivity, container.networkMonitor.state, parsing,
                    ) { download, network, count -> Triple(download, network.hasWifi, count) }.collect { (download, wifi, count) ->
                        if (parseOnly && count == 0 && download.activeTasks == 0 && download.waitingTasks == 0) {
                            updateLocks(false, false)
                            stopSelf()
                            return@collect
                        }
                        updateLocks(!timedOut && !stopping && (download.activeTasks > 0 || count > 0), wifi)
                        try {
                            notifications.notify(NOTIFICATION, notification(download, count))
                        } catch (_: SecurityException) {
                            // Android can hide the notification while the dataSync service continues.
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    stopSelf()
                } finally {
                    updateLocks(false, false)
                }
            }
        }
        when (intent?.action) {
            PAUSE -> command { container.torrentEngine.pauseAllDownloads() }
            RESUME -> command { container.torrentEngine.resumeAllDownloads() }
            STOP -> {
                stopping = true
                container.parseQueue.stopAll()
                updateLocks(false, false)
                command {
                    try {
                        container.torrentEngine.stopAllNetworking()
                    } finally {
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        container.parseQueue.stopAll()
        container.torrentEngine.foregroundEnded(limit = true)
        try {
            scope.cancel()
            updateLocks(false, false)
            stopForeground(STOP_FOREGROUND_REMOVE)
        } finally {
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        updateLocks(false, false)
        if (started && !timedOut) container.torrentEngine.foregroundEnded(limit = false)
        super.onDestroy()
    }

    private fun command(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BatchResumeFailure) {
                // Keep the service alive for the downloads that resumed successfully.
            } catch (_: Exception) {
                updateLocks(false, false)
                stopSelf()
            }
        }
    }

    private fun notification(
        download: DownloadActivity,
        parsing: Int = container.parseQueue.groups.value.sumOf { it.activeMagnets },
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val status = when {
            parsing > 0 && download.activeTasks == 0 -> "正在解析 $parsing 个磁力链接"
            download.activeTasks > 0 -> "${download.activeTasks} 个任务 · ${download.bytesPerSecond / 1024} KiB/s"
            download.waitingForWifi > 0 && download.waitingForWifi == download.waitingTasks ->
                "${download.waitingForWifi} 个任务等待 Wi-Fi"
            download.waitingTasks > 0 -> "${download.waitingTasks} 个任务等待恢复联网或存储"
            else -> "当前无活动下载"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("BT Player")
            .setContentText(if (parsing > 0 && download.activeTasks > 0) "$status · 解析中 $parsing" else status)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, download.percent ?: 0, (download.activeTasks > 0 || parsing > 0) && download.percent == null)
            .addAction(0, "暂停全部", action(PAUSE, 1))
            .addAction(0, "恢复下载", action(RESUME, 2))
            .addAction(0, "停止", action(STOP, 3))
            .build()
    }

    private fun action(action: String, request: Int): PendingIntent = PendingIntent.getService(
        this, request, Intent(this, TorrentForegroundService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
    )

    @Suppress("DEPRECATION")
    private fun updateLocks(activeDownload: Boolean, onWifi: Boolean) {
        if (activeDownload && wakeLock == null) {
            val power = getSystemService(PowerManager::class.java)
            wakeLock = runCatching {
                power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BTPlayer:download")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
        } else if (!activeDownload) {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = null
        }
        if (activeDownload && onWifi && wifiLock == null) {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = runCatching {
                wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BTPlayer:download")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
        } else if (!activeDownload || !onWifi) {
            runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
            wifiLock = null
        }
    }

    companion object {
        private const val CHANNEL = "bt_downloads"
        private const val NOTIFICATION = 21
        private const val PAUSE = "com.btplayer.app.action.PAUSE_DOWNLOADS"
        private const val RESUME = "com.btplayer.app.action.RESUME_DOWNLOADS"
        private const val STOP = "com.btplayer.app.action.STOP_DOWNLOADS"

        private const val PARSE = "com.btplayer.app.action.PARSE"

        fun start(context: Context, parsing: Boolean = false): Boolean = try {
            val intent = Intent(context, TorrentForegroundService::class.java)
            if (parsing) intent.action = PARSE
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
