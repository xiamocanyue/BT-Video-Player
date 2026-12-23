package com.btplayer.app.ui.browser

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.engine.source.isSubtitleCatPage
import com.btplayer.app.engine.source.subtitleCatSelection
import java.net.InetAddress
import okhttp3.Dns
import okhttp3.HttpUrl
import org.json.JSONArray

/**
 * Checks whether an IP resolved by local DNS is a genuine local/private LAN target that WebView must not reach.
 *
 * Intentionally allows RFC 2544 (`198.18.0.0/15`), which Android VPN/TUN clients (Clash/Mihomo/V2Ray/sing-box)
 * use for Fake-IP routing so user-driven browsing works normally over a VPN.
 */
internal fun isForbiddenBrowserAddress(address: InetAddress): Boolean {
    val bytes = address.address
    if (bytes.size == 4) return isForbiddenBrowserIpv4(bytes, 0)
    if (bytes.size != 16) return true
    if ((0..9).all { bytes[it].toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1) {
        return isForbiddenBrowserIpv4(bytes, 12)
    }
    if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isAnyLocalAddress) {
        return true
    }
    val first = bytes[0].toInt() and 255
    // Unique local IPv6 (fc00::/7) and multicast (ff00::/8)
    return (first and 0xfe) == 0xfc || first == 0xff
}

private fun isForbiddenBrowserIpv4(bytes: ByteArray, offset: Int): Boolean {
    val a = bytes[offset].toInt() and 255
    val b = bytes[offset + 1].toInt() and 255
    return when (a) {
        0, 10, 127, in 224..255 -> true
        100 -> b in 64..127 // CGNAT
        169 -> b == 254 // link-local
        172 -> b in 16..31 // RFC1918
        192 -> b == 168 // RFC1918
        else -> false // Allows public IPv4 AND 198.18.0.0/15 VPN Fake-IP
    }
}

