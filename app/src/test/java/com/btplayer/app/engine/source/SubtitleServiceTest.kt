package com.btplayer.app.engine.source

import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.btplayer.app.data.settings.RemoveLegacySubtitleKey
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.domain.*
import com.btplayer.app.engine.bt.videoExtensions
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody

class SubtitleServiceTest {
    private val cue = "1\n00:00:01,000 --> 00:00:02,000\n片尾\n"
    private val query = SubtitleQuery("标题 & one / two")
    private fun cdn(id: Char = 'A', ext: String = "srt") =
        "https://subtitle.v.geilijiasu.com/AA/AA/" + id.toString().repeat(40) + "." + ext

    private val sample = SubtitleCandidate(XUNLEI, cdn(), "../不可作为路径", "zh", "srt")
    private val listing = """{"code":0,"data":[null,{"url":"${cdn()}","name":"../不可作为路径","languages":["zh"]}]}"""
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

    private fun Fixture.serveFile(payload: () -> ByteArray) {
        respond = { _, response -> response.body(payload().toResponseBody()).build() }
    }

    fun westernDownloadPreservesBytesForOfflineReplay() = test { api ->
        val text = cue.replace("片尾", "“Café” — déjà vu!")
        val bytes = text.toByteArray(charset("windows-1252"))
        serveFile { bytes }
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
        serveFile { payload }
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(api.downloaded(key).isEmpty())
        payload = complete
        val retry = (api.fetch(sample, key) as SourceResult.Success).value
        check(retry.readBytes().contentEquals(complete))
    }

    private class Fixture : MirrorStore {
        lateinit var mirrors: SourceMirrors
        override val states = MutableStateFlow<Map<String, MirrorState>>(emptyMap())
        override suspend fun save(key: String, value: MirrorState) { states.value += key to value }
        val btSubtitleWrites = Mutex()
        var onLookup: (File) -> Unit = {}
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        var respond: (Request, Response.Builder) -> Response = { _, response -> response.code(404).build() }
    }

    private fun test(
        rules: List<RuleV1> = emptyList(),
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
            fixture.mirrors = SourceMirrors(network, fixture)
            fixture.block(SubtitleService(
                network, flowOf(rules), fixture.mirrors, SubtitleCharsetHelper(), fixture.btSubtitleWrites,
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
        serveFile { bytes }
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success && result.value.extension == "srt")
        val saved = api.fetch(sample, key)
        check(saved is SourceResult.Success && saved.value == result.value && requests.size == 1)
        val helper = SubtitleCharsetHelper()
        val original = saved.value.readBytes()
        check(bytes.contentEquals(original))
        val copy = helper.convert(original.inputStream(), saved.value.name, saved.value.parentFile!!, charset("GBK"))
        check(copy.readText() == "1\n00:00:01,500 --> 00:00:03,000\n片尾\n")
        check(saved.value.readBytes().contentEquals(bytes))
    }

    fun onlineSrtWithWholeStartAndFractionalEndKeepsOriginalBytes() = test { api ->
        val bytes = "00:00:01 --> 00:00:02,5\n片尾\n".toByteArray(charset("GBK"))
        serveFile { bytes }
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success) { "Expected a playable SRT, got $result" }
        check(result.value.extension == "srt" && result.value.readBytes().contentEquals(bytes))
    }

    fun allEnabledSubtitleSourcesKeepTheirOwnResultsAndFailures() {
        val rule = RuleCodec.decode(ruleText.encodeToByteArray())
        test(rules = listOf(rule)) { api ->
            respond = { request, response ->
                if (request.url.host == "api-shoulei-ssl.xunlei.com") response.body(listing.toResponseBody()).build()
                else response.code(429).build()
            }
            val report = api.searchAllSubtitles("  Demo  ", api.providers.first())
            check(report.keyword == "Demo" && requests.size == 3)
            check(report.candidates.single() == sample)
            check(report.failures.keys.single() == rule.sourceId)
            check(requests.none { it.header("Api-Key") != null })
        }
    }

    fun xunleiDoesNotSendCredentialsOrRetryOnRateLimit() = test { api ->
        respond = { _, response -> response.code(429).build() }
        val report = api.searchAllSubtitles("ABC-123", api.providers.first().filterKeys { it == XUNLEI })
        check(requests.single().url.host == "api-shoulei-ssl.xunlei.com")
        check(report.candidates.isEmpty() && report.failures[XUNLEI] is SourceError.RateLimited)
        check(runCatching { api.searchAllSubtitles("  ", api.providers.first()) }.isFailure)
        check(requests.size == 1)
    }

    private val catSearch = SubtitleQuery("Big & Small", sourceId = SUBTITLE_CAT)
    private val catTable = """
        <base href="https://untrusted.example/">
        <a href="/subs/1/ad.html">Ad</a>
        <table class="sub-table"><tr><td>
        <a href="https://other.example/subs/1/external.html">External</a>
        <a href="subs/1/Big%20Movie.html">First</a>
        <a href="subs/1/Big%20Movie.html">Duplicate</a>
        <a href="/subs/2/Second.html">Second</a>
        <a href="/subs/3/Third.html">Third</a>
        </td></tr></table>
    """
    private val catFiles = """
        <button id="zh-TW">Translate</button>
        <a id="download_en" href="/subs/12/Demo-en.srt">Download</a>
        <a id="download_zh-CN" href="/subs/18/Big Movie-zh-CN.srt">Download</a>
        <a id="download_zh-TW" href="https://untrusted.example/subs/1/bad.srt">Download</a>
        <a id="download_ja" href="/subs/1/other.html">Translate</a>
        <a href="/subs/1/advert.srt">Advertisement</a>
    """

    fun subtitleCatFollowsOnlyTwoResultPagesAndExistingFiles() = test { api ->
        respond = { request, response ->
            val body = when (request.url.encodedPath) {
                "/index.php" -> catTable
                "/subs/1/Big%20Movie.html", "/subs/2/Second.html" -> catFiles
                "/subs/18/Big%20Movie-zh-CN.srt" -> cue
                else -> error("unexpected request")
            }
            response.body(body.toResponseBody()).build()
        }
        val items = (api.search(catSearch) as SourceResult.Success).value
        check(requests.size == 3 && requests.first().url.queryParameter("search") == catSearch.keyword)
        check(items.map { it.languageCode } == listOf("zh-CN", "en"))
        val first = items.first()
        check(first.title == "First" && first.format == "srt")
        val saved = (api.fetch(first, key) as SourceResult.Success).value
        check(saved.readText() == cue && (api.fetch(first, key) as SourceResult.Success).value == saved)
        check(requests.size == 4 && requests.all { it.url.host == "www.subtitlecat.com" && it.url.isHttps })
    }

