package com.btplayer.app.engine.source

import com.btplayer.app.core.network.FixtureExchange
import com.btplayer.app.core.network.withSourceHttpFixture
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.domain.SubtitleQuery
import com.btplayer.app.domain.XUNLEI
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import java.io.File
import java.net.UnknownHostException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener

class SubtitleCancellationTest {
    private val filePath = "/AA/AA/" + "A".repeat(40) + ".srt"
    private val url = "https://subtitle.v.geilijiasu.com$filePath"

    private fun test(
        respond: (FixtureExchange) -> Unit,
        events: EventListener = EventListener.NONE,
        block: suspend CoroutineScope.(SubtitleService, File) -> Unit,
    ) = runBlocking {
        val root = Files.createTempDirectory("subtitle-cancel").toFile()
        try {
            withSourceHttpFixture(respond, configureClient = { port ->
                eventListener(events)
                // Keep production URL checks and a real OkHttp call. Only redirect its transport.
                addInterceptor { chain ->
                    val request = chain.request()
                    when (request.url.host) {
                        "api-shoulei-ssl.xunlei.com", "subtitle.v.geilijiasu.com" -> Unit
                        else -> throw UnknownHostException("Unexpected subtitle host")
                    }
                    val local = request.url.newBuilder().scheme("http").host("fixture.example").port(port).build()
                    val response = chain.proceed(request.newBuilder().url(local).build())
                    response.newBuilder().request(request).build()
                }
            }) { network, _, _, _ ->
                val mirrors = SourceMirrors(network, object : MirrorStore {
                    override val states = flowOf(emptyMap<String, MirrorState>())
                    override suspend fun save(key: String, value: MirrorState) = error("Unexpected mirror write")
                })
                val api = SubtitleService(network, flowOf(emptyList()), mirrors, SubtitleCharsetHelper(), Mutex()) { root }
                withTimeout(5_000) { block(api, root) }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    fun cancelledSearchClosesCallsAndSkipsFallback() {
        val queries = mutableListOf<String>()
        val started = Channel<Unit>(Channel.UNLIMITED)
        val closed = Channel<Unit>(Channel.UNLIMITED)
        test({ exchange ->
            check(exchange.requestURI.path == "/oracle/subtitle")
            queries.add(exchange.requestURI.query)
            if (queries.size <= 2) {
                started.trySend(Unit)
                exchange.awaitDisconnect()
                closed.trySend(Unit)
            } else {
                exchange.send(200, """{"code":0,"data":[{"url":"$url","name":"Demo"}]}""".encodeToByteArray())
            }
        }) { api, _ ->
            // This provider has two permits. Losing one on each cancellation would stall the retry.
            repeat(2) {
                val search = launch { api.search(SubtitleQuery("ABC-123")) }
                started.receive()
                search.cancelAndJoin()
                check(search.isCancelled)
                closed.receive()
            }
            val result = api.search(SubtitleQuery("Demo")) as SourceResult.Success
            check(result.value.single().candidateId == url)
        }
        check(queries == listOf("name=ABC-123", "name=ABC-123", "name=Demo"))
    }

    fun cancelledDownloadClosesStreamAndAllowsCleanRetry() {
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val events = object : EventListener() {
            override fun responseBodyStart(call: Call) { started.complete(Unit) }
        }
        val bytes = "1\n00:00:01,000 --> 00:00:02,000\n片尾\n".encodeToByteArray()
        var downloads = 0
        test({ exchange ->
            check(exchange.requestURI.path == filePath)
            if (++downloads == 1) {
                exchange.send(200, bytes.copyOf(8), contentLength = bytes.size)
                exchange.awaitDisconnect()
                closed.complete(Unit)
            } else {
                exchange.send(200, bytes)
            }
        }, events) { api, root ->
            val sample = SubtitleCandidate(XUNLEI, url, "Demo", "zh", "srt")
            val key = "LOCAL:sample"
            val download = launch { api.fetch(sample, key) }
            started.await()
            download.cancelAndJoin()
            check(download.isCancelled)
            closed.await()
            check(api.downloaded(key).isEmpty() && root.walkTopDown().none { it.isFile })

            val saved = (api.fetch(sample, key) as SourceResult.Success).value
            check(saved.readBytes().contentEquals(bytes))
            check(api.downloaded(key).single().file == saved)
            check((api.fetch(sample, key) as SourceResult.Success).value == saved)
        }
        check(downloads == 2)
    }
}
