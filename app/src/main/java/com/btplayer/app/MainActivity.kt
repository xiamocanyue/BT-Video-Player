package com.btplayer.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.btplayer.app.domain.TorrentInput
import com.btplayer.app.ui.BtPlayerViewModel
import com.btplayer.app.ui.navigation.BtPlayerRoot
import com.btplayer.app.ui.theme.BtPlayerTheme

class MainActivity : ComponentActivity() {
    private val viewModel: BtPlayerViewModel by viewModels()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Refusing POST_NOTIFICATIONS only hides status bar notifications; in-app controls stay active.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        maybeRequestNotifications()
        if (savedInstanceState == null) handleIncomingIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsState()

            LaunchedEffect(settings.flagSecureEnabled) {
                if (settings.flagSecureEnabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            BtPlayerTheme(
                themeMode = settings.themeMode,
                accentKey = settings.accentKey,
            ) {
                BtPlayerRoot(
                    viewModel = viewModel,
                    onOpenPlayer = { target, title, resumeAtMs ->
                        startActivity(PlayerActivity.createIntent(this, target, title, resumeAtMs))
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        val data = intent.data ?: return
        when (data.scheme?.lowercase()) {
            "magnet" -> viewModel.receiveTorrent(TorrentInput.Magnet(data))
            "content", "file" -> viewModel.receiveTorrent(TorrentInput.TorrentDocument(data))
        }
    }

    private fun maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