    fun unavailableSubtitleSourcesAreNotAnEmptySearch() = test { api ->
        val providers = api.providers.first()
        respond = { request, response ->
            if (request.url.host == "www.subtitlecat.com") {
                response.header("cf-mitigated", "challenge").body(catTable.toResponseBody()).build()
            } else response.code(503).build()
        }
        val report = api.searchAllSubtitles("  Sample Show S01E02  ", providers)
        check(report.keyword == "Sample Show S01E02" && report.candidates.isEmpty())
        check(report.failures.keys == providers.keys) { "Failed sources: ${report.failures.keys}, expected: ${providers.keys}" }
        check(report.failures[SUBTITLE_CAT] is SourceError.Blocked && requests.size == 2)

        respond = { _, response -> response.body("<html></html>".toResponseBody()).build() }
        val empty = api.search(catSearch)
        check(empty is SourceResult.Success && empty.value.isEmpty())
    }

    fun subtitleCatKeepsNetworkAndDetailErrorsWhenNothingWasFound() = test { api ->
        respond = { _, _ -> throw IOException("offline") }
        val offline = api.search(catSearch)
        check(offline is SourceResult.Failure && offline.error == SourceError.Network)

        respond = { request, response ->
            if (request.url.encodedPath == "/index.php") response.body(catTable.toResponseBody()).build()
            else response.code(403).build()
        }
        check(api.search(catSearch) is SourceResult.Failure)
        check(requests.count { it.url.encodedPath.startsWith("/subs/") } == 1)

        respond = { _, response -> response.code(429).build() }
        val limited = api.search(catSearch)
        check(limited is SourceResult.Failure && limited.error is SourceError.RateLimited)
    }

    fun subtitleCatChallengesLeaveOtherResultsUsable() = test { api ->
        val sources = api.providers.first()
        check(SUBTITLE_CAT in sources)
        for (status in listOf(403, 200)) {
            respond = { request, response ->
                if (request.url.host == "www.subtitlecat.com") {
                    if (status == 200) response.header("cf-mitigated", "challenge")
                    response.code(status).body(catTable.toResponseBody()).build()
                } else response.body(listing.toResponseBody()).build()
            }
            val report = api.searchAllSubtitles("Demo", sources)
            check(report.candidates.single() == sample && report.failures.isEmpty())
        }
        check(requests.size == 4)
    }

    fun subtitleCatDistinguishesRejectedLinksFromEmptyPages() = test { api ->
        val sources = api.providers.first().filterKeys { it == SUBTITLE_CAT }
        val listing = "<table class='sub-table'><tr><td><a href='/subs/1/Old.html'>Old</a></td></tr></table>"
        var index = listing.replace("/subs/", "https://other.example/subs/")
        var detail = ""
        respond = { request, response ->
            val body = when (request.url.encodedPath) {
                "/index.php" -> index
                "/subs/1/Old.html" -> detail
                else -> error("Should not request a rejected link")
            }
            response.body(body.toResponseBody()).build()
        }
        val rejected = api.searchAllSubtitles("Episode", sources)
        check(rejected.failures[SUBTITLE_CAT] is SourceError.RuleBroken && requests.size == 1)

        index = listing
        detail = "<a id='download_en' href='/subs/1/Old.srt?invalid=1'>English</a>"
        val invalid = api.searchAllSubtitles("Episode", sources)
        check(invalid.failures[SUBTITLE_CAT] is SourceError.RuleBroken && requests.size == 3)
        check(invalid.candidates.isEmpty())

        detail = "<a id='download_en' href='#'>Translate</a><a href='/subs/1/Ad.srt'>Ad</a>"
        val empty = api.searchAllSubtitles("Episode", sources)
        check(empty.failures.isEmpty() && empty.candidates.isEmpty())
        index = "<table class='sub-table'><tr><td><a href='/help.html'>Help</a></td></tr></table>"
        val help = api.searchAllSubtitles("Episode", sources)
        check(help.failures.isEmpty() && help.candidates.isEmpty() && requests.size == 6)
    }

    fun subtitleCatKeepsValidResultsAlongsideRejectedDownloadLinks() = test { api ->
        val broken = "<a id='download_en' href='https://other.example/subs/1/Bad.srt'>English</a>"
        var second = catFiles
        respond = { request, response ->
            val body = when (request.url.encodedPath) {
                "/index.php" -> catTable
                "/subs/1/Big%20Movie.html" -> broken
                "/subs/2/Second.html" -> second
                else -> error("Unexpected request")
            }
            response.body(body.toResponseBody()).build()
        }
        val sources = api.providers.first().filterKeys { it == SUBTITLE_CAT }
        val usable = api.searchAllSubtitles("Episode", sources)
        check(usable.failures.isEmpty() && usable.candidates.map { it.languageCode } == listOf("zh-CN", "en"))
        check(usable.candidates.all { it.title == "Second" } && requests.size == 3)
        second = "<button>Translate</button>"
        val failed = api.searchAllSubtitles("Episode", sources)
        check(failed.failures[SUBTITLE_CAT] is SourceError.RuleBroken && requests.size == 6)
        check(requests.all { it.url.host == "www.subtitlecat.com" })
    }

    fun subtitleCatCanDownloadTheSecondResultAfterAStaleLink() = test { api ->
        for (status in listOf(404, 410)) {
            val start = requests.size
            respond = { request, response ->
                when (request.url.encodedPath) {
                    "/index.php" -> response.body(catTable.toResponseBody()).build()
                    "/subs/1/Big%20Movie.html" -> response.code(status).body(catFiles.toResponseBody()).build()
                    "/subs/2/Second.html" -> response.body(catFiles.toResponseBody()).build()
                    "/subs/18/Big%20Movie-zh-CN.srt" -> response.body(cue.toResponseBody()).build()
                    else -> error("unexpected request")
                }
            }
            val result = api.search(catSearch.copy(languageCodes = setOf("zh-CN"))) as SourceResult.Success
            val item = result.value.single()
            check(item.title == "Second" && requests.size == start + 3)
            check((api.fetch(item, "LOCAL:episode$status") as SourceResult.Success).value.readText() == cue)
            check(requests.size == start + 4)
        }
    }

    fun subtitleCatKeepsTheMissingDetailErrorWhenTheNextPageIsEmpty() = test { api ->
        respond = { request, response ->
            when (request.url.encodedPath) {
                "/index.php" -> response.body(catTable.toResponseBody()).build()
                "/subs/1/Big%20Movie.html" -> response.code(410).build()
                else -> response.body("<html></html>".toResponseBody()).build()
            }
        }
        val result = api.search(catSearch)
        check(result is SourceResult.Failure && result.error == SourceError.Blocked("字幕源请求失败（HTTP 410）"))
        check(requests.size == 3)
    }

