package com.btplayer.app.engine.source

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.domain.*
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import com.btplayer.app.ui.player.subtitleKeyword
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

class SubtitleServiceTest {
    private val cue = "1\n00:00:01,000 --> 00:00:02,000\n片尾\n"
    private val query = SubtitleQuery("标题 & one / two")
    private val sample = SubtitleCandidate(WEBSITE, "id_1", "../不可作为路径", "zh", "srt")
    private val key = "LOCAL:sample"
    private val ruleText = """
        {
          "schema":1, "sourceId":"demo/sub", "revision":"1", "name":"Example",
          "origin":{"repo":"https://example.org/","commit":"0000000000000000000000000000000000000000","license":"test"},
          "kinds":["subtitle"], "domains":{"candidates":["https://example.org/"]}, "access":{"html":["OKHTTP"]},
          "endpoints":{"search":{"path":"/s?q={query}","list":"rows"}},
          "lists":{"rows":{"item":"a","fields":{"title":"b","downloadUrl":{"sel":"a","attr":"href"}}}}
        }
    """

    private class Fixture {
        val btSubtitleWrites = Mutex()
        var onLookup: (File) -> Unit = {}
        val requests = mutableListOf<Request>()
        var respond: (Request, Response.Builder) -> Response = { _, response -> response.code(404).build() }
    }

