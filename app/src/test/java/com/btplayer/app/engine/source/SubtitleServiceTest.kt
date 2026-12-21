package com.btplayer.app.engine.source

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.domain.*
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import com.btplayer.app.ui.player.subtitleKeyword
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
            fixture.block(SubtitleService(network, flowOf(apiKey), flowOf(rules), null, SubtitleCharsetHelper()) {
                File(root, sha256Hex(it.encoded.encodeToByteArray()))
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
                "/strapi/api/search/subtitles" -> """{"data":[null,{"id":"id_1","release":"../不可作为路径","language":{"code":"zh"},"format":"srt"}]}""".toResponseBody()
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

    fun subtitleRuleDistinguishesBadLinksFromNoMatches() {
        val rule = RuleCodec.decode(ruleText.encodeToByteArray())
        test(rules = listOf(rule)) { api ->
            val search = query.copy(sourceId = rule.sourceId)
            for (page in listOf(
                """<a href="#details"><b>详情</b></a>""",
                """<a href="/file.srt"></a><a><b>缺少下载地址</b></a>""",
                """<a href="https://other.example/file.srt"><b>其他来源</b></a>""",
            )) {
                respond = { _, response -> response.body(page.toResponseBody()).build() }
                val result = api.search(search)
                check(result is SourceResult.Failure && result.error is SourceError.RuleBroken)
            }
            respond = { _, response -> response.body("<p>无匹配</p>".toResponseBody()).build() }
            check((api.search(search) as SourceResult.Success).value.isEmpty())
            check(requests.size == 4 && requests.all { it.url.encodedPath == "/s" })
        }
    }

    fun subtitleRuleKeepsOnlyUsableFilesAndPreservesQueryParameters() {
        val jsonRule = ruleText.substringBefore("\"endpoints\"") + """
            "endpoints":{"search":{"path":"/s?q={query}","format":"json","list":"rows"}},
            "lists":{"rows":{"item":{"json":"$.items[*]"},"fields":{
                "title":{"json":"$.title"},"downloadUrl":{"json":"$.url"},"language":{"json":"$.lang"},
                "format":{"json":"$.format"},"downloads":{"json":"$.count"}
            }}}
        }
        """
        val rule = RuleCodec.decode(jsonRule.encodeToByteArray())
        test(rules = listOf(rule)) { api ->
            val search = query.copy(sourceId = rule.sourceId)
            val bad = """{"title":false,"url":"/bad.srt"},{"title":"错误链接","url":true},{"title":"空","url":null}"""
            var rows = bad
            respond = { request, response ->
                val body = if (request.url.encodedPath == "/s") """{"items":[$rows]}""" else cue
                response.body(body.toResponseBody()).build()
            }
            val invalid = api.search(search)
            check(invalid is SourceResult.Failure && invalid.error is SourceError.RuleBroken)
            rows = """
                {"title":"第一集","url":"/file?part=1#top","lang":"zh","format":"srt","count":12},
                $bad,
                {"title":"重复","url":"/file?part=1#bottom"},
                {"title":"第二集","url":"file?part=2&name=A%23B","lang":false,"format":true,"count":"8"}
            """
            val files = (api.search(search) as SourceResult.Success).value
            check(files == listOf(
                SubtitleCandidate(rule.sourceId, "https://example.org/file?part=1", "第一集", "zh", "srt", 12),
                SubtitleCandidate(rule.sourceId, "https://example.org/file?part=2&name=A%23B", "第二集", downloadCount = 8),
            ))
            check((api.search(search.copy(languageCodes = setOf("ja"))) as SourceResult.Success).value.isEmpty())
            check(api.fetch(files.last(), key) is SourceResult.Success)
            check(requests.size == 4 && requests.last().url.toString() == files.last().candidateId)
        }
    }

    fun websiteDistinguishesUnusableRowsFromAnEmptyPage() = test { api ->
        for (rows in listOf("null,42", """{},{"id":"bad/id","release":"无效编号"}""",
            """{"id":true,"release":"错误"},{"id":"missing","release":false}""")) {
            respond = { _, response -> response.body("""{"data":[$rows]}""".toResponseBody()).build() }
            val result = api.search(query)
            check(result is SourceResult.Failure && result.error is SourceError.Blocked) { "Bad page: $rows" }
        }
        respond = { _, response -> response.body("""{"data":[]}""".toResponseBody()).build() }
        check((api.search(query) as SourceResult.Success).value.isEmpty())
        check(requests.size == 4 && requests.all { it.url.encodedPath == "/strapi/api/search/subtitles" })
    }

    fun websiteSkipsBooleanIdsAndFallsBackToFilmTitle() = test { api ->
        val page = """
            {"data":[null,
              {"id":17,"release":"英文版本","language":{"code":"en"},"downloads":"12"},
              {"id":false,"release":"错误版本"},
              {"id":"S_02","release":false,"film_title":"有效字幕","language":{"code":"zh"},"format":"srt","downloads":8},
              {"id":"0003","release":"1917","language":{"code":false},"format":true,"downloads":false}]}
        """.trimIndent()
        respond = { request, response ->
            val body = when (request.url.encodedPath) {
                "/strapi/api/search/subtitles" -> page
                "/strapi/api/search/download/S_02" -> """{"download_url":"/uploads/demo.srt"}"""
                "/strapi/uploads/demo.srt" -> cue
                else -> error("Unexpected request")
            }
            response.body(body.toResponseBody()).build()
        }
        val results = (api.search(query) as SourceResult.Success).value
        check(results == listOf(
            SubtitleCandidate(WEBSITE, "17", "英文版本", "en", downloadCount = 12),
            SubtitleCandidate(WEBSITE, "S_02", "有效字幕", "zh", "srt", 8),
            SubtitleCandidate(WEBSITE, "0003", "1917"),
        ))
        check((api.search(query.copy(languageCodes = setOf("ja"))) as SourceResult.Success).value.isEmpty())
        val chinese = (api.search(query.copy(languageCodes = setOf("zh"))) as SourceResult.Success).value.single()
        check((api.fetch(chinese, key) as SourceResult.Success).value.readText() == cue)
        check(requests.size == 5 && requests.none { it.header("Api-Key") != null })
    }

    fun openSubtitlesIgnoresNonTextNamesWithoutDroppingValidFiles() = test("test-key") { api ->
        val page = """
            {"data":[{"attributes":{"release":"回退标题","download_count":9,"files":[
              {"file_id":true,"file_name":"错误"},{"file_id":23,"file_name":false},{"file_id":"24","file_name":"另一版"}]}}]}
        """.trimIndent()
        respond = { _, response -> response.body(page.toResponseBody()).build() }
        val results = (api.search(query.copy(sourceId = OPEN_SUBTITLES)) as SourceResult.Success).value
        check(results.map { it.title } == listOf("回退标题", "另一版"))
        check(results.map { it.candidateId } == listOf("23", "24") && results.all { it.downloadCount == 9L })
    }

    fun openSubtitlesKeepsUsableMatchesAroundBrokenFileLists() = test("test-key") { api ->
        val page = """
            {"data":[
              {"attributes":{"language":"en","files":[{"file_id":11,"file_name":"English"}]}},
              {"attributes":{"files":null}},
              {"attributes":{"release":"Missing files"}},
              {"attributes":{"files":{}}},
              {"attributes":{"language":"zh","release":"中文","files":[null,
                {"file_id":0},{"file_id":23},{"file_id":24,"file_name":"另一版"}]}}
            ]}
        """.trimIndent()
        respond = { request, response ->
            val content = when (request.url.encodedPath) {
                "/api/v1/subtitles" -> page
                "/api/v1/download" -> """{"link":"https://files.example/sub.srt"}"""
                else -> cue
            }
            response.body(content.toResponseBody()).build()
        }
        val search = query.copy(sourceId = OPEN_SUBTITLES)
        val all = (api.search(search) as SourceResult.Success).value
        check(all.map { it.candidateId } == listOf("11", "23", "24"))
        val filtered = (api.search(search.copy(languageCodes = setOf("zh"))) as SourceResult.Success).value
        check(filtered.map { it.title } == listOf("中文", "另一版"))
        check(requests.size == 2 && requests.all { it.method == "GET" })
        val file = (api.fetch(filtered.last(), key) as SourceResult.Success).value
        check(file.readText() == cue && requests.size == 4)
        check(Buffer().also { requests[2].body!!.writeTo(it) }.readUtf8().contains("\"file_id\":24"))
        check(requests.last().header("Api-Key") == null)
    }

    fun openSubtitlesDistinguishesEmptyResultsFromMalformedResponses() = test("test-key") { api ->
        val search = query.copy(sourceId = OPEN_SUBTITLES)
        for (page in listOf("""{"data":[]}""", """{"data":[{"attributes":{"files":[]}}]}""")) {
            respond = { _, response -> response.body(page.toResponseBody()).build() }
            check((api.search(search) as SourceResult.Success).value.isEmpty())
        }
        for (page in listOf("""{"data":{}}""", """{"data":[{"attributes":{"files":null}}]}""")) {
            respond = { _, response -> response.body(page.toResponseBody()).build() }
            check(api.search(search) is SourceResult.Failure)
        }
        check(requests.size == 4 && requests.all { it.method == "GET" })
    }

    fun openSubtitlesRejectsPagesWithOnlyUnusableEntries() = test("test-key") { api ->
        val search = query.copy(sourceId = OPEN_SUBTITLES)
        val badRows = listOf(
            """null,42""",
            """{},{"attributes":null}""",
            """{"attributes":{"files":[null,{"file_id":0},{"file_id":"bad","file_name":"错误"}]}}""",
            """{"attributes":{"files":[]}},{"attributes":{"files":[{"file_id":12}]}}""",
        )
        for (rows in badRows) {
            respond = { _, response -> response.body("""{"data":[$rows]}""".toResponseBody()).build() }
            val result = api.search(search)
            check(result is SourceResult.Failure && result.error is SourceError.Blocked) { "Invalid page: $rows" }
        }
        val valid = """{"attributes":{"language":"en","files":[{"file_id":31,"file_name":"OK"}]}}"""
        val mixed = """{"data":[${badRows.joinToString(",")},$valid]}"""
        respond = { _, response -> response.body(mixed.toResponseBody()).build() }
        check((api.search(search) as SourceResult.Success).value.single().candidateId == "31")
        check((api.search(search.copy(languageCodes = setOf("zh"))) as SourceResult.Success).value.isEmpty())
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