    fun subtitleCatStopsOnChallengeEvenWhenTheStatusIsNotFound() = test { api ->
        respond = { request, response ->
            if (request.url.encodedPath == "/index.php") response.body(catTable.toResponseBody()).build()
            else response.code(404).header("cf-mitigated", "challenge").body(catFiles.toResponseBody()).build()
        }
        val result = api.search(catSearch)
        check(result is SourceResult.Failure && result.error is SourceError.Blocked)
        check(requests.size == 2)
    }

    fun subtitleCatStopsAfterDetailChallengeAndKeepsFirstPage() = test { api ->
        respond = { request, response ->
            when (request.url.encodedPath) {
                "/index.php" -> response.body(catTable.toResponseBody()).build()
                "/subs/1/Big%20Movie.html" -> response.body(catFiles.toResponseBody()).build()
                else -> response.code(403).build()
            }
        }
        val result = api.search(catSearch.copy(languageCodes = setOf("zh-CN"))) as SourceResult.Success
        check(result.value.single().title == "First" && requests.size == 3)
    }

    fun subtitleCatBrowserSelectionIsBoundToTheSite() {
        val keyword = "测试 + A&B#1"
        val page = subtitleCatSearchUrl(keyword)
        check(isSubtitleCatPage(page) && page.queryParameter("search") == keyword && page.querySize == 1)
        check(!isSubtitleCatPage(page.newBuilder().port(8443).build()))
        check(!isSubtitleCatPage(page.newBuilder().host("other.example").build()))
        val base = "https://www.subtitlecat.com/subs/23/"
        val selected = checkNotNull(subtitleCatSelection(base + "A%20B-zh.SRT"))
        check(selected.title == "A B-zh" && selected.format == "srt" && selected.sourceId == SUBTITLE_CAT)
        check(subtitleCatSelection(page.toString()) == null)
        listOf("ad.html", "secret.srt?token=x", "sub.srt#link", "a%2Fb.srt", "a%5Cb.srt",
            "a%00.srt", ".srt", "../bad.zip", "a.rar", "x".repeat(512) + ".srt").forEach {
            check(subtitleCatSelection(base + it) == null)
        }
    }

    fun subtitleCatBrowserZipUsesExistingArchiveChecksAndCache() = test { api ->
        val file = checkNotNull(subtitleCatSelection("https://www.subtitlecat.com/subs/12/Series.zip"))
        val (broken, complete) = episodePack()
        serveFile { broken }
        check(api.fetch(file, key) is SourceResult.Failure && api.downloaded(key).isEmpty())
        serveFile { complete }
        val saved = (api.fetch(file, key) as SourceResult.Success).value
        check(saved.extension == "zip" && saved.readBytes().contentEquals(complete))
        check((api.fetch(file, key) as SourceResult.Success).value == saved && requests.size == 2)
        check(requests.all { it.header("Cookie") == null && it.header("Authorization") == null })
    }

    fun subtitleCatValidatesFilesAgainBeforeDownload() = test { api ->
        val origin = "https://www.subtitlecat.com"
        for (url in listOf("$origin/subs/1/a.srt?redirect=1", "$origin/subs/1/a%2Fb.srt",
            "$origin/subs/1/a.html", "$origin/subs/1/../a.srt", "$origin/other/1/a.srt",
            "$origin.example/subs/1/a.srt", "http://www.subtitlecat.com/subs/1/a.srt")) {
            check(api.fetch(SubtitleCandidate(SUBTITLE_CAT, url, "fake"), key) is SourceResult.Failure)
        }
        check(requests.isEmpty())
        respond = { _, response -> response.code(302).header("Location", "https://other.example/subs/2/a.srt").build() }
        check(api.fetch(SubtitleCandidate(SUBTITLE_CAT, "$origin/subs/1/a.srt", "fake"), key) is SourceResult.Failure)
        check(requests.size == 1 && api.downloaded(key).isEmpty())
    }

    fun subtitleEmptyResultsOfferManualAlternatives() {
        check("ABC123" in subtitleRetryKeywords("ABC-123"))
        check("ABC-123" in subtitleRetryKeywords("abc123"))
        check(subtitleRetryKeywords("[Group] Sample Show S01E02 1080p").take(2) == listOf("Sample Show S01E02", "Sample Show"))
        check(subtitleRetryKeywords("Sample Show 02") == listOf("Sample Show"))
        check(subtitleRetryKeywords("普通片名").isEmpty())
    }

    fun xunleiSearchAndOfflineReplayPreserveOriginalEncoding() = test { api ->
        val gbk = cue.toByteArray(charset("GBK"))
        respond = { request, response ->
            val body = if (request.url.encodedPath == "/oracle/subtitle") listing.toResponseBody() else gbk.toResponseBody()
            response.body(body).build()
        }
        val results = (api.search(query) as SourceResult.Success).value
        check(requests.single().url.queryParameter("name") == query.keyword)
        check(results.single() == sample)
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        val folder = requireNotNull(file.parentFile)
        check(folder.name == "online" && file.readBytes().contentEquals(gbk))
        val saved = api.downloaded(key).single()
        check(saved.file == file && saved.sizeBytes == gbk.size.toLong() && saved.modifiedMs == file.lastModified())
        check(saved.displayName == file.name.substringAfter('-') && api.downloaded("LOCAL:other").isEmpty())
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        check(requests.size == 2 && requests.none { it.header("Api-Key") != null })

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
        check(requests.size == 3)
        check((api.fetch(sample, key) as SourceResult.Success).value.readBytes().contentEquals(gbk))
        check(requests.size == 4)
    }

    fun invalidSizedDownloadsStayRemovableAndAreNeverReused() = test { api ->
        serveFile { cue.encodeToByteArray() }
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
        check(requests.size == 1 && file.exists())
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 2)
        check(!api.removeDownload(key, empty) && file.readText() == cue)

