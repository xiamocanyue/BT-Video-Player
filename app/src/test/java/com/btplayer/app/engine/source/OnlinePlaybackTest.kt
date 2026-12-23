package com.btplayer.app.engine.source

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.data.db.PlaybackHistoryEntity
import com.btplayer.app.engine.player.OnlineVideoPicker
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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

    private val unexpectedChoice: suspend (List<String>) -> Int = { error("unexpected picker") }

    fun templateAndVideoTagsKeepRequestsWithinConfiguredHosts() = runBlocking {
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
        check(source.findPlaylist(base, html, unexpectedChoice) == "https://cdn.example/ok.m3u8?x=1&y=2")
        check(source.findPlaylist(base, "<video src='hls.m3u8'>", unexpectedChoice) == "https://video.example/movie/hls.m3u8")
        check(source.findPlaylist(base, "<a href='ad.m3u8'>", unexpectedChoice) == null)
    }

    fun onlyDistinctVideosRequireAChoice() = runBlocking {
        val source = checkNotNull(OnlineSource.parse(template, "cdn.example"))
        val base = "https://video.example/watch/DEMO-001".toHttpUrl()
        val one = """<video title="预告">
            <source src="https://blocked.example/1.m3u8">
            <source src="/1.m3u8?token=secret">
            <source src="/2.m3u8">
            </video>
            <video src="/1.m3u8?token=secret#preview"></video>
            <video src="http://video.example/3.m3u8"></video>"""
        check(source.findPlaylist(base, one, unexpectedChoice) == "https://video.example/1.m3u8?token=secret")
        val many = one + """<video aria-label="正片" src="https://cdn.example/movie.m3u8"></video>
            <video title="https://cdn.example/4.m3u8?key=secret" src="/4.m3u8"></video>"""
        var prompts = 0
        val chosen = source.findPlaylist(base, many) { labels ->
            prompts++
            check(labels == listOf("1 · 预告", "2 · 正片", "视频 3"))
            1
        }
        check(chosen == "https://cdn.example/movie.m3u8" && prompts == 1)
        check(source.findPlaylist(base, many) { 3 } == null)
    }

    fun cancelledVideoChoicesCannotStartTheNextPlayback() = runBlocking {
        val picker = OnlineVideoPicker()
        val labels = listOf("A", "B")
        val old = async(start = CoroutineStart.UNDISPATCHED) { picker.select(labels, 1234L) }
        val first = checkNotNull(picker.pending.value)
        old.cancelAndJoin()
        check(picker.pending.value == null)
        for (resume in listOf(true, false)) {
            val result = async(start = CoroutineStart.UNDISPATCHED) { picker.select(labels, 1234L) }
            val next = checkNotNull(picker.pending.value)
            check(!first.choose(0, resume))
            check(!next.choose(-1, resume) && !next.choose(2, resume))
            check(next.choose(1, resume))
            check(!next.choose(0, resume))
            val choice = result.await()
            check(choice.index == 1 && choice.positionMs == if (resume) 1234L else 0L)
            check(picker.pending.value == null)
        }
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
            check(source.resolve(network, key, unexpectedChoice).endsWith("ticket=1"))
            check(source.resolve(network, key, unexpectedChoice).endsWith("ticket=2"))
            check(runCatching { source.resolve(network, key.copy(host = "other.example"), unexpectedChoice) }.exceptionOrNull() is IOException)
            val direct = checkNotNull(OnlineSource.parse("$template.m3u8", ""))
            check(direct.resolve(network, key, unexpectedChoice) == "https://video.example/watch/DEMO-001.m3u8")
            check(count == 2)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
