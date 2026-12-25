package com.btplayer.app.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.btplayer.app.core.network.PublicSourceDns
import com.btplayer.app.engine.source.OnlineVerification
import okhttp3.Dns
import org.json.JSONTokener

@Composable
internal fun OnlineVerificationDialog(request: OnlineVerification, onCancel: () -> Unit) {
    var accepted by remember(request) { mutableStateOf(false) }
    var error by remember(request) { mutableStateOf(false) }
    val session = remember(request) { VerificationSession(request) { error = it } }
    BackHandler(onBack = onCancel)
    if (!accepted) {
        AlertDialog(
            onDismissRequest = onCancel,
            title = { Text("播放来源需要网页验证") },
            text = {
                Text("在内置浏览器中打开 ${request.start.host} 完成验证。页面使用系统网络和浏览器会话。" +
                    "请勿输入账号或密码。检测到可用视频后会自动返回播放器。")
            },
            confirmButton = { TextButton(onClick = { accepted = true }) { Text("打开验证页") } },
            dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
        )
        return
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(request.start.host, Modifier.weight(1f), maxLines = 2)
                TextButton(onClick = session::reload) { Text("刷新") }
                TextButton(onClick = onCancel) { Text("取消") }
            }
            if (error) {
                Text("验证页加载失败，请刷新或取消", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
            }
            AndroidView(
                factory = session::create,
                onRelease = session::release,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

private class VerificationSession(
    private val request: OnlineVerification,
    private val showError: (Boolean) -> Unit,
) {
    private var browser: WebView? = null
    private var generation = 0
    private val dns = PublicSourceDns(Dns.SYSTEM)

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context): FrameLayout = FrameLayout(context).apply {
        try {
            val web = WebView(context)
            browser = web
            web.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            web.isSaveEnabled = false
            with(web.settings) {
                allowContentAccess = false
                allowFileAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                javaScriptEnabled = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(true)
                setGeolocationEnabled(false)
                mediaPlaybackRequiresUserGesture = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                safeBrowsingEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
            web.setDownloadListener { _, _, _, _, _ -> }
            web.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message) = false
                override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            }
            web.webViewClient = client
            addView(web)
            reload()
        } catch (_: RuntimeException) {
            request.fail()
        }
    }

    fun reload() {
        showError(false)
        generation++
        browser?.loadUrl(request.start.toString())
    }

    fun release(container: FrameLayout) {
        generation++
        val old = browser
        browser = null
        container.removeAllViews()
        old?.destroy()
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(web: WebView, resource: WebResourceRequest): Boolean =
            web !== browser || request.allowed(resource.url.toString(), resource.isForMainFrame) == null

        override fun shouldInterceptRequest(web: WebView, resource: WebResourceRequest): WebResourceResponse? {
            val url = request.allowed(resource.url.toString(), resource.isForMainFrame)
            if (url != null && resource.method in setOf("GET", "POST", "OPTIONS", "HEAD") &&
                runCatching { dns.lookup(url.host) }.isSuccess) return null
            if (resource.isForMainFrame) web.post { if (web === browser) showError(true) }
            return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())
        }

        override fun onPageStarted(web: WebView, url: String, favicon: Bitmap?) {
            if (web !== browser) return
            generation++
            if (request.allowed(url, true) == null) {
                web.stopLoading()
                showError(true)
            }
        }

        override fun onReceivedError(web: WebView, resource: WebResourceRequest, error: WebResourceError) {
            if (web === browser && resource.isForMainFrame) showError(true)
        }

        override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (web === browser) {
                generation++
                request.fail()
            }
            return true
        }

        override fun onPageFinished(web: WebView, url: String) {
            if (web !== browser || request.allowed(url, true) == null || web.url != url) return
            inspect(web, ++generation)
        }
    }

    // Observe only the visible, user-opened page. Never submit forms or interact with a challenge.
    private fun inspect(web: WebView, epoch: Int) {
        if (generation != epoch || browser !== web) return
        val url = web.url?.takeIf { request.allowed(it, true) != null } ?: return
        if (!web.isShown || !web.hasWindowFocus()) {
            web.postDelayed({ inspect(web, epoch) }, 700)
            return
        }
        web.evaluateJavascript(VIDEO_ELEMENTS) { raw ->
            if (generation != epoch || browser !== web) return@evaluateJavascript
            val html = raw?.takeIf { it.length <= 2 * OnlineVerification.MAX_VIDEO_HTML }
                ?.let { runCatching { JSONTokener(it).nextValue() as? String }.getOrNull() }
            if (web.url != url || html == null || !request.submit(url, html)) {
                web.postDelayed({ inspect(web, epoch) }, 700)
            }
        }
    }
}

// Rebuild only the attributes consumed by OnlineSource. Never return the document or input fields.
private const val VIDEO_ELEMENTS = """
(function() {
  function attr(node, name) {
    var value = node.getAttribute(name) || '';
    return value.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');
  }
  var html = '';
  for (var v of document.querySelectorAll('video')) {
    var sources = '';
    for (var s of [v].concat(Array.from(v.querySelectorAll('source')))) {
      var src = attr(s, 'src'), type = attr(s, 'type');
      if (!src || (!/\.m3u8([?#]|$)/i.test(src) && !/application\/(vnd.apple.mpegurl|x-mpegurl)/i.test(type))) continue;
      sources += '<source src="' + src + '" type="' + type + '">';
      if (sources.length > 131072) return '';
    }
    if (sources) html += '<video title="' + attr(v,'title') + '" aria-label="' + attr(v,'aria-label') + '">' + sources + '</video>';
    if (html.length > 131072) return '';
  }
  return html;
})()
"""
