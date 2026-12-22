package com.btplayer.app.ui.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.btplayer.app.BtPlayerApp
import com.btplayer.app.MainActivity
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.bt.MAX_TORRENT_BYTES
import com.btplayer.app.engine.source.subtitleCatSearchUrl
import com.btplayer.app.ui.home.ParseAction
import com.btplayer.app.ui.theme.BtPlayerTheme
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONArray

class BrowserActivity : ComponentActivity() {
    companion object {
        internal const val ACTION = "parseAction"
        internal const val FILE = "torrentDocument"
        private const val SHARED = "sharedInput"
        private const val INITIAL_URL = "initialUrl"
        private const val SUBTITLE_SEARCH = "subtitleSearch"
        internal const val SUBTITLE_FILE = "subtitleFile"

        internal fun subtitleIntent(context: Context, keyword: String) =
            Intent(context, BrowserActivity::class.java).putExtra(SUBTITLE_SEARCH, keyword.trim().take(160))

        internal fun intentFor(context: Context, input: String, shared: Boolean, initialUrl: HttpUrl? = null) =
            Intent(context, BrowserActivity::class.java)
                .putExtra(Intent.EXTRA_TEXT, input.take(MAX_BROWSER_TEXT))
                .putExtra(SHARED, shared)
                .putExtra(INITIAL_URL, initialUrl?.toString())

        fun open(context: Context, input: String = "", initialUrl: HttpUrl? = null) {
            val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<MainActivity>().firstOrNull()
            activity?.launchBrowser(input, initialUrl = initialUrl)
        }
    }

    private lateinit var session: BrowserSession
    private val metadataClient by lazy { NetworkStack(flowOf(SourceNetworkSettings())) }
    private var busy by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val subtitleQuery = intent.getStringExtra(SUBTITLE_SEARCH)
        if (subtitleQuery != null) {
            session = BrowserSession({}, ::notice, subtitleMode = true)
            browse(subtitleCatSearchUrl(subtitleQuery), external = false)
            val settings = (application as BtPlayerApp).container.settings
            setContent {
                val config by settings.settings.collectAsState(initial = AppSettings())
                BtPlayerTheme(config.themeMode, config.accentKey) {
                    SubtitleBrowserScreen(session, ::finish) { url ->
                        setResult(RESULT_OK, Intent().putExtra(SUBTITLE_FILE, url))
                        finish()
                    }
                }
            }
            return
        }
        val library = BrowserLibrary(this)
        session = BrowserSession(library::visit, ::notice)
        val input = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
        val shared = intent.getBooleanExtra(SHARED, false)
        val sharedLinks = if (shared) sharedBrowserLinks(input) else emptyList()
        if (sharedLinks.isNotEmpty()) session.links = sharedLinks
        val initial = when {
            !shared -> input
            sharedLinks.isNotEmpty() -> ""
            else -> Regex("""https://[^\s<>"']+""", RegexOption.IGNORE_CASE).find(input)?.value ?: input.take(512)
        }
        val autoUrl = if (shared) null else intent.getStringExtra(INITIAL_URL)?.let(::browserUrl)
        if (autoUrl != null) {
            browse(autoUrl, external = false)
        }
        val directory = File(cacheDir, "web_torrents")
        lifecycleScope.launch(Dispatchers.IO) {
            val expired = System.currentTimeMillis() - 86_400_000L
            directory.listFiles()?.filter { it.isFile && it.lastModified() < expired }?.forEach { it.delete() }
        }
        val settings = (application as BtPlayerApp).container.settings
        setContent {
            val config by settings.settings.collectAsState(initial = AppSettings())
            BtPlayerTheme(config.themeMode, config.accentKey) {
                BackHandler(enabled = session.current != null) { session.goBack() }
                BrowserScreen(session, library, initial, sharedLinks.isNotEmpty(), busy, ::finish, ::notice,
                    ::browse, ::copy, ::submit, ::torrent)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        session.resume()
    }

    override fun onPause() {
        session.pause()
        super.onPause()
    }

    private fun notice(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun browse(target: HttpUrl, external: Boolean) {
        if (!external && runCatching { WebView.getCurrentWebViewPackage() }.getOrNull() != null) {
            session.navigate(target)
            return
        }
        if (!external) {
            notice("系统 WebView 不可用，请选择外部浏览器")
            return
        }
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(target.toString())).addCategory(Intent.CATEGORY_BROWSABLE)
        runCatching { startActivity(Intent.createChooser(view, "选择浏览器")) }.onFailure { notice("无法打开浏览器") }
    }

    private fun copy(text: String) {
        runCatching {
            requireNotNull(getSystemService(ClipboardManager::class.java))
                .setPrimaryClip(ClipData.newPlainText("磁力链接", text))
        }.onSuccess { notice("已复制短磁力") }.onFailure { notice("剪贴板不可用") }
    }

    private fun submit(text: String, action: ParseAction?) {
        if (busy) return
        setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_TEXT, text).putExtra(ACTION, action?.name))
        finish()
    }

    private fun torrent(link: BrowserLink) {
        if (busy || !link.isTorrent || browserUrl(link.link) == null) return
        busy = true
        lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val result = metadataClient.get("browser", link.link, limitBytes = MAX_TORRENT_BYTES)
                    val response = (result as? SourceResult.Success)?.value ?: error("Unavailable")
                    check(response.status == 200 && !response.truncated && response.body.firstOrNull() == 'd'.code.toByte())
                    val dir = File(cacheDir, "web_torrents").apply { mkdirs() }
                    File.createTempFile("download-", ".torrent", dir).apply { writeBytes(response.body) }
                }
                setResult(RESULT_OK, Intent().putExtra(FILE, saved.absolutePath))
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice("获取种子失败，请使用系统浏览器下载后导入")
            } finally {
                busy = false
            }
        }
    }
}