/** User-driven browsing only. Never give a rule access to this WebView or send its cookies to a client. */
internal class BrowserSession(
    private val onVisit: (HttpUrl) -> Unit,
    private val onFailure: (String) -> Unit,
    private val subtitleMode: Boolean = false,
) {
    var subtitlePick by mutableStateOf<SubtitleCandidate?>(null)
    var current by mutableStateOf<HttpUrl?>(null)
        private set
    var canBack by mutableStateOf(false)
    var canForward by mutableStateOf(false)
    var progress by mutableStateOf(0)
    var links by mutableStateOf<List<BrowserLink>>(emptyList())
    var picked by mutableStateOf<BrowserLink?>(null)
    var pageError by mutableStateOf<String?>(null)
    private var generation = 0
    private var view: WebView? = null

    // POST bypasses shouldOverrideUrlLoading. Keep its source separate from a provisional page start.
    @Volatile private var document: HttpUrl? = null

    fun navigate(url: HttpUrl) {
        clearPage()
        current = url
        view?.loadUrl(url.toString())
    }

    fun goBack() { if (canBack) view?.goBack() else home() }
    fun goForward() { if (canForward) view?.goForward() }
    fun reload() {
        pageError = null
        view?.reload()
    }

    private fun clearPage() {
        generation++
        subtitlePick = null
        picked = null
        links = emptyList()
        pageError = null
        progress = 0
    }

    fun home() {
        clearPage()
        current = null
        document = null
        canBack = false
        canForward = false
        view?.stopLoading()
    }

    fun release(web: WebView) {
        if (view === web) view = null
        web.destroy()
    }

    fun resume() { view?.onResume() }
    fun pause() { view?.onPause() }

    var wideLayout by mutableStateOf(false)
        private set

    fun togglePageLayout() {
        wideLayout = !wideLayout
        view?.settings?.applyPageLayout()
    }

    private fun WebSettings.applyPageLayout() {
        // Avoid shrinking desktop-width pages on phones. Overview remains available for fixed-width tables.
        useWideViewPort = wideLayout
        loadWithOverviewMode = wideLayout
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context): WebView = WebView(context).apply {
        view = this
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isSaveEnabled = false
        settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true) // Route window.open and target=_blank to onCreateWindow.
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            safeBrowsingEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            applyPageLayout()
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message,
            ): Boolean = false

            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onProgressChanged(web: WebView, value: Int) {
                if (web === view) this@BrowserSession.progress = value
            }
        }
        webViewClient = client
        setDownloadListener { url, _, _, mime, _ ->
            if (view !== this) return@setDownloadListener
            if (subtitleMode) {
                val file = subtitleCatSelection(url.orEmpty())
                if (file == null) onFailure("只支持本站的 SRT 或 ZIP 字幕")
                else if (subtitlePick == null) subtitlePick = file
                return@setDownloadListener
            }
            val link = browserLink(url.orEmpty())
            val checked = browserUrl(url.orEmpty())
            picked = link?.let(::withPageDetails) ?: if (checked != null && mime in setOf("application/x-bittorrent", "application/x-torrent")) {
                BrowserLink(checked.toString(), "种子文件", true)
            } else null
            if (picked == null) onFailure("仅支持磁力与种子文件")
        }
        current?.let { loadUrl(it.toString()) }
    }

    private fun withPageDetails(item: BrowserLink): BrowserLink =
        links.firstOrNull { it.link == item.link } ?: item

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest): Boolean {
            if (web !== view || current == null) return true
            val raw = request.url.toString()
            if (subtitleMode && request.isForMainFrame) {
                val target = browserUrl(raw)
                if (target == null || !isSubtitleCatPage(target)) {
                    if (request.hasGesture()) onFailure("仅允许在 SubtitleCat 站内浏览")
                    return true
                }
                val file = subtitleCatSelection(raw)
                if (file != null) {
                    if (request.hasGesture() && subtitlePick == null) subtitlePick = file
                    return true
                }
                return false
            }
            val item = browserLink(raw)
            if (item != null) {
                if (request.isForMainFrame && request.hasGesture()) picked = withPageDetails(item)
                return true
            }
            val target = browserUrl(raw)
            if (target == null) {
                if (request.isForMainFrame && request.hasGesture()) onFailure("仅允许公网 HTTPS 网页")
                return true
            }
            return request.isForMainFrame &&
                !allowPageNavigation(current, target, request.hasGesture(), request.isRedirect)
        }

        // Screen against local/LAN SSRF while staying compatible with VPN Fake-IP (198.18.0.0/15) and proxy DNS.
        override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest): WebResourceResponse? {
            val raw = request.url.toString()
            val scheme = request.url.scheme?.lowercase().orEmpty()
            if (!request.isForMainFrame && (scheme == "data" || scheme == "blob" || scheme == "about")) {
                return null
            }
            val target = browserUrl(raw)
                ?.takeIf { !subtitleMode || !request.isForMainFrame || isSubtitleCatPage(it) }
                ?: return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())
            if (request.isForMainFrame && request.method == "POST" &&
                !allowPageNavigation(document, target, request.hasGesture(), request.isRedirect)
            ) {
                return WebResourceResponse("text/plain", "UTF-8", 204, "No Content", emptyMap(), null)
            }
            val resolved = runCatching { Dns.SYSTEM.lookup(target.host) }.getOrNull()
            if (resolved != null && resolved.any(::isForbiddenBrowserAddress)) {
                DiagnosticLog.w("BtBrowser", "Intercept blocked SSRF mainFrame=${request.isForMainFrame}")
                return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())
            }
            return null
        }

        override fun onPageStarted(web: WebView, url: String, favicon: Bitmap?) {
            if (web !== view || current == null) return
            val safe = browserUrl(url)
            if (safe == null || (subtitleMode && !isSubtitleCatPage(safe))) {
                web.stopLoading()
                home()
                onFailure("地址不受支持，已停止加载")
                return
            }
            clearPage()
            current = safe
        }

        override fun doUpdateVisitedHistory(web: WebView, url: String, reload: Boolean) {
            if (web !== view || current == null) return
            val safe = browserUrl(url) ?: return
            document = safe
            if (safe != current) {
                clearPage()
                current = safe
                scan()
            }
            canBack = web.canGoBack()
            canForward = web.canGoForward()
        }

        override fun onPageFinished(web: WebView, url: String) {
            if (web !== view || current == null) return
            val safe = browserUrl(url)
            if (safe != null) {
                current = safe
                document = safe
            }
            progress = 100
            canBack = web.canGoBack()
            canForward = web.canGoForward()
            if (pageError == null && !subtitleMode) {
                current?.let(onVisit)
                scan()
                val epoch = generation
                for (delay in listOf(1500L, 4500L)) web.postDelayed({
                    if (web === view && generation == epoch && web.isShown) scan()
                }, delay)
            }
        }

        override fun onReceivedError(web: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (web === view && request.isForMainFrame) {
                val desc = error.description?.toString().orEmpty()
                DiagnosticLog.w("BtBrowser", "MainFrame error code=${error.errorCode} desc=$desc")
                pageError = when {
                    "TIMED_OUT" in desc -> "连接超时（该站点可能需要开启梯子/代理或更换站点）"
                    "NAME_NOT_RESOLVED" in desc -> "无法解析域名（请检查网络或代理 DNS）"
                    "CONNECTION_RESET" in desc || "CONNECTION_CLOSED" in desc || "CONNECTION_REFUSED" in desc ->
                        "连接被重置或拦截（建议开启代理、换站或用系统浏览器）"
                    "SSL" in desc || "CERT" in desc -> "HTTPS 证书校验异常（可能被网络拦截，可换站尝试）"
                    desc.isNotBlank() -> "网页无法打开（$desc）"
                    else -> "网页无法打开，可重试、换站或用系统浏览器打开"
                }
            }
        }

        override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (web === view) {
                DiagnosticLog.e("BtBrowser", "Render process gone didCrash=${detail.didCrash()}")
                view = null
                home()
                onFailure("网页进程已结束，请重新打开")
            }
            return true
        }
    }

    fun scan() {
        if (subtitleMode) return
        val web = view ?: return
        val epoch = generation
        val allowBareHash = current?.host?.removePrefix("www.")?.let(::isPublicDhtHost) == true
        val script = SCAN_PUBLIC_LINKS + if (allowBareHash) "(true)" else "(false)"
        web.evaluateJavascript(script) { response ->
            if (generation != epoch || view !== web || response == null || response.length > MAX_BROWSER_TEXT) return@evaluateJavascript
            val rows = runCatching { JSONArray(response) }.getOrNull() ?: return@evaluateJavascript
            val seen = linkedMapOf<String, BrowserLink>()
            for (i in 0 until minOf(rows.length(), MAX_BROWSER_LINKS)) {
                val row = rows.optJSONArray(i) ?: continue
                val item = sniffedBrowserLink(
                    row.optString(0), row.optString(1), row.optString(2), allowBareHash,
                ) ?: continue
                seen.putIfAbsent(item.link, item)
            }
            links = seen.values.toList()
        }
    }
}

