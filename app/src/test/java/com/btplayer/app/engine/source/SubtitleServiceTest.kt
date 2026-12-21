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