internal typealias Template = SearchSiteTemplate

internal class BrowserLibrary(context: Context) {
    private val prefs = context.getSharedPreferences("browser_library", Context.MODE_PRIVATE)
    var record by mutableStateOf(prefs.getBoolean("record", false))
        private set
    var history by mutableStateOf(loadSites("history"))
        private set
    var bookmarks by mutableStateOf(loadSites("bookmarks"))
        private set
    var templates by mutableStateOf(loadTemplates())
        private set

    private fun array(key: String) = runCatching { JSONArray(prefs.getString(key, "[]")) }.getOrDefault(JSONArray())
    private fun loadSites(key: String): List<HttpUrl> {
        val saved = array(key)
        return (0 until saved.length()).mapNotNull { browserUrl(saved.optString(it)) }
    }

    private fun loadTemplates(): List<SearchSiteTemplate> {
        if (!prefs.contains("templates")) return DEFAULT_BROWSER_TEMPLATES
        val saved = array("templates")
        val legacy = !prefs.contains("templatesVersion")
        // Before categories were introduced the only default was Bing.
        if (legacy && saved.length() == 1) {
            val only = saved.optJSONArray(0)
            if (only != null && only.length() < 4 && !only.optBoolean(2) &&
                only.optString(1) == "https://www.bing.com/search?q={keyword}") return DEFAULT_BROWSER_TEMPLATES
        }
        return (0 until saved.length()).mapNotNull { index ->
            val item = saved.optJSONArray(index) ?: return@mapNotNull null
            savedBrowserSite(item.optString(0), item.optString(1), item.optBoolean(2), item.optString(3), legacy)
        }
    }

    fun restoreDefaults() {
        templates = DEFAULT_BROWSER_TEMPLATES
        prefs.edit().remove("templates").apply()
    }

    fun setRecording(enabled: Boolean) {
        record = enabled
        prefs.edit().putBoolean("record", enabled).apply()
    }

    private fun saveSites(key: String, urls: List<HttpUrl>) {
        prefs.edit().putString(key, JSONArray(urls.map { it.toString() }).toString()).apply()
    }

    // Keep domain shortcuts only. Page paths and query strings may contain credentials.
    fun origin(url: HttpUrl) = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
    fun visit(url: HttpUrl) {
        if (!record) return
        history = (listOf(origin(url)) + history).distinct().take(30)
        saveSites("history", history)
    }

    fun clearHistory() {
        history = emptyList()
        saveSites("history", history)
    }

    fun toggle(url: HttpUrl) {
        val site = origin(url)
        bookmarks = if (site in bookmarks) bookmarks - site else (listOf(site) + bookmarks).take(50)
        saveSites("bookmarks", bookmarks)
    }

    fun update(previous: SearchSiteTemplate?, next: SearchSiteTemplate?) {
        templates = templates.toMutableList().apply {
            when {
                previous == null && next != null -> add(next)
                next == null && previous != null -> remove(previous)
                previous != null && next != null -> set(indexOf(previous), next)
            }
        }
        val saved = JSONArray()
        templates.forEach {
            saved.put(JSONArray().put(it.name).put(it.path).put(it.external).put(it.category.name))
        }
        prefs.edit().putString("templates", saved.toString()).putInt("templatesVersion", 2).apply()
    }
}
