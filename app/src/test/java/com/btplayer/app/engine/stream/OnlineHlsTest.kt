package com.btplayer.app.engine.stream

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class OnlineHlsTest {
    private val origin = "https://video.example/master.m3u8"
    private val hosts = setOf("video.example", "cdn.example")
    private val ts = ByteArray(188 * 3) { if (it % 188 == 0) 0x47 else 0 }
    private val media = "#EXTM3U\n#EXTINF:2.25,private title\nfirst.ts?token=secret\n" +
        "#EXT-X-DISCONTINUITY\n#EXTINF:4,\nsecond.ts\n#EXT-X-ENDLIST\n"

    private fun checkSession(block: suspend CoroutineScope.(OkHttpClient) -> Unit) = runBlocking {
        val client = OkHttpClient.Builder().followRedirects(false).build()
        try {
            block(client)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    private suspend fun open(base: OkHttpClient, respond: (Request) -> Response): OnlineHls {
        val client = base.newBuilder().addInterceptor {
            respond(it.request())
        }.build()
        val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
        return OnlineHls.open(network, "test", origin, hosts)
    }

    private fun Request.reply(bytes: ByteArray = byteArrayOf(), redirect: String? = null) =
        Response.Builder().protocol(Protocol.HTTP_1_1).code(if (redirect == null) 200 else 302)
            .request(this).message("fixture").body(bytes.toResponseBody())
            .apply { if (redirect != null) header("Location", redirect) }.build()

    fun rewritesRedirectedVodAndLoadsOnlyRequestedSegments() = checkSession { base ->
        val seen = mutableListOf<String>()
        val session = open(base) { request ->
            seen += request.url.toString()
            when (request.url.encodedPath) {
                "/master.m3u8" -> request.reply(("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n" +
                    "#EXT-X-STREAM-INF:RESOLUTION=640x360,BANDWIDTH=2\nhigh.m3u8\n").toByteArray())
                "/high.m3u8" -> request.reply(redirect = "https://cdn.example/movie/index.m3u8")
                "/movie/index.m3u8" -> request.reply(media.toByteArray())
                else -> request.reply(ts)
            }
        }
        val local = checkNotNull(session.read("index.m3u8")).decodeToString()
        check(local == "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n" +
            "#EXTINF:2.25,\n0.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4,\n1.ts\n#EXT-X-ENDLIST\n")
        for (bad in listOf("-1.ts", "00.ts", "2.ts", "1.ts?x", "../1.ts", origin)) check(session.read(bad) == null)
        check(seen.size == 3)
        check(ts.contentEquals(session.read("1.ts")))
        check(ts.contentEquals(session.read("0.ts")))
        check(seen.takeLast(2) == listOf("https://cdn.example/movie/second.ts",
            "https://cdn.example/movie/first.ts?token=secret"))
        session.close()
        check(session.read("0.ts") == null && session.read("index.m3u8") == null && seen.size == 5)
    }

    fun rejectsUnsafeOrUnsupportedPlaylists() = checkSession { base ->
        for (bad in listOf(
            "http://cdn.example", "https://unknown.example", "//127.0.0.1", "file:///private",
            "https://user@video.example", "https://[::1]", "file name", "data:text/plain,hello",
        )) {
            val bytes = media.replace("second.ts", bad).toByteArray()
            check(runCatching { open(base) { it.reply(bytes) } }.exceptionOrNull() is IOException)
        }
        for (tag in listOf("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"", "#EXT-X-BYTERANGE:123",
            "#EXT-X-MAP:URI=\"init\"", "#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio\"", "")) {
            val bytes = (if (tag.isEmpty()) media.substringBefore("#EXT-X-ENDLIST")
                else media.replace("#EXTM3U", "#EXTM3U\n$tag")).toByteArray()
            check(runCatching { open(base) { it.reply(bytes) } }.exceptionOrNull() is IOException)
        }
        check(runCatching { open(base) { it.reply(redirect = "https://other.example/stream") } }.exceptionOrNull() is IOException)
        val longPath = "https://cdn.example/" + "a".repeat(6_000) + "/list.m3u8"
        val many = ("#EXTM3U\n" + "#EXTINF:2,\ns.ts\n".repeat(1_000) + "#EXT-X-ENDLIST\n").toByteArray()
        val failure = runCatching {
            open(base) { if (it.url.toString() == origin) it.reply(redirect = longPath) else it.reply(many) }
        }.exceptionOrNull()
        check(failure is IOException)
    }

    fun rejectsNonTransportStreamAndTruncation() = checkSession { base ->
        for (bad in listOf(media.toByteArray(), ts.copyOf(189), ByteArray(188), ByteArray(188 * 44_621) { if (it % 188 == 0) 0x47 else 0 })) {
            open(base) { it.reply(if (it.url.toString() == origin) media.toByteArray() else bad) }.use {
                check(runCatching { it.read("1.ts") }.exceptionOrNull() is IOException)
            }
        }
    }

    fun revocationCancelsPendingSegment() = checkSession { base ->
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val client = base.newBuilder().addInterceptor {
            if (it.request().url.toString() == origin) return@addInterceptor it.request().reply(media.toByteArray())
            started.countDown()
            repeat(300) { _ ->
                if (it.call().isCanceled()) {
                    cancelled.countDown()
                    throw IOException("cancelled")
                }
                Thread.sleep(10)
            }
            it.request().reply(ts)
        }.build()
        val session = OnlineHls.open(NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client),
            "test", origin, hosts)
        val pending = async(Dispatchers.IO) { session.read("0.ts") }
        check(started.await(3, TimeUnit.SECONDS))
        session.close()
        withTimeout(3_000) { pending.join() }
        check(pending.isCancelled && cancelled.await(3, TimeUnit.SECONDS))
    }
}
