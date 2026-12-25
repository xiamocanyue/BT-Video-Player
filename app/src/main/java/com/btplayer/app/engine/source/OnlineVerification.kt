package com.btplayer.app.engine.source

import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.core.network.UnsafeSourceAddress
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl

/** One user-driven verification. No cookies or full page HTML leave the WebView. */
internal class OnlineVerification(val start: HttpUrl) {
    init {
        require(start.isHttps && start.port == 443 && start.username.isEmpty() && start.password.isEmpty())
    }

    class VideoPage(val url: HttpUrl, val videos: String) {
        override fun toString() = "VideoPage"
    }

    private val answer = CompletableDeferred<VideoPage>()
    private val navigation = SourceNetworkPolicy(exactOrigin = start)
    private val resources = SourceNetworkPolicy(allowedHosts = setOf(start.host, "challenges.cloudflare.com"))

    fun allowed(raw: String, mainFrame: Boolean): HttpUrl? {
        val url = try {
            (if (mainFrame) navigation else resources).url(raw)
        } catch (_: UnsafeSourceAddress) {
            return null
        }
        return url.takeIf { it.port == 443 && !it.encodedPath.endsWith(".m3u8", true) }
    }

    fun submit(document: String, videos: String): Boolean {
        val url = allowed(document, true) ?: return false
        if (videos.isBlank() || videos.length > MAX_VIDEO_HTML) return false
        return answer.complete(VideoPage(url, videos))
    }

    fun fail() = answer.completeExceptionally(IOException("网页验证未完成"))

    suspend fun await() = try {
        answer.await()
    } finally {
        answer.cancel()
    }

    override fun toString() = "OnlineVerification"

    companion object {
        const val MAX_VIDEO_HTML = 128 * 1024
    }
}
