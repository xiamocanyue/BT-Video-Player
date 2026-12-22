package com.btplayer.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import com.btplayer.app.ui.browser.BrowserActivity
import com.btplayer.app.ui.browser.MAX_BROWSER_TEXT
import com.btplayer.app.ui.home.ParseAction
import com.btplayer.app.ui.navigation.BtPlayerRoot
import com.btplayer.app.ui.theme.BtPlayerTheme

class MainActivity : ComponentActivity() {
    private val viewModel: BtPlayerViewModel by viewModels()

    // Accept actions only from the non-exported browser we launched, never from an external share intent.
    private val browser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data ?: return@registerForActivityResult
            val action = ParseAction.entries.firstOrNull { it.name == data.getStringExtra(BrowserActivity.ACTION) }
            val file = data.getStringExtra(BrowserActivity.FILE)
            val text = data.getStringExtra(Intent.EXTRA_TEXT)
            when {
                file != null -> viewModel.receiveTorrent(TorrentInput.TorrentDocument(Uri.fromFile(java.io.File(file))))
                text != null && action != null -> viewModel.receiveTorrent(TorrentInput.Magnet(Uri.parse(text)), action)
                text != null -> viewModel.receiveMagnetText(text)
            }
        }
    }

    internal fun launchBrowser(input: String, shared: Boolean = false, initialUrl: okhttp3.HttpUrl? = null) =
        browser.launch(BrowserActivity.intentFor(this, input, shared, initialUrl))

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
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            if (text.length in 1..MAX_BROWSER_TEXT) launchBrowser(text, shared = true)
            return
        }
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