    private fun test(
        apiKey: String = "", rules: List<RuleV1> = emptyList(),
        block: suspend Fixture.(SubtitleService) -> Unit,
    ) = runBlocking {
        val root = Files.createTempDirectory("online-subs").toFile()
        val fixture = Fixture()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            fixture.requests.add(request)
            fixture.respond(request, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("test").body("".toResponseBody()))
        }.build()
        val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
        try {
            fixture.block(SubtitleService(
                network, flowOf(apiKey), flowOf(rules), null, SubtitleCharsetHelper(), fixture.btSubtitleWrites,
            ) {
                File(root, sha256Hex(it.encoded.encodeToByteArray())).also(fixture.onLookup)
            })
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
            root.deleteRecursively()
        }
    }

    fun websiteSearchAndOfflineReplayPreserveOriginalEncoding() = test { api ->
        val gbk = cue.toByteArray(charset("GBK"))
        respond = { request, response ->
            val body = when (request.url.encodedPath) {
                "/strapi/api/search/subtitles" -> """{"data":[{"id":"id_1","release":"../不可作为路径","language":{"code":"zh"},"format":"srt"}]}""".toResponseBody()
                "/strapi/api/search/download/id_1" -> """{"download_url":"/uploads/demo.srt"}""".toResponseBody()
                else -> gbk.toResponseBody()
            }
            response.body(body).build()
        }
        val results = (api.search(query) as SourceResult.Success).value
        check(requests.single().url.queryParameter("title") == query.keyword)
        check(requests.single().header("Connection") == "close")
        check(results.single() == sample)
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        check(file.parentFile.name == "online" && file.readBytes().contentEquals(gbk))
        check(api.downloaded(key).single() == file && api.downloaded("LOCAL:other").isEmpty())
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        check(requests.size == 3 && requests.none { it.header("Api-Key") != null })
        check(requests.last().header("Connection") == "close")
    }

    fun openSubtitlesUsesFileIdAndIsolatesCredentials() = test("test-key") { api ->
        respond = { request, response ->
            val content = when (request.url.encodedPath) {
                "/api/v1/subtitles" -> """{"data":[{"attributes":{"language":"zh","files":[{"file_id":23,"file_name":"sub"}]}}]}"""
                "/api/v1/download" -> """{"link":"https://files.example/temporary"}"""
                else -> cue
            }
            response.body(content.toResponseBody()).build()
        }
        check(OPEN_SUBTITLES in api.providers.first())
        val result = api.search(query.copy(sourceId = OPEN_SUBTITLES)) as SourceResult.Success
        check(api.fetch(result.value.single(), key) is SourceResult.Success)
        check(requests.size == 3)
        check(requests.take(2).all { it.header("Api-Key") == "test-key" && it.url.host == "api.opensubtitles.com" })
        check(requests[1].method == "POST" && Buffer().also { requests[1].body!!.writeTo(it) }.readUtf8().contains("\"file_id\":23"))
        check(requests.last().header("Api-Key") == null && requests.last().url.host == "files.example")
    }

    fun rejectsKeyRedirectAndUntrustedDownloadLinks() = test("test-key") { api ->
        respond = { _, response -> response.code(302).header("Location", "https://other.example/").build() }
        check(api.search(query.copy(sourceId = OPEN_SUBTITLES)) is SourceResult.Failure)
        check(requests.size == 1)
        respond = { _, response -> response.body("""{"link":"https://127.0.0.1/s.srt"}""".toResponseBody()).build() }
        check(api.fetch(sample.copy(sourceId = OPEN_SUBTITLES, candidateId = "4"), key) is SourceResult.Failure)
        respond = { _, response -> response.body("""{"download_url":"/uploads/../other"}""".toResponseBody()).build() }
        check(api.fetch(sample, key) is SourceResult.Failure && requests.size == 3)
        check(api.downloaded(key).isEmpty())
    }

    fun rejectsHtmlUnsupportedArchivesAndUnsafeZipWithoutSaving() = test { api ->
        fun zip(name: String): ByteArray {
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { stream ->
                stream.putNextEntry(ZipEntry(name))
                stream.write(cue.encodeToByteArray())
                stream.closeEntry()
            }
            return output.toByteArray()
        }
        var content = byteArrayOf()
        respond = { request, response ->
            response.body(if (request.url.encodedPath.startsWith("/strapi/uploads/")) content.toResponseBody()
                else """{"download_url":"/uploads/demo.srt"}""".toResponseBody()).build()
        }
        for (bytes in listOf("<html>blocked</html>".encodeToByteArray(), "Rar!".encodeToByteArray(),
            byteArrayOf(55, 122, -68, -81), zip("../evil.srt"), ByteArray(4 * 1024 * 1024 + 1))) {
            content = bytes
            check(api.fetch(sample, key) is SourceResult.Failure)
        }
        check(api.downloaded(key).isEmpty())
        content = zip("folder/ok.srt")
        check((api.fetch(sample, key) as SourceResult.Success).value.extension == "zip")
    }

    fun subtitleRulesLimitDownloadsToTheSourceAndRespectDisablement() {
        val rule = RuleCodec.decode(ruleText.encodeToByteArray())
        check(rule.capabilities().subtitleSearch && !rule.capabilities().search)
        check(runCatching { RuleCodec.decode(ruleText.replace("downloadUrl", "other").encodeToByteArray()) }.isFailure)
        test(rules = listOf(rule)) { api ->
            respond = { request, response ->
                val text = if (request.url.encodedPath == "/s")
                    """<a href="https://elsewhere.example/sub.srt"><b>1</b></a><a href="/ok.srt"><b>2</b></a>"""
                else cue
                response.body(text.toResponseBody()).build()
            }
            val result = api.search(query.copy(sourceId = rule.sourceId)) as SourceResult.Success
            val candidate = result.value.single()
            check(candidate.title == "2" && api.fetch(candidate, key) is SourceResult.Success)
            check(requests.size == 2 && requests.last().url.encodedPath == "/ok.srt")
        }
        test { api ->
            check(api.search(query.copy(sourceId = rule.sourceId)) is SourceResult.Failure)
            check(requests.isEmpty())
        }
    }

    fun missingKeyAndRateLimitDoNotTriggerAdditionalRequests() = test { api ->
        check(OPEN_SUBTITLES !in api.providers.first())
        check(api.search(query.copy(sourceId = OPEN_SUBTITLES)) is SourceResult.Failure)
        check(api.search(query.copy(keyword = "  ")) is SourceResult.Failure)
        check(requests.isEmpty())
        respond = { _, response -> response.code(429).header("Retry-After", "60").build() }
        repeat(2) { check((api.search(query) as SourceResult.Failure).error is SourceError.RateLimited) }
        check(requests.size == 1)
    }

    fun forgetDuringSubtitleCommitDoesNotRecreateTaskFiles() = test { api ->
        respond = { request, response ->
            val body = if (request.url.encodedPath.endsWith(".srt")) cue else """{"download_url":"/uploads/test.srt"}"""
            response.body(body.toResponseBody()).build()
        }
        val sibling = (api.fetch(sample, "BT:sibling:0") as SourceResult.Success).value
        val local = (api.fetch(sample, key) as SourceResult.Success).value
        var lookups = 0
        lateinit var target: File
        coroutineScope {
            onLookup = { directory ->
                if (++lookups == 2) {
                    target = directory
                    check(target.mkdirs())
                    // Start forgetting immediately after the final lookup, before the write.
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        btSubtitleWrites.withLock { check(target.deleteRecursively()) }
                    }
                }
            }
            check(api.fetch(sample, "BT:forgotten:1") is SourceResult.Success)
        }
        check(lookups == 2 && !target.exists()) { "Subtitle save recreated a forgotten task" }
        check(sibling.readText() == cue && local.readText() == cue)
    }

    fun forgetDuringTransferRejectsLateSubtitleWithoutBlockingCleanup() = test { api ->
        var forgotten = false
        lateinit var target: File
        onLookup = { directory ->
            if (forgotten) throw IOException("Task unavailable")
            target = directory
        }
        respond = { request, response ->
            val body = if (request.url.encodedPath.endsWith(".srt")) {
                check(btSubtitleWrites.tryLock()) { "Network transfer blocked task cleanup" }
                try { forgotten = true } finally { btSubtitleWrites.unlock() }
                cue
            } else """{"download_url":"/uploads/test.srt"}"""
            response.body(body.toResponseBody()).build()
        }
        check(api.fetch(sample, "BT:removed:0") is SourceResult.Failure)
        check(forgotten && !target.exists() && requests.size == 2)
    }

    fun subtitleKeywordKeepsMovieNamesAndDropsPrivatePaths() {
        check(subtitleKeyword("/home/private/Metropolis.1927.1080p.BluRay.mkv") == "Metropolis 1927")
        check(subtitleKeyword("ABC-123 720p sample.mp4") == "ABC-123")
        check(subtitleKeyword("content://private/secret.mkv").isEmpty())
        check(!query.toString().contains(query.keyword))
    }

    fun wholeSecondSrtCuesArePlayableWithoutChangingOtherText() {
        val helper = SubtitleCharsetHelper()
        val prelude = "0\r\n00:00:00 --> 00:00:10\r\n\r\n\r\n"
        check(helper.playbackSrt(prelude + cue) == cue)
        val seconds = "1\n00:00:01 --> 00:00:02\n片尾\n"
        check(helper.playbackSrt(seconds) == cue)
        check(helper.playbackSrt(cue) == cue)
    }
}
