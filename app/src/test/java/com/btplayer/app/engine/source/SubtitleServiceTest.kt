package com.btplayer.app.engine.source

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.domain.*
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import com.btplayer.app.ui.player.subtitleKeyword
import com.btplayer.app.ui.player.subtitleRetryKeywords
import com.btplayer.app.ui.player.torrentSubtitleKeyword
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

    private fun Fixture.serveSrt(payload: () -> ByteArray) {
        respond = { request, response ->
            val body = if (request.url.encodedPath == "/strapi/api/search/download/id_1") {
                """{"download_url":"/uploads/demo.srt"}""".toResponseBody()
            } else payload().toResponseBody()
            response.body(body).build()
        }
    }

    fun westernDownloadPreservesBytesForOfflineReplay() = test { api ->
        val text = cue.replace("片尾", "“Café” — déjà vu!")
        val bytes = text.toByteArray(charset("windows-1252"))
        serveSrt { bytes }
        val candidate = sample.copy(languageCode = "fr")
        val file = (api.fetch(candidate, key) as SourceResult.Success).value
        check(file.readBytes().contentEquals(bytes))
        check(SubtitleCharsetHelper().decode(file.readBytes()) == text)
        respond = { _, _ -> error("Offline replay should not use the network") }
        check((api.fetch(candidate, key) as SourceResult.Success).value == file)
    }

    fun truncatedChineseDownloadIsNotCachedAsWesternText() = test { api ->
        val complete = cue.replace("片尾", "Hello你好").trimEnd().toByteArray(charset("GBK"))
        var payload = complete.copyOf(complete.size - 1)
        serveSrt { payload }
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(api.downloaded(key).isEmpty())
        payload = complete
        val retry = (api.fetch(sample, key) as SourceResult.Success).value
        check(retry.readBytes().contentEquals(complete))
    }

    private class Fixture {
        val btSubtitleWrites = Mutex()
        var onLookup: (File) -> Unit = {}
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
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

    fun downloadedMinuteSrtReplaysFromOriginalBytes() = test { api ->
        val bytes = "00:01,500 --> 00:03,000\n片尾\n".toByteArray(charset("GBK"))
        respond = { request, response ->
            response.body(if (request.url.encodedPath.startsWith("/strapi/uploads/")) bytes.toResponseBody()
                else """{"download_url":"/uploads/minutes.srt"}""".toResponseBody()).build()
        }
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success && result.value.extension == "srt")
        val saved = api.fetch(sample, key)
        check(saved is SourceResult.Success && saved.value == result.value && requests.size == 2)
        val helper = SubtitleCharsetHelper()
        val original = saved.value.readBytes()
        check(bytes.contentEquals(original))
        val copy = helper.convert(original.inputStream(), saved.value.name, saved.value.parentFile!!, charset("GBK"))
        check(copy.readText() == "1\n00:00:01,500 --> 00:00:03,000\n片尾\n")
        check(saved.value.readBytes().contentEquals(bytes))
    }

    fun onlineSrtWithWholeStartAndFractionalEndKeepsOriginalBytes() = test { api ->
        val bytes = "00:00:01 --> 00:00:02,5\n片尾\n".toByteArray(charset("GBK"))
        respond = { request, response ->
            response.body(if (request.url.encodedPath.startsWith("/strapi/uploads/")) bytes.toResponseBody()
                else """{"download_url":"/uploads/mixed.srt"}""".toResponseBody()).build()
        }
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success) { "Expected a playable SRT, got $result" }
        check(result.value.extension == "srt" && result.value.readBytes().contentEquals(bytes))
    }

    fun allEnabledSubtitleSourcesKeepTheirOwnResultsAndFailures() {
        val rule = RuleCodec.decode(ruleText.encodeToByteArray())
        test(apiKey = "test-key", rules = listOf(rule)) { api ->
            respond = { request, response ->
                when (request.url.host) {
                    "subtitles.website" -> response.body(
                        """{"data":[{"id":"23","release":"A","language":{"code":"zh-CN"}}]}""".toResponseBody(),
                    ).build()
                    "api.opensubtitles.com" -> response.body(
                        """{"data":[{"attributes":{"language":"zh-TW","files":[{"file_id":23,"file_name":"B"}]}}]}""".toResponseBody(),
                    ).build()
                    else -> response.code(429).build()
                }
            }
            val report = api.searchAllSubtitles("  Demo  ", api.providers.first())
            check(report.keyword == "Demo" && requests.size == 3)
            check(report.candidates.map { it.sourceId } == listOf(WEBSITE, OPEN_SUBTITLES))
            check(report.candidates.map { it.candidateId } == listOf("23", "23"))
            check(report.failures.keys.single() == rule.sourceId)
            check(requests.single { it.header("Api-Key") != null }.url.host == "api.opensubtitles.com")
        }
    }

    fun subtitleSearchWithoutKeyDoesNotRequestOpenSubtitles() = test { api ->
        respond = { _, response -> response.code(429).build() }
        val report = api.searchAllSubtitles("Demo", api.providers.first())
        check(requests.single().url.host == "subtitles.website")
        check(report.candidates.isEmpty() && report.failures[WEBSITE] is SourceError.RateLimited)
        check(OPEN_SUBTITLES !in report.sources)
        check(runCatching { api.searchAllSubtitles("  ", api.providers.first()) }.isFailure)
        check(requests.size == 1)
    }

    fun subtitleEmptyResultsOfferManualAlternatives() {
        check("ABC123" in subtitleRetryKeywords("ABC-123"))
        check("ABC-123" in subtitleRetryKeywords("abc123"))
        check(subtitleRetryKeywords("[Group] Sample Show S01E02 1080p").take(2) == listOf("Sample Show S01E02", "Sample Show"))
        check(subtitleRetryKeywords("Sample Show 02") == listOf("Sample Show"))
        check(subtitleRetryKeywords("普通片名").isEmpty())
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
        val folder = requireNotNull(file.parentFile)
        check(folder.name == "online" && file.readBytes().contentEquals(gbk))
        val saved = api.downloaded(key).single()
        check(saved.file == file && saved.sizeBytes == gbk.size.toLong() && saved.modifiedMs == file.lastModified())
        check(saved.displayName == file.name.substringAfter('-') && api.downloaded("LOCAL:other").isEmpty())
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        check(requests.size == 3 && requests.none { it.header("Api-Key") != null })
        check(requests.last().header("Connection") == "close")

        val other = "BT:another:0"
        val sibling = (api.fetch(sample, other) as SourceResult.Success).value
        val temp = File(folder, ".subtitle-upload.part").apply { writeText("unrelated") }
        val unmanaged = File(folder, "manual.srt").apply { writeText(cue) }
        check(!api.removeDownload(other, saved) && !api.removeDownload("bad", saved))
        check(!api.removeDownload(key, DownloadedSubtitle(unmanaged, unmanaged.length(), unmanaged.lastModified())))
        check(!api.removeDownload(key, saved.copy(modifiedMs = saved.modifiedMs - 1)))
        check(api.downloaded(key) == listOf(saved) && file.exists())
        check(api.removeDownload(key, saved) && !api.removeDownload(key, saved))
        check(!file.exists() && api.downloaded(key).isEmpty())
        check(temp.exists() && unmanaged.exists() && sibling.readBytes().contentEquals(gbk))
        check(requests.size == 5)
        check((api.fetch(sample, key) as SourceResult.Success).value.readBytes().contentEquals(gbk))
        check(requests.size == 7)
    }

    fun invalidSizedDownloadsStayRemovableAndAreNeverReused() = test { api ->
        respond = { request, response ->
            val body = if (request.url.encodedPath == "/strapi/uploads/demo.srt") cue
                else """{"download_url":"/uploads/demo.srt"}"""
            response.body(body.toResponseBody()).build()
        }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        val original = api.downloaded(key).single()
        val maxFile = SubtitleCharsetHelper.MAX_FILE.toLong()
        val maxZip = MAX_SUBTITLE_DOWNLOAD_BYTES.toLong()
        val zip = original.copy(file = File(file.parentFile, "demo.zip"))
        check(original.copy(sizeBytes = maxFile).hasSupportedSize)
        check(!original.copy(sizeBytes = maxFile + 1).hasSupportedSize)
        check(zip.copy(sizeBytes = maxZip).hasSupportedSize && !zip.copy(sizeBytes = maxZip + 1).hasSupportedSize)

        file.writeBytes(byteArrayOf())
        val empty = api.downloaded(key).single()
        check(empty.sizeBytes == 0L && !empty.hasSupportedSize)
        check(!api.removeDownload(key, original) && !api.removeDownload("LOCAL:other", empty))
        check(requests.size == 2 && file.exists())
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 4)
        check(!api.removeDownload(key, empty) && file.readText() == cue)

        java.io.RandomAccessFile(file, "rw").use { it.setLength(maxFile + 1) }
        val oversized = api.downloaded(key).single()
        check(!oversized.hasSupportedSize && api.removeDownload(key, oversized))
        check(api.downloaded(key).isEmpty() && !file.exists())
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        file.writeBytes(byteArrayOf())
        check(api.removeDownload(key, api.downloaded(key).single()))
        check(!file.exists() && requests.size == 6)
    }

    fun explicitDownloadRepairsDamagedSubtitlesOnlyAfterValidation() = test { api ->
        var content = cue
        respond = { request, response ->
            val body = if (request.url.encodedPath == "/strapi/uploads/demo.srt") content
                else """{"download_url":"/uploads/demo.srt"}"""
            response.body(body.toResponseBody()).build()
        }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        file.writeText("1\n00:00:")
        check(api.downloaded(key).single().file == file && requests.size == 2)

        content = "<html>blocked</html>"
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(requests.size == 4 && file.readText() == "1\n00:00:")
        content = cue
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        check(file.readText() == cue && api.downloaded(key).single().file == file)
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 6)
    }

    private fun episodePack(): Pair<ByteArray, ByteArray> {
        val output = ByteArrayOutputStream()
        val firstOnly = ZipOutputStream(output).use { zip ->
            zip.setComment("PK\u0005\u0006".padEnd(65_535, 'a'))
            zip.putNextEntry(ZipEntry("第一集.srt"))
            zip.write(cue.encodeToByteArray())
            zip.closeEntry()
            val partial = output.toByteArray()
            zip.putNextEntry(ZipEntry("第二集.srt"))
            zip.write(cue.replace("片尾", "第二集").encodeToByteArray())
            zip.closeEntry()
            partial
        }
        return firstOnly to output.toByteArray()
    }

    private fun Fixture.serveEpisodePack(content: () -> ByteArray) {
        respond = { request, response ->
            response.body(if (request.url.encodedPath.startsWith("/strapi/uploads/")) content().toResponseBody()
                else """{"download_url":"/uploads/episodes.zip"}""".toResponseBody()).build()
        }
    }

    fun incompleteOnlineZipIsNotSavedEvenWhenTheFirstEpisodePlays() = test { api ->
        val (firstOnly, full) = episodePack()
        var content = firstOnly
        serveEpisodePack { content }
        val response = api.fetch(sample, key)
        check(response is SourceResult.Failure && response.error is SourceError.Blocked)
        content = full.copyOf(full.size - 1) // Last byte of the ZIP comment is missing.
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(api.downloaded(key).isEmpty())
        content = full
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        check(file.extension == "zip" && file.readBytes().contentEquals(full))
    }

    fun interruptedEpisodePackIsRepairedOnlyFromACompleteDownload() = test { api ->
        val (firstOnly, full) = episodePack()
        var content = full
        serveEpisodePack { content }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        file.writeBytes(firstOnly)
        check(api.downloaded(key).single().file == file && requests.size == 2)
        content = full.copyOf(full.size - 1)
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(file.readBytes().contentEquals(firstOnly) && requests.size == 4)
        content = full
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        val second = file.inputStream().use { SubtitleCharsetHelper().readSource(it, file.name, false, "第二集.srt") }
        check(second.bytes.decodeToString().contains("第二集"))
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 6)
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

    fun onlineZipAcceptsLaterCuesAndStillValidatesTheWholeArchive() = test { api ->
        fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { stream ->
                for ((name, data) in entries) {
                    stream.putNextEntry(ZipEntry(name))
                    stream.write(data)
                    stream.closeEntry()
                }
            }
            return output.toByteArray()
        }
        val empty = "empty.srt" to byteArrayOf()
        val binary = "bad.ass" to byteArrayOf(0, 1, 2)
        val html = "error.vtt" to "<html>no cues</html>".encodeToByteArray()
        val blank = "blank.srt" to cue.replace("片尾", "   ").encodeToByteArray()
        val reversed = "reversed.srt" to cue.replace("02,000", "00,000").encodeToByteArray()
        val note = "notes.vtt" to "WEBVTT\n\nNOTE 00:01.000 --> 00:02.000\n注释".encodeToByteArray()
        val incomplete = "empty.ass" to "[Events]\nDialogue: ".encodeToByteArray()
        val valid = "简体/episode.srt" to cue.toByteArray(charset("GBK"))
        var content = zip(empty, binary, html)
        respond = { request, response ->
            response.body(if (request.url.encodedPath.startsWith("/strapi/uploads/")) content.toResponseBody()
                else """{"download_url":"/uploads/archive.zip"}""".toResponseBody()).build()
        }
        check(api.fetch(sample, key) is SourceResult.Failure)
        content = zip(empty, valid, "../unsafe.srt" to valid.second)
        check(api.fetch(sample, key) is SourceResult.Failure && api.downloaded(key).isEmpty())
        content = zip(blank, reversed, note, incomplete)
        check(api.fetch(sample, key) is SourceResult.Failure && api.downloaded(key).isEmpty())

        val entries = arrayOf(
            empty, binary, html, blank, reversed, note, incomplete, valid, "other.srt" to cue.encodeToByteArray(),
        )
        content = zip(*entries)
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success) { "A later entry has valid cues, got $result" }
        val saved = result.value
        check(saved.extension == "zip" && saved.readBytes().contentEquals(content))
        val helper = SubtitleCharsetHelper()
        val source = saved.inputStream().use { helper.readSource(it, saved.name, false) }
        check(source.name == valid.first && source.bytes.contentEquals(valid.second))
        check(source.archiveEntries == entries.map { it.first })
        val manual = saved.inputStream().use { helper.readSource(it, saved.name, true, reversed.first) }
        check(manual.name == reversed.first && manual.bytes.contentEquals(reversed.second))
        val exact = saved.inputStream().use { helper.readSource(it, saved.name, false, empty.first) }
        check(exact.name == empty.first && exact.bytes.isEmpty())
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
        for (bytes in listOf("Rar!".encodeToByteArray(), byteArrayOf(55, 122, -68, -81))) {
            content = bytes
            val result = api.fetch(sample, key) as SourceResult.Failure
            check((result.error as SourceError.Blocked).reason.contains("不支持 RAR 或 7z"))
        }
        for (bytes in listOf("<html>blocked</html>".encodeToByteArray(), zip("../evil.srt"), ByteArray(4 * 1024 * 1024 + 1))) {
            content = bytes
            check(api.fetch(sample, key) is SourceResult.Failure)
        }
        check(api.downloaded(key).isEmpty())
        content = zip("folder/ok.srt")
        check((api.fetch(sample, key) as SourceResult.Success).value.extension == "zip")
        val archive = api.downloaded(key).single()
        val before = requests.size
        check((api.fetch(sample, key) as SourceResult.Success).value == archive.file && requests.size == before)
        archive.file.writeBytes(content.copyOf(16))
        check((api.fetch(sample, key) as SourceResult.Success).value.readBytes().contentEquals(content))
        check(requests.size == before + 2)
        java.io.RandomAccessFile(archive.file, "rw").use { it.setLength(MAX_SUBTITLE_DOWNLOAD_BYTES + 1L) }
        check((api.fetch(sample, key) as SourceResult.Success).value.readBytes().contentEquals(content))
        check(requests.size == before + 4)
        archive.file.appendBytes(byteArrayOf(1))
        check(!api.removeDownload(key, archive))
        check(api.removeDownload(key, api.downloaded(key).single()))
        check(api.downloaded(key).isEmpty())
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

    fun longSubtitleHeadersSurviveDownloadAndOfflineReuse() = test { api ->
        val text = "WEBVTT\n\nNOTE\n" + "Production note\n".repeat(9_000) +
            "\n00:01.000 --> 00:03.000\n片尾\n"
        respond = { request, response ->
            val body = if (request.url.encodedPath.endsWith("/demo.vtt")) text
                else """{"download_url":"/uploads/demo.vtt"}"""
            response.body(body.toResponseBody()).build()
        }
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success) { "Long WebVTT download failed" }
        val file = result.value
        check(file.extension == "vtt" && file.readText() == text)
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 2)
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

    fun torrentSearchUsesThePlayingEpisodeAndNeverTheTaskId() {
        val id = "ad5d3327-2144-480b-8136-b6dddc0fd3bd"
        fun keyword(file: String?, title: String) = torrentSubtitleKeyword(file, title, id, null)
        check(keyword("Sample.Show.S01E02.1080p.mp4", id) == "Sample Show S01E02")
        check(keyword("Sample.Show.S01E01.1080p.mp4", "剧集合集") == "Sample Show S01E01")
        check(keyword("1PONDO-123456_002.mkv", "1PONDO-123456_001") == "1PONDO-123456_002")
        check(keyword(null, id).isEmpty())
        check(keyword(" ", "BT:$id:1").isEmpty())
        check(keyword(id.uppercase() + ".mp4", "剧集合集") == "剧集合集")
        check(keyword(null, "magnet:?xt=example").isEmpty())
        check(keyword(null, "/private/Sample.Movie.2024.720p.mkv") == "Sample Movie 2024")
    }

    fun torrentSearchCombinesBareEpisodesWithTheCollectionTitle() {
        val id = "ad5d3327-2144-480b-8136-b6dddc0fd3bd"
        fun keyword(file: String, title: String, card: String? = null) = torrentSubtitleKeyword(file, title, id, card)
        check(keyword("02.mp4", "Sample.Show.1080p") == "Sample Show 02")
        check(keyword("S01E02.mkv", id, "Sample_Show") == "Sample Show S01E02")
        check(keyword("EP02.720p.mkv", "EP02.mkv", "/private/Sample Show") == "Sample Show EP02")
        check(keyword("第02集.mp4", "剧名 第02集") == "剧名 第02集")
        check(keyword("第02集.mp4", "剧名第02集") == "剧名 第02集")
        check(keyword("02.mp4", "Sample Show 02") == "Sample Show 02")
        check(keyword("02.mp4", "Sample Show 01", "Sample Show") == "Sample Show 02")
        check(keyword("02.mp4", "BT:$id:1", "magnet:?xt=example") == "02")
        check(keyword("02.mp4", "https://example.org/title", id.uppercase()) == "02")
        check(keyword("02.mp4", "BT Player", "01.mp4") == "02")
        check(keyword("2024.mp4", "Sample Show") == "2024")
        check(keyword("02.mp4", "剧".repeat(200)) == "剧".repeat(157) + " 02")
    }

    fun subtitleKeywordKeepsTitlesWithEpisodeAndDiscLabels() {
        check(subtitleKeyword("Example.Show.Episode.12.1080p.mp4") == "Example Show Episode 12")
        check(subtitleKeyword("示例剧集_EP03_720p.mkv") == "示例剧集 EP03")
        check(subtitleKeyword("/private/Sample.Movie.Part.02.2024.1080p.mkv") == "Sample Movie Part 02 2024")
        check(subtitleKeyword("Classic Film Disc 01.mkv") == "Classic Film Disc 01")
        check(subtitleKeyword("Show.S01E02.720p.mkv") == "Show S01E02")
        check(subtitleKeyword("ep02.mkv") == "EP-02")
        check(subtitleKeyword("Example.ABC-123.1080p.mp4") == "ABC-123")
    }

    fun subtitleKeywordKeepsMultipartCodesDistinct() {
        check(subtitleKeyword("[1pondo-123456_001_1080p].mp4") == "1PONDO-123456_001")
        check(subtitleKeyword("1PONDO-123456_002.mkv") == "1PONDO-123456_002")
        check(subtitleKeyword("1PONDO-123456-002.mkv") == "1PONDO-123456_002")
        check(subtitleKeyword("1PONDO-123456_001 1PONDO-123456_002.mkv") == "1PONDO-123456 001 1PONDO-123456 002")
        check(subtitleKeyword("1pondo-123456_0012.mp4") == "1pondo-123456 0012")
        check(subtitleKeyword("ABC_123_1080p_BluRay.mp4") == "ABC-123")
        check(subtitleKeyword("Sample_Movie_2024_1080p_x265.mkv") == "Sample Movie 2024")
    }

    fun wholeSecondSrtCuesArePlayableWithoutChangingOtherText() {
        val helper = SubtitleCharsetHelper()
        val prelude = "0\r\n00:00:00 --> 00:00:10\r\n\r\n\r\n"
        check(helper.playbackSrt(prelude + cue) == cue)
        val seconds = "1\n00:00:01 --> 00:00:02\n片尾\n"
        check(helper.playbackSrt(seconds) == cue)
        check(helper.playbackSrt(cue) == cue)
    }

    fun onlineZipWithAppleDoubleMetadataPreservesOriginalDownload() = test { api ->
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("__MACOSX/._movie.srt"))
            zip.write(byteArrayOf(0, 5, 22, 7, 0, 2, 0, 0))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("movie.srt"))
            zip.write(cue.encodeToByteArray())
            zip.closeEntry()
        }
        val bytes = output.toByteArray()
        respond = { request, response ->
            response.body(if (request.url.encodedPath.startsWith("/strapi/uploads/")) bytes.toResponseBody()
                else """{"download_url":"/uploads/movie.zip"}""".toResponseBody()).build()
        }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        check(file.extension == "zip" && file.readBytes().contentEquals(bytes))
        val selected = file.inputStream().use { SubtitleCharsetHelper().readSource(it, file.name, false) }
        check(selected.name == "movie.srt" && selected.bytes.decodeToString() == cue)
    }
}