// Fixed app code only, no string interpolation, injected callbacks, page source or form fields.
private const val SCAN_PUBLIC_LINKS = """
(function(allowBareHash){
  var out=[], seen=new Set(), budget=24000;
  var infoLabel=/^(?:info[ _-]?hash|btih|种子哈希值?)\s*[:：=]?$/i;
  var excluded='script,style,form,input,textarea,select,[contenteditable],[hidden],[aria-hidden="true"]';
  function visible(el){
    return el && !el.closest(excluded) && el.getClientRects().length && getComputedStyle(el).visibility==='visible';
  }
  function context(el){
    var row=el.closest('tr,li,article,[role="row"],.result,.torrent-item');
    if(!row)return '';
    var walker=document.createTreeWalker(row,NodeFilter.SHOW_TEXT), text='';
    for(var i=0;i<48 && text.length<240;i++){
      var n=walker.nextNode(); if(!n)break;
      var part=n.nodeValue.slice(0,120).trim(), p=n.parentElement;
      if(!part || !visible(p) || /(:\/\/|magnet:)/i.test(part))continue;
      text+=part+'\n';
    }
    return text.slice(0,240);
  }
  function add(url,label,el){
    if (!url || url.length>4096 || seen.has(url) || out.length>=50) return;
    label=(label||'').slice(0,120);
    var hint=context(el), cost=url.length+label.length+hint.length+16;
    if(cost>budget)return;
    seen.add(url); budget-=cost; out.push([url,label,hint]);
  }
  var anchors=document.links;
  for(var i=0;i<anchors.length && i<1500 && out.length<50;i++){
    var a=anchors[i], href=a.href;
    if(typeof href!=='string')continue;
    var pathLink=a.protocol==='https:' && /\/magnet\/[0-9a-f]{40}\/?$/i.test(a.pathname);
    if(pathLink || /^magnet:\?/i.test(href) || /\.torrent(?:[?#]|$)/i.test(href)){
      if(visible(a)) add(pathLink?href.split(/[?#]/,1)[0]:href,
        [a.title,a.getAttribute('aria-label'),a.innerText].filter(Boolean).join('\n'),a);
    }
  }
  if(document.body){
    var walker=document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT), previousLabel='';
    for(var j=0;j<2500 && out.length<50;j++){
      var n=walker.nextNode(); if(!n)break;
      var text=n.nodeValue.slice(0,4096), p=n.parentElement;
      var value=text.trim();
      if(!value)continue;
      var prefix=previousLabel;
      previousLabel='';
      if(infoLabel.test(value) && visible(p))previousLabel=value;
      // Accept an entire hash field, including a label in the preceding table cell.
      if(n.nodeValue.length<=4096 && /[a-f0-9]{40}$/i.test(value)){
        var field=value.slice(0,-40).trim();
        if((field?infoLabel.test(field):prefix||allowBareHash) && visible(p)){
          add(value.slice(-40),field||prefix,p);
        }
      }
      if(!/magnet:\?/i.test(text)||!visible(p))continue;
      (text.match(/magnet:\?[^\s<>"'，；。、,;]+/ig)||[]).forEach(function(u){add(u,'',p);});
    }
  }
  return out;
})
"""