        java.io.RandomAccessFile(file, "rw").use { it.setLength(maxFile + 1) }
        val oversized = api.downloaded(key).single()
        check(!oversized.hasSupportedSize && api.removeDownload(key, oversized))
        check(api.downloaded(key).isEmpty() && !file.exists())
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        file.writeBytes(byteArrayOf())
        check(api.removeDownload(key, api.downloaded(key).single()))
        check(!file.exists() && requests.size == 3)
    }

    fun explicitDownloadRepairsDamagedSubtitlesOnlyAfterValidation() = test { api ->
        var content = cue
        serveFile { content.encodeToByteArray() }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        file.writeText("1\n00:00:")
        check(api.downloaded(key).single().file == file && requests.size == 1)

        content = "<html>blocked</html>"
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(requests.size == 2 && file.readText() == "1\n00:00:")
        content = cue
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        check(file.readText() == cue && api.downloaded(key).single().file == file)
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 3)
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

    fun incompleteOnlineZipIsNotSavedEvenWhenTheFirstEpisodePlays() = test { api ->
        val (firstOnly, full) = episodePack()
        var content = firstOnly
        serveFile { content }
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
        serveFile { content }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        file.writeBytes(firstOnly)
        check(api.downloaded(key).single().file == file && requests.size == 1)
        content = full.copyOf(full.size - 1)
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(file.readBytes().contentEquals(firstOnly) && requests.size == 2)
        content = full
        check((api.fetch(sample, key) as SourceResult.Success).value == file)
        val second = file.inputStream().use { SubtitleCharsetHelper().readSource(it, file.name, false, "第二集.srt") }
        check(second.bytes.decodeToString().contains("第二集"))
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 3)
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

    fun xunleiMergesVariantsAndRanksChineseByDuration() = test { api ->
        respond = { request, response ->
            val rows = when (request.url.queryParameter("name")) {
                "ABC-123" -> """
                    {"name":"film.srt","languages":["英文"],"duration":60000,"url":"${cdn('B')}"},
                    {"name":"film.cht.srt","languages":[""],"duration":"92000","url":"${cdn('C')}"}
                """
                "ABC123" -> """
                    {"name":"film.cht.srt","url":"${cdn('C')}"},
                    {"name":"film-zh.ass","languages":[""],"duration":60100,"url":"${cdn('D', "ass")}"},
                    {"name":"film.srt","languages":["简体"],"url":"${cdn()}"}
                """
                else -> error("unexpected variant")
            }
            response.body("""{"code":0,"data":[$rows]}""".toResponseBody()).build()
        }
        val result = api.searchAllSubtitles("abc123", api.providers.first().filterKeys { it == XUNLEI }, durationMs = 60000)
        check(result.failures.isEmpty() && requests.size == 2)
        check(requests.all { it.url.queryParameterNames == setOf("name") })
        check(result.candidates.map { it.languageCode } == listOf("zh", "zh-TW", "zh-CN", "en"))
        check(result.candidates.first().format == "ass")
        check(xunleiQueries("1PONDO-123456_001").all { it.queryParameter("name")!!.endsWith("_001") })
    }

    fun xunleiLanguageMetadataTakesPriorityOverTheTitle() = test { api ->
        val rows = """
            {"name":"剧情简介.srt","languages":["繁体中文"],"url":"${cdn('A')}"},
            {"name":"繁星.srt","languages":["英文"],"url":"${cdn('B')}"},
            {"name":"简单的生活.srt","languages":["日语"],"url":"${cdn('C')}"},
            {"name":"Show.chs.srt","languages":["英语","zho_Hant_CN"],"url":"${cdn('D')}"},
            {"name":"Show.cht.srt","languages":["zh-SG"],"url":"${cdn('E')}"},
            {"name":"日英双语.srt","languages":["en"],"url":"${cdn('F')}"}
        """
        respond = { _, response -> response.body("""{"code":0,"data":[$rows]}""".toResponseBody()).build() }
        val results = (api.search(query) as SourceResult.Success).value
        check(results.map { it.languageCode } == listOf("zh-TW", "zh-TW", "zh-CN", "en", "ja", "en"))
        val english = (api.search(query.copy(languageCodes = setOf("en"))) as SourceResult.Success).value
        check(english.map { it.title } == listOf("繁星.srt", "日英双语.srt"))
    }

    fun xunleiUsesFilenameHintsOnlyWhenLanguageIsMissingOrGeneric() = test { api ->
        val rows = """
            {"name":"电影.[简].srt","languages":["中文"],"url":"${cdn('A')}"},
            {"name":"电影.chi-MO.srt","languages":["und"],"url":"${cdn('B')}"},
            {"name":"繁星.srt","languages":["zh"],"url":"${cdn('C')}"},
            {"name":"简介.srt","url":"${cdn('D')}"},
            {"name":"电影.繁英雙語.srt","url":"${cdn('E')}"},
            {"name":"双语.srt","url":"${cdn('F')}"},
            {"name":"中日交流.srt","url":"${cdn('1')}"},
            {"name":"片名中英双语.srt","url":"${cdn('2')}"}
        """
        respond = { _, response -> response.body("""{"code":0,"data":[$rows]}""".toResponseBody()).build() }
        val results = (api.search(query) as SourceResult.Success).value
        check(results.map { it.languageCode } == listOf("zh-CN", "zh-TW", "zh", "zh-TW", "zh", null, null, null))
    }

    fun xunleiKeepsUsableMatchesWhenOneVariantFails() = test { api ->
        respond = { request, response ->
            if (request.url.queryParameter("name") == "ABC-123") response.code(500).build()
            else response.body(listing.toResponseBody()).build()
        }
        val search = api.search(SubtitleQuery("ABC-123", languageCodes = setOf("zh")))
        check(search is SourceResult.Success && search.value.single() == sample)
        check(requests.size == 2)
    }

    fun xunleiDistinguishesInvalidRowsFromEmptyResults() = test { api ->
        for (body in listOf("""{"code":1,"data":[]}""", """{"code":0,"data":null}""",
            """{"code":0,"data":[{"name":true,"url":"${cdn()}"}]}""",
            """{"code":0,"data":[{"name":"sub","url":"https://example.org/test.srt"}]}""")) {
            respond = { _, response -> response.body(body.toResponseBody()).build() }
            check(api.search(query) is SourceResult.Failure)
        }
        respond = { _, response -> response.body("""{"code":0,"data":[]}""".toResponseBody()).build() }
        check((api.search(query) as SourceResult.Success).value.isEmpty())
    }

    fun xunleiRestrictsDownloadsAndRedirects() = test { api ->
        for (bad in listOf(cdn().replace("https:", "http:"), cdn().replace(".com/", ".com.example/"),
            cdn().replace(".com/", ".com:8443/"), cdn() + "?token=test", cdn(ext = "html"),
            "https://subtitle.v.geilijiasu.com/other.srt", "https://127.0.0.1/demo.srt")) {
            check(api.fetch(sample.copy(candidateId = bad), key) is SourceResult.Failure)
        }
        check(requests.isEmpty())
        respond = { _, response -> response.code(302).header("Location", "https://example.org/other.srt").build() }
        check(api.fetch(sample, key) is SourceResult.Failure)
        check(requests.size == 1 && api.downloaded(key).isEmpty())
    }

    fun oldSubtitleCredentialIsRemovedWithoutChangingOtherSettings() = runBlocking {
        val obsolete = stringPreferencesKey("opensubtitles_api_key")
        val retained = stringPreferencesKey("theme")
        val prefs = preferencesOf(obsolete to "test", retained to "dark")
        check(RemoveLegacySubtitleKey.shouldMigrate(prefs))
        val updated = RemoveLegacySubtitleKey.migrate(prefs)
        check(!RemoveLegacySubtitleKey.shouldMigrate(updated) && updated[retained] == "dark")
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
        serveFile { content }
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
        serveFile { content }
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
        check(requests.size == before + 1)
        java.io.RandomAccessFile(archive.file, "rw").use { it.setLength(MAX_SUBTITLE_DOWNLOAD_BYTES + 1L) }
        check((api.fetch(sample, key) as SourceResult.Success).value.readBytes().contentEquals(content))
        check(requests.size == before + 2)
        archive.file.appendBytes(byteArrayOf(1))
        check(!api.removeDownload(key, archive))
        check(api.removeDownload(key, api.downloaded(key).single()))
        check(api.downloaded(key).isEmpty())
    }

    fun subtitleSearchRespectsManualMirrorUntilCleared() {
        val rule = RuleCodec.decode(ruleText.encodeToByteArray())
        test(rules = listOf(rule)) { api ->
            val search = query.copy(sourceId = rule.sourceId)
            val manual = "https://manual.example/"
            respond = { request, response ->
                val text = if (request.url.encodedPath == "/s") """<a href="/ok.srt"><b>示例</b></a>""" else cue
                response.body(text.toResponseBody()).build()
            }
            check(mirrors.overrideOrigin(rule, manual) is SourceResult.Success)
            requests.clear()
            val candidate = (api.search(search) as SourceResult.Success).value.single()
            check(candidate.candidateId == manual + "ok.srt") { candidate.candidateId }
            check(api.fetch(candidate, key) is SourceResult.Success)
            check(requests.map { it.url.host } == listOf("manual.example", "manual.example"))
            requests.clear()
            respond = { _, _ -> throw IOException("offline") }
            val failed = api.search(search)
            check(failed is SourceResult.Failure && failed.error == SourceError.Network)
            check(requests.single().url.host == "manual.example")
            check(mirrors.overrideOrigin(rule, null) is SourceResult.Success)
            requests.clear()
            check(api.search(search) is SourceResult.Failure)
            check(requests.single().url.host == "example.org")
        }
    }

    fun subtitleSearchRetriesOnlyNetworkFailuresOnVerifiedMirrors() {
        val json = ruleText.replace("""["https://example.org/"]""",
            """["https://example.org/","https://backup.example/","https://failed.example/"]""")
        val rule = RuleCodec.decode(json.encodeToByteArray())
        test(rules = listOf(rule)) { api ->
            val search = query.copy(sourceId = rule.sourceId)
            respond = { _, response -> response.code(403).build() }
            check(api.search(search) is SourceResult.Failure)
            check(requests.single().url.host == "example.org")
            requests.clear()
            respond = { _, response -> response.body("<p>empty</p>".toResponseBody()).build() }
            val empty = api.search(search)
            check(empty is SourceResult.Success && empty.value.isEmpty())
            check(requests.single().url.host == "example.org")
            requests.clear()
            respond = { request, response ->
                when {
                    request.url.encodedPath == "/" ->
                        response.code(if (request.url.host == "backup.example") 200 else 503).build()
                    request.url.host == "example.org" -> throw IOException("offline")
                    else -> response.body("""<a href="/ok.srt"><b>示例</b></a>""".toResponseBody()).build()
                }
            }
            val result = api.search(search)
            check(result is SourceResult.Success) { result }
            check(result.value.single().candidateId == "https://backup.example/ok.srt")
            val searches = requests.filter { it.url.encodedPath == "/s" }
            check(searches.map { it.url.host } == listOf("example.org", "backup.example"))
            check(searches.all { it.url.queryParameter("q") == query.keyword })
            check(mirrors.degraded(rule, states.value))
            requests.clear()
            check(api.search(search) is SourceResult.Success)
            check(requests.single().url.host == "backup.example")
        }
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

    fun bomlessUtf16DownloadsKeepOriginalBytesAndReuseOffline() = test { api ->
        val notes = "音乐歌词翻译测试".repeat(420)
        val text = "WEBVTT\n\nNOTE\n$notes\n\n00:01.000 --> 00:03.000\n早上好\n"
        for ((index, cs) in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE).withIndex()) {
            val bytes = text.toByteArray(cs)
            serveFile { bytes }
            val candidate = sample.copy(candidateId = cdn('A' + index, "vtt"), format = "vtt")
            val saved = (api.fetch(candidate, key) as SourceResult.Success).value
            check(saved.extension == "vtt" && saved.readBytes().contentEquals(bytes))
            check((api.fetch(candidate, key) as SourceResult.Success).value == saved)
            check(requests.size == index + 1)
        }
    }

    fun longSubtitleHeadersSurviveDownloadAndOfflineReuse() = test { api ->
        val text = "WEBVTT\n\nNOTE\n" + "Production note\n".repeat(9_000) +
            "\n00:01.000 --> 00:03.000\n片尾\n"
        serveFile { text.encodeToByteArray() }
        val sample = sample.copy(candidateId = cdn(ext = "vtt"), format = "vtt")
        val result = api.fetch(sample, key)
        check(result is SourceResult.Success) { "Long WebVTT download failed" }
        val file = result.value
        check(file.extension == "vtt" && file.readText() == text)
        check((api.fetch(sample, key) as SourceResult.Success).value == file && requests.size == 1)
    }

    fun emptyQueryAndRateLimitDoNotTriggerAdditionalRequests() = test { api ->
        check(api.search(query.copy(keyword = "  ")) is SourceResult.Failure)
        check(requests.isEmpty())
        respond = { _, response -> response.code(429).header("Retry-After", "60").build() }
        repeat(2) { check((api.search(query) as SourceResult.Failure).error is SourceError.RateLimited) }
        check(requests.size == 1)
    }

    fun forgetDuringSubtitleCommitDoesNotRecreateTaskFiles() = test { api ->
        serveFile { cue.encodeToByteArray() }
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
        respond = { _, response ->
            check(btSubtitleWrites.tryLock()) { "Network transfer blocked task cleanup" }
            try { forgotten = true } finally { btSubtitleWrites.unlock() }
            val body = cue
            response.body(body.toResponseBody()).build()
        }
        check(api.fetch(sample, "BT:removed:0") is SourceResult.Failure)
        check(forgotten && !target.exists() && requests.size == 1)
    }

    fun subtitleKeywordKeepsMovieNamesAndDropsPrivatePaths() {
        check(subtitleKeyword("/home/private/Metropolis.1927.1080p.BluRay.mkv") == "Metropolis 1927")
        check(subtitleKeyword("ABC-123 720p sample.mp4") == "ABC-123")
        check(subtitleKeyword("content://private/secret.mkv").isEmpty())
        check(!query.toString().contains(query.keyword))
    }

    fun numberedShowKeepsItsTitleForLocalAndTorrentSubtitleSearch() {
        val id = "private-task"
        val expected = torrentSubtitleKeyword("02.mkv", id, id, "Sample Show")
        check(expected == "Sample Show 02")
        for (name in listOf(
            "/private/Sample.Show.02.mkv", "Sample_Show_02.1080p.mp4", "Sample Show - 02.HEVC.mkv",
            "[Group] Sample Show 02 [1080p].mkv",
        )) {
            check(subtitleKeyword(name) == expected)
            check(torrentSubtitleKeyword(name, id, id, "Other Show") == expected)
        }
        check(subtitleRetryKeywords(expected) == listOf("Sample Show"))
        check(subtitleKeyword("Sample.Show.103.mkv") == "Sample Show 103")
        check(subtitleKeyword("剧".repeat(180) + " Show 02.mp4") == "剧".repeat(157) + " 02")
    }

    fun numberedShowDetectionKeepsExplicitAndStandaloneWorkCodes() {
        check(subtitleKeyword("ABC 123.mp4") == "ABC-123")
        check(subtitleKeyword("[Group] ABC_123.mp4") == "ABC-123")
        check(subtitleKeyword("Example.ABC-123.mp4") == "ABC-123")
        check(subtitleKeyword("Example.ABC123.mp4") == "ABC-123")
        check(subtitleKeyword("Example.FC2.PPV.123.mp4") == "FC2-PPV-123")
        check(subtitleKeyword("Example.1pondo-123456_001.mkv") == "1PONDO-123456_001")
        check(subtitleKeyword("Example.ABC-123.02.mkv") == "ABC-123")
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

    fun videoExtensionsDoNotLeakIntoEpisodeSearchOrRetry() {
        for (extension in videoExtensions) {
            val file = "02." + extension.uppercase()
            val local = "Sample.Show.[02].$extension"
            check(torrentSubtitleKeyword(file, file, "private-task", "Sample Show") == "Sample Show 02")
            check(subtitleKeyword(local) == "Sample Show 02")
            check(subtitleRetryKeywords(local) == listOf("Sample Show 02", "Sample Show"))
        }
        check(subtitleKeyword("Orbit.3gp.notes") == "Orbit 3gp notes")
        check(subtitleKeyword("Orbit.ogv.mkv") == "Orbit ogv")
        check(subtitleKeyword("content://private/02.3gp").isEmpty())
    }

    fun compoundReleaseTagsKeepTheEpisodeForSearchAndRetry() {
        for (tag in listOf("[WEB-DL 1080p]", "【蓝光 720p】", "[1080p x265]", "[HEVC_WEB-DL_2160p]")) {
            val title = "[Group] Sample Show [02] $tag"
            check(subtitleKeyword("/private/$title.mkv") == "Sample Show 02")
            check(torrentSubtitleKeyword("[02] $tag.mp4", "task", "task", "Sample Show") == "Sample Show 02")
            check(subtitleRetryKeywords(title).take(2) == listOf("Sample Show 02", "Sample Show"))
        }
    }

    fun bareTorrentEpisodesIgnoreReleaseTagsInFilesAndTitles() {
        val card = "[Group] Sample Show [WEB-DL 1080p]"
        for (episode in listOf("02", "S01E02", "EP02", "第02集")) {
            for (file in listOf("$episode [WEB-DL 1080p].mp4", "【发布组】${episode}【蓝光 720p】.mkv")) {
                for (display in listOf(file, "task-id", "Other Show 01 [1080p]", "[Group] Sample Show $episode [HEVC]")) {
                    val keyword = torrentSubtitleKeyword(file, display, "task-id", card)
                    check(keyword == "Sample Show $episode")
                    check(subtitleRetryKeywords(keyword) == listOf("Sample Show"))
                }
            }
        }
    }

    fun taggedTorrentEpisodesKeepAmbiguityAndPrivateTitlesOutOfSearch() {
        fun query(file: String) = torrentSubtitleKeyword(file, "task-id", "task-id", "Sample Show")
        for (file in listOf(
            "02 [03] [1080p].mkv", "02 [ABC-123] [1080p].mkv", "02 [ABC-123 DEF-456] [HEVC].mkv",
            "02 [01][03] [720p].mkv", "720 [HEVC].mp4", "02 Trailer [1080p].mkv",
            "【剧名】02.mkv", "[Orbit] 02.mp4", "02 [Director's Cut].mkv", "02 [2024].mp4",
        )) {
            check(query(file) == subtitleKeyword(file))
        }
        val file = "02 [1080p].mkv"
        for (card in listOf("task-id", "BT:TASK-ID:1", "content://private/secret", "magnet:?xt=example")) {
            check(torrentSubtitleKeyword(file, file, "task-id", card) == subtitleKeyword(file))
        }
    }

    fun codecSuffixesKeepEpisodeSearchAndRetryConsistent() {
        for (episode in listOf("02", "S01E02", "EP02", "第02集")) {
            val expected = "Sample Show $episode"
            for (label in listOf(episode, "[$episode]", "【$episode】")) {
                for (suffix in listOf(".HEVC", "_avC", ".AV1_10bit", " HEVC 10bit", ".HEVC.1080p", ".HDR10+.hevc")) {
                    val file = "$label$suffix.3gp"
                    val title = "Sample Show_$file"
                    check(torrentSubtitleKeyword(file, file, "private-id", "Sample Show") == expected) { file }
                    check(subtitleKeyword(title) == expected) { title }
                    check(subtitleRetryKeywords(title) == listOf(expected, "Sample Show")) { title }
                }
            }
        }
        check(subtitleRetryKeywords("Sample_Show_02_1080p.mkv") == listOf("Sample Show 02", "Sample Show"))
        check(torrentSubtitleKeyword("02.HEVC.mp4", "Other Show 01.AVC", "task", "Sample Show") == "Sample Show 02")
    }

    fun torrentSeasonTitlesKeepTheShowAndThePlayingEpisode() {
        for (title in listOf("Sample.Show.Season.01", "Sample_Show_S1", "[Group] Sample Show Season 1 [1080p]")) {
            for (file in listOf("02.mp4", "[E02].mkv", "EP2.3gp", "【第02话】.HEVC.mp4", "S01.E02.mkv")) {
                val keyword = torrentSubtitleKeyword(file, file, "private-id", title)
                check(keyword == "Sample Show S01E02")
                check(subtitleRetryKeywords(keyword) == listOf("Sample Show"))
            }
        }
        check(torrentSubtitleKeyword("01.mp4", "Orbit Season 01", "id", null) == "Orbit S01E01")
        check(torrentSubtitleKeyword("103.mkv", "id", "id", "剧名 S12") == "剧名 S12E103")
    }

    fun torrentSeasonTitlesRejectConflictsAndPrivateNames() {
        fun query(file: String, title: String, card: String? = null) =
            torrentSubtitleKeyword(file, title, "private-id", card)
        check(query("S02E03.mkv", "Other Season 01", "Sample Show S2") == "Sample Show S02E03")
        check(query("S02E03.mkv", "Other S01") == "S02E03")
        check(query("02.mp4", "Season 01", "S01") == "02")
        check(query("02.mp4", "BT:PRIVATE-ID Season 01", "content://private/Show S1") == "02")
        check(query("02.mp4", "Other Show 01", "Sample Show") == "Sample Show 02")
        check(query("ABC-123.mp4", "Sample Show S01") == "ABC-123")
        check(query("02.mp4", "剧".repeat(200) + " Season 1") == "剧".repeat(153) + " S01E02")
    }

    fun separatedSeasonAndEpisodeKeepTheShowForSearchAndRetry() {
        val expected = "Sample Show S01E02"
        for (label in listOf("S01.E02", "[S01_E02]", "【s01 e02】", "S01-E02")) {
            val file = "$label.HEVC.[1080p].3gp"
            val title = "Sample.Show.$file"
            check(subtitleKeyword(title) == expected)
            check(torrentSubtitleKeyword(file, file, "private-id", "Sample Show") == expected)
            check(subtitleRetryKeywords(title) == listOf(expected, "Sample Show"))
        }
        check(subtitleRetryKeywords(expected) == listOf("Sample Show"))
        check(subtitleKeyword("剧名.S1.E103.mp4") == "剧名 S1E103")
        check(torrentSubtitleKeyword("S01.E02.mp4", "Other S01 E01", "id", "Sample Show") == expected)
        check(torrentSubtitleKeyword("S01_E02.mp4", "Sample Show S01E02", "id", null) == expected)
    }

    fun separatedSeasonAndEpisodeRequireCompleteTokens() {
        check(subtitleKeyword("News1.E02.mkv") == "News1 E02")
        check(subtitleKeyword("S01.E02test.mp4") == "S01 E02test")
        check(subtitleKeyword("S01.E0201.mp4") == "S01 E0201")
        check(subtitleKeyword("S01.E02-E03.mp4") == "S01 E02-E03")
        check(subtitleKeyword("ABC-123.[S01.E02].mp4") == "ABC-123")
        check(subtitleKeyword("content://private/S01.E02.mp4").isEmpty())
    }

    fun mixedReleaseTagsKeepTheEpisodeForSearchAndRetry() {
        for (episode in listOf("02", "S01E02", "EP02", "第02集")) {
            val expected = "Sample Show $episode"
            for (label in listOf(episode, "[$episode]", "【$episode】")) {
                for (suffix in listOf(".HEVC.[1080p]", "_AV1_【蓝光 720p】_10bit", "_avC_【蓝光 720p】", " AVC [WEB-DL 1080p][HEVC]")) {
                    val file = "$label$suffix.mkv"
                    val title = "Sample Show $file"
                    check(torrentSubtitleKeyword(file, file, "private-id", "Sample Show") == expected) { file }
                    check(subtitleKeyword(title) == expected) { title }
                    check(subtitleRetryKeywords(title) == listOf(expected, "Sample Show")) { title }
                }
            }
        }
    }

    fun mixedReleaseTagsPreserveTitlesCodesAndAmbiguousEpisodes() {
        for (file in listOf("[Group] 02.HEVC.[1080p].mkv", "【发布组】02.AV1.【蓝光 720p】.mkv")) {
            check(torrentSubtitleKeyword(file, file, "private-id", "Sample Show") == "Sample Show 02")
        }
        check(subtitleKeyword("Studio HEVC [1080p].mkv") == "Studio HEVC [1080p]")
        check(subtitleKeyword("Show [02] HEVC Trailer [1080p].mkv") == "Show [02] HEVC Trailer [1080p]")
        check(subtitleKeyword("Show [02] HEVC [1080p ABC-123].mkv") == "ABC-123")
        check(subtitleKeyword("Show [02] [ABC-123] HEVC [1080p].mkv") == "ABC-123")
        for (label in listOf("480", "720", "02 [03]", "[02][03]", "02 [ABC-123]")) {
            val file = "$label.HEVC.[1080p].mkv"
            check(torrentSubtitleKeyword(file, file, "private-id", "Other Show") == subtitleKeyword(file)) { file }
        }
    }

    fun codecCleaningLeavesTitlesAndExplicitWorkCodesAlone() {
        check(subtitleRetryKeywords("Studio_AV1").isEmpty())
        for (value in listOf("480", "720")) {
            for (codec in listOf(".HEVC", "_avc", " AV1 10bit", ".hdr10+.HEVC")) {
                val file = "$value$codec.mkv"
                check(torrentSubtitleKeyword(file, file, "private-id", "Other Show") == subtitleKeyword(file))
            }
        }
        check(subtitleKeyword("HEVC [02].mkv") == "HEVC 02")
        check(subtitleKeyword("剧名 HEVC.mkv") == "剧名 HEVC")
        check(subtitleKeyword("剧名 [02] HEVC花絮.mkv") == "剧名 [02] HEVC花絮")
        check(subtitleKeyword("剧名 [02] 10bit Trailer.mkv") == "剧名 [02] 10bit Trailer")
        check(subtitleKeyword("剧名 [02] HEVC [ABC-123].mkv") == "ABC-123")
        check(subtitleKeyword("ABC_123.HEVC.mp4") == "ABC-123")
        check(subtitleKeyword("1pondo-123456_001.HEVC.mkv") == "1PONDO-123456_001")
        check(subtitleRetryKeywords("ABC_123") == workCodeQueries("ABC-123").take(3))
    }

    fun technicalSuffixOnlyCutsOutsideCompleteTags() {
        check(subtitleKeyword("[Group WEB-DL] Orbit [02] 1080p x265.mkv") == "Orbit 02")
        check(subtitleKeyword("Sample Show [02] [WEB-DL 1080p ABC-123].mp4") == "ABC-123")
        check(subtitleKeyword("Show [01][02] [BD 1080p].mkv") == "Show [01][02] [BD 1080p]")
        check(subtitleKeyword("Sample Show [02] 1080p [ABC-123].mp4") == "Sample Show 02")
    }

    fun bracketedEpisodesSurviveAutomaticSearchAndRetry() {
        for ((title, episode) in listOf(
            "[Group] Sample Show [02] [1080p]" to "02",
            "Sample.Show.[S01E02].720p" to "S01E02",
            "Sample_Show_【EP02】" to "EP02",
            "Sample Show - [103][HEVC]" to "103",
        )) {
            val expected = "Sample Show $episode"
            check(subtitleKeyword("/private/$title.mkv") == expected)
            check(torrentSubtitleKeyword("$title.mp4", "Other", "task", null) == expected)
            check(subtitleRetryKeywords(title).take(2) == listOf(expected, "Sample Show"))
        }
        check(subtitleKeyword("剧名【第02集】[1080p].mkv") == "剧名 第02集")
        check(subtitleKeyword("剧".repeat(180) + "[02].mkv") == "剧".repeat(157) + " 02")
    }

    fun retryOffersOneWordTitlesAfterEpisodeBracketsAreRemoved() {
        for (title in listOf("Orbit", "ABC")) {
            val raw = "[Group] $title [02] [1080p]"
            val query = subtitleKeyword("$raw.mkv")
            check(query == "$title 02")
            check(torrentSubtitleKeyword("【02】.mp4", "task", "task", title) == query)
            check(subtitleRetryKeywords(raw).take(2) == listOf(query, title))
            val retry = subtitleRetryKeywords(query)
            check(retry == listOf(title, "${title.uppercase()}-02", "${title.uppercase()}02"))
        }
    }

    fun retryNeverShortensExplicitCodesOrDiscLabelsToTheirPrefix() {
        for (key in listOf("ABC-123", "ABC123", "ABC_123", "ABC 720", "CD 02", "DISC 02", "PART 02",
            "FC2 PPV 123", "1PONDO 123456 001")) {
            val code = requireNotNull(normalizeWorkCode(key))
            check(subtitleRetryKeywords(key) == workCodeQueries(code).filter { it != key }.take(3))
        }
    }

    fun xunleiTriesTheOriginalEpisodeBeforeCodeVariants() = test { api ->
        respond = { _, response -> response.body(listing.toResponseBody()).build() }
        val result = api.search(SubtitleQuery("Orbit 02"))
        check(result is SourceResult.Success && result.value.single() == sample)
        check(requests.single().url.queryParameter("name") == "Orbit 02")
    }

    fun xunleiFallsBackToBothCodeFormsAfterAnEmptyEpisodeSearch() = test { api ->
        respond = { request, response ->
            val body = if (request.url.queryParameter("name") == "ABC123") listing else """{"code":0,"data":[]}"""
            response.body(body.toResponseBody()).build()
        }
        val result = api.search(SubtitleQuery("ABC 123"))
        check(result is SourceResult.Success && result.value.single() == sample)
        check(requests.map { it.url.queryParameter("name") } == listOf("ABC 123", "ABC-123", "ABC123"))
    }

    fun xunleiStopsAfterRateLimitingTheOriginalEpisode() = test { api ->
        respond = { _, response -> response.code(429).build() }
        val result = api.search(SubtitleQuery("Orbit 02"))
        check(result is SourceResult.Failure && result.error is SourceError.RateLimited)
        check(requests.single().url.queryParameter("name") == "Orbit 02")
    }

    fun bracketedTorrentEpisodesUseOnlyTheMatchingShowTitle() {
        fun query(display: String, card: String?) = torrentSubtitleKeyword("[02].mp4", display, "private-id", card)
        check(query("[02].mp4", "/private/Sample Show") == "Sample Show 02")
        check(query("Sample Show [02]", "Other") == "Sample Show 02")
        check(query("Other Show [01]", "Sample Show") == "Sample Show 02")
        check(query("BT:private-id:3", "magnet:?xt=example") == "02")
        check(query("content://private/show", "private-id") == "02")
    }

    fun releaseTagsAndExplicitCodesAreNotEpisodeNumbers() {
        check(subtitleKeyword("Sample Show [02] [ABC-123].mp4") == "ABC-123")
        check(subtitleKeyword("ABC-123 [02].mp4") == "ABC-123")
        check(subtitleKeyword("1PONDO-123456_001 [02].mp4") == "1PONDO-123456_001")
        check(subtitleKeyword("Sample Show [2024].mp4") == "Sample Show [2024]")
        check(subtitleKeyword("Sample Show [720].mp4") == "Sample Show [720]")
        check(subtitleKeyword("Sample Show [02] Trailer.mp4") == "Sample Show [02] Trailer")
        check(subtitleKeyword("Sample Show [01][02].mp4") == "Sample Show [01][02]")
        check(subtitleKeyword("https://example.org/Show[02].mp4").isEmpty())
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
        check(subtitleKeyword("Movie.HDR10.mkv") == "Movie")
        check(subtitleKeyword("Sample_Movie_[HDR10+].1080p.mp4") == "Sample Movie")
        check(subtitleKeyword("Sample Movie CD02.mkv") == "Sample Movie CD02")
        check(subtitleKeyword("1pondo-123456_001 [CD02].mkv") == "1PONDO-123456_001")
        check(subtitleKeyword("abc123.HDR10+.HEVC.mkv") == "ABC-123")
        check(subtitleKeyword("ABC-123 HDR10 DEF-456.mkv") == "ABC-123 HDR10 DEF-456")
        check(subtitleKeyword("CD02.mkv") == "CD-02")
        check(subtitleKeyword("Example.Show.Episode.12.1080p.mp4") == "Example Show Episode 12")
        check(subtitleKeyword("示例剧集_EP03_720p.mkv") == "示例剧集 EP03")
        check(subtitleKeyword("/private/Sample.Movie.Part.02.2024.1080p.mkv") == "Sample Movie Part 02 2024")
        check(subtitleKeyword("Classic Film Disc 01.mkv") == "Classic Film Disc 01")
        check(subtitleKeyword("Show.S01E02.720p.mkv") == "Show S01E02")
        check(subtitleKeyword("ep02.mkv") == "EP-02")
        check(subtitleKeyword("Example.ABC-123.1080p.mp4") == "ABC-123")
    }

    fun subtitleKeywordKeepsMultipartCodesDistinct() {
        check(subtitleKeyword("1pondo-123456 - 001.mkv") == "1PONDO-123456_001")
        check(subtitleKeyword("1pondo-123456_ 002.1080p.mp4") == "1PONDO-123456_002")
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
        serveFile { bytes }
        val file = (api.fetch(sample, key) as SourceResult.Success).value
        check(file.extension == "zip" && file.readBytes().contentEquals(bytes))
        val selected = file.inputStream().use { SubtitleCharsetHelper().readSource(it, file.name, false) }
        check(selected.name == "movie.srt" && selected.bytes.decodeToString() == cue)
    }
}
