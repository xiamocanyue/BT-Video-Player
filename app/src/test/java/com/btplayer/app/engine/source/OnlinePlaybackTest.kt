package com.btplayer.app.engine.source

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.data.db.PlaybackHistoryEntity
import java.io.IOException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class OnlinePlaybackTest {
    private val key = PlaybackMediaKey.Online("video.example", "DEMO-001")
    private val template = "https://video.example/watch/{code}"

    fun historyKeepsWorkAndOriginButNotTemporaryUrls() {
        val image = CoverRef("media", "https://image.example/cover.jpg")
        val entry = PlaybackHistoryEntity(key.encoded, positionMs = 30_000, durationMs = 42_000,
            title = "Demo", coverPath = onlineCoverValue(image), updatedAt = 1)
        check(entry.mediaKey == "ONLINE:video.example:DEMO-001")
        val target = checkNotNull(onlineTarget(entry.mediaKey, entry.title, entry.coverPath))
        check(target.mediaKey == key && target.cover == image && target.title == "Demo")
        check(onlineCoverValue(image.copy(url = image.url + "?secret=value")) == null)
        check(onlineTarget("ONLINE:video.example:../bad", "Demo", null) == null)
        check(onlineTarget("LOCAL:Demo", "Demo", null) == null)
        check(runCatching { entry.copy(localUri = "file:///tmp/test") }.isFailure)
        check(runCatching { entry.copy(mediaKey = "LOCAL:bad") }.isFailure)
        check(entry.copy(mediaKey = "LOCAL:ok", localUri = "content://example/file").localUri != null)
    }

    fun templateAndVideoTagsKeepRequestsWithinConfiguredHosts() {
        for (bad in listOf("http://video.example/{code}", "https://{code}.example/watch",
            "https://127.0.0.1/{code}", "$template?secret=x", "$template/{code}", "https://x:y@video.example/{code}")) {
            check(OnlineSource.parse(bad, "") == null)
        }
        check(OnlineSource.parse(template, "localhost, other.example") == null)
        check(OnlineSource.parse("https://video.example/view?id={code}", "") != null)
        check(OnlineSource.parse("https://video.example/view?token=x&id={code}", "") == null)
        check(OnlineSource.parse("https://video.example/view?id={code}&token=x", "") == null)
        val source = checkNotNull(OnlineSource.parse(template, "cdn.example"))
        val base = "https://video.example/movie/1".toHttpUrl()
        val html = "<video src='http://cdn.example/bad.m3u8'></video><video>" +
            "<source src='//other.example/unknown.m3u8'><source src='file:///tmp/a.m3u8'>" +
            "<source src='//cdn.example/ok.m3u8?x=1&amp;y=2'></video>"
        check(source.findPlaylist(base, html) == "https://cdn.example/ok.m3u8?x=1&y=2")
        check(source.findPlaylist(base, "<video src='hls.m3u8'>") == "https://video.example/movie/hls.m3u8")
        check(source.findPlaylist(base, "<a href='ad.m3u8'>") == null)
    }

    fun resumeFetchesANewManifestForTheSameWork() = runBlocking {
        var count = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath == "/watch/DEMO-001")
            val body = "<video src='/video.m3u8?ticket=${++count}'></video>"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
            val source = checkNotNull(OnlineSource.parse(template, ""))
            check(source.resolve(network, key).endsWith("ticket=1"))
            check(source.resolve(network, key).endsWith("ticket=2"))
            check(runCatching { source.resolve(network, key.copy(host = "other.example")) }.exceptionOrNull() is IOException)
            val direct = checkNotNull(OnlineSource.parse("$template.m3u8", ""))
            check(direct.resolve(network, key) == "https://video.example/watch/DEMO-001.m3u8")
            check(count == 2)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
