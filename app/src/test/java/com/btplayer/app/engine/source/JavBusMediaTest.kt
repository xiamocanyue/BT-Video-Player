package com.btplayer.app.engine.source

import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.data.db.SourceRuleRepository
import com.btplayer.app.domain.MediaDetail
import com.btplayer.app.domain.ProfileResult
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.search.DiscoverPageState
import com.btplayer.app.ui.search.SearchViewMode
import com.btplayer.app.ui.search.searchView
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class JavBusMediaTest {
    private val assets = listOf(File("app/src/main/assets/rules"), File("src/main/assets/rules")).first { it.isDirectory }
    private val file = assets.resolve("builtin/btplayer-javbus.json")
    private val origin = "https://www.javbus.com/"
    private val listing = """
        <a class="movie-box" href="/ABC-1234"><img title="Other"><div class="photo-info"><date>ABC-1234</date></div></a>
        <a class="movie-box" href="/ABC-123"><img src="/pics/s.jpg" title="Demo">
          <div class="photo-info"><date>ABC-123</date> / <date>2026-02-03</date></div></a>
        <a id="next" href="/search/demo/2">Next</a>
    """.trimIndent()
    private val detail = """
        <a class="bigImage" href="/pics/l.jpg"><img title="Demo"></a>
        <div class="info">
          <p><span class="header">番号</span><span style="color:red">ABC-123</span></p>
          <p><span class="header">发行日期</span> 2026-02-03</p>
        </div>
        <div class="star-name"><a href="https://www.javbus.com/star/abc">Alice</a></div>
        <div class="star-name"><a href="/star/def">Bob</a></div>
        <div class="star-name">Guest</div>
    """.trimIndent()

    fun javBusMagnetsUseExactCodesAndRespectTheBuiltinSwitch() = runBlocking {
        val id = "btplayer/javbus"
        val calls = CopyOnWriteArrayList<String>()
        val hash = "1234567890abcdef".repeat(2) + "12345678"
        val script = "<script>var gid = 12345678901; var uc = 0; var img = '/pics/cover/demo_b.jpg';</script>"
        fun row(code: String, key: String) = """
            <tr><td><a href="magnet:?xt=urn:btih:$key&amp;dn=demo">$code demo</a></td>
            <td><a>1.5 GB</a></td><td><a>2026-03-04</a></td></tr>
        """.trimIndent()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            check(url.isHttps && url.host == "www.javbus.com")
            calls += url.encodedPath
            val data = when (url.encodedPath) {
                "/ABC-123" -> detail + script
                "/ajax/uncledatoolsbyajax.php" -> {
                    assertEquals(origin + "ABC-123", request.header("Referer"))
                    assertEquals("12345678901", url.queryParameter("gid"))
                    assertEquals("/pics/cover/demo_b.jpg", url.queryParameter("img"))
                    assertEquals("0", url.queryParameter("uc"))
                    row("ABC-1234", "2".repeat(40)) + row("ABC-123", "0".repeat(40)) +
                        row("abc123", hash) + row("ABC-123", hash.uppercase())
                }
                else -> error("Unexpected lookup")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(data.toResponseBody()).build()
        }.build()
        withMediaCatalog(client, listOf(file)) { api, catalog ->
            check(api.searchMagnets("plain text").last().totalSources == 0)
            check(api.searchMagnets("ABC-123", literal = true).last().totalSources == 0)
            check(api.searchMagnets("ABC-123 demo").last().totalSources == 0)
            check(calls.isEmpty())
            val found = api.magnetsForCode("abc123").last()
            check(found.complete && found.totalSources == 1 && found.completedSources == 1)
            val magnet = found.magnets.single()
            assertEquals(hash.uppercase(), magnet.infoHash)
            assertEquals(1_500_000_000L, magnet.sizeBytes)
            assertEquals("2026-03-04", magnet.date)
            assertEquals(setOf(id), magnet.sourceIds)
            check(api.magnetsForCode("ABC-123").last() == found && calls.size == 2)
            val media = MediaDetail(id, "/ABC-123", "Demo", "ABC-123")
            val direct = api.magnetsFor(media).last()
            check(direct.totalSources == 1 && direct.magnets == found.magnets)
            check(catalog.setEnabled(id, false) is SourceResult.Success)
            check(api.magnetsForCode("ABC-123").last().magnets.isEmpty())
            check(api.retryMagnets(media, id) is SourceResult.Failure)
            check(calls.size == 4)
        }
        check(!usesJavBusMagnets(id, SourceOriginKind.SUBSCRIPTION))
    }

    fun javBusRejectsUnrelatedDetailsAndRetriesOnlyFailedRows() = runBlocking {
        val id = "btplayer/javbus"
        var html = detail.replace("ABC-123", "ABC-1234")
        var ajax = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val listing = request.url.encodedPath == "/ajax/uncledatoolsbyajax.php"
            if (listing) ajax++ else check(request.url.encodedPath == "/ABC-123")
            val data = if (listing) """
                <tr><td><a href="magnet:?xt=urn:btih:${"9".repeat(40)}">ABC-123</a></td>
                <td>1 GB</td><td>0000-00-00</td></tr>
            """.trimIndent() else html
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (listing && ajax == 1) 503 else 200)
                .message("fixture").body(data.toResponseBody()).build()
        }.build()
        withMediaCatalog(client, listOf(file)) { api, _ ->
            check(api.magnetsForCode("ABC-123").last().magnets.isEmpty())
            html = detail + "<script>var gid=123;var uc=1;var img='https://invalid.example/';</script>"
            check(id in api.magnetsForCode("ABC-123").last().errors)
            check(ajax == 0)
            html = detail + "<script>var gid=123;var uc=1;var img='/pics/cover/sample.jpg';</script>"
            val failed = api.magnetsForCode("ABC-123").last()
            check(failed.failed.keys == setOf(id) && ajax == 1)
            val retry = api.searchMagnets("ABC-123", failed.failed).last()
            val item = retry.magnets.single()
            check(item.code == "ABC-123" && ajax == 2)
            check(item.date == null && item.epochDay == null)
        }
    }

    fun keywordPagesUseSameSiteDetailsAndClickableActors() {
        val rule = RuleCodec.decode(file.readBytes())
        val engine = RuleEngine()
        val url = engine.endpointUrl(rule, "search", origin.toHttpUrl(), mapOf("query" to "示例 + &?", "page" to "2"))
        assertEquals(listOf("search", "示例 + &?", "2"), url.pathSegments)
        assertEquals(origin, engine.headers(rule, url)["Referer"])
        val input = listing + listing.replace("href=\"/", "href=\"https://another.example/")
        val feed = (engine.extractList(input, rule, "search", url) as SourceResult.Success).value.feed
        assertEquals(listOf("ABC-1234", "ABC-123"), feed.items.map { it.code })
        check(feed.hasMore && rule.capabilities().actorWorks && !rule.capabilities().magnetSearch)
        val item = feed.items.last()
        assertEquals(origin + "pics/s.jpg", item.cover?.url)
        val target = engine.endpointUrl(rule, "detail", url, mapOf("mediaId" to item.stableMediaId))
        assertEquals(origin + "ABC-123", target.toString())
        val info = (engine.extractDetail(detail, rule, target, item.stableMediaId) as SourceResult.Success).value
        assertEquals("Demo", info.title)
        assertEquals("2026-02-03", info.releaseDate)
        assertEquals(origin + "pics/l.jpg", info.coverRef?.url)
        assertEquals(listOf("Alice", "Bob", "Guest"), info.actorNames)
        assertEquals(listOf("abc", "def"), info.actors.map { it.actorKey })
        val actor = engine.endpointUrl(rule, "actorWorks", url, mapOf("page" to "3", "actorKey" to "def"))
        assertEquals(origin + "star/def/3", actor.toString())
        val page = DiscoverPageState(items = feed.items)
        assertEquals(SearchViewMode.MEDIA, page.searchView(null, false, true, true))
        assertEquals(SearchViewMode.AGGREGATE, page.searchView(null, true, true, true))
        assertEquals(SearchViewMode.AGGREGATE, page.searchView(SearchViewMode.AGGREGATE, false, true, true))
        assertEquals(SearchViewMode.AGGREGATE, page.searchView(SearchViewMode.MEDIA, false, false, true))
        assertEquals(SearchViewMode.WEB_DIRECT, page.searchView(SearchViewMode.WEB_DIRECT, false, true, true))
        assertEquals(SearchViewMode.AGGREGATE, DiscoverPageState().searchView(null, false, true, true))
    }

    fun exactProfileRejectsWrongOrMissingCodesAndHonorsDisabledSources() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        var response = detail.replace("ABC-123", "ABC-1234")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            calls += path
            val data = when (path) {
                "/search/ABC-123/1", "/star/abc/1" -> listing
                "/ABC-123" -> response
                else -> error("Unexpected media request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(data.toResponseBody()).build()
        }.build()
        withMediaCatalog(client, listOf(file)) { api, catalog ->
            assertEquals(ProfileResult.Missing, api.profileFor("abc123").last())
            response = detail.replace("ABC-123", "")
            assertEquals(ProfileResult.Missing, api.profileFor("ABC-123").last())
            response = detail
            val found = api.profileFor("ABC-123").last() as ProfileResult.Found
            check(found.complete && found.media.code == "ABC-123")
            assertEquals(found, api.profileFor("abc123").last())
            assertEquals(List(3) { listOf("/search/ABC-123/1", "/ABC-123") }.flatten(), calls.toList())
            val actor = found.media.actors.first()
            assertEquals(2, api.actorWorks(actor.sourceId, actor.actorKey, 1).last().items.size)
            check(catalog.setEnabled(found.media.sourceId, false) is SourceResult.Success)
            assertEquals(ProfileResult.Missing, api.profileFor("abc123").last())
            assertEquals(7, calls.size)
        }
    }

    fun regeneratingMagnetRulesKeepsMediaAttribution() {
        val index = Files.createTempFile("source-licenses", ".json").toFile()
        try {
            val original = assets.resolve("licenses/index.json").readText()
            index.writeText(original)
            repeat(2) { updateJackettLicenseIndex(index) }
            assertEquals(original.trim(), index.readText().trim())
        } finally {
            Files.deleteIfExists(index.toPath())
        }
    }
}

internal suspend fun withMediaCatalog(
    client: OkHttpClient,
    files: List<File>,
    test: suspend (DiscoverService, SourceCatalog) -> Unit,
) {
    val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
    val mirrors = SourceMirrors(network, object : MirrorStore {
        override val states = MutableStateFlow<Map<String, MirrorState>>(emptyMap())
        override suspend fun save(key: String, value: MirrorState) { states.value += key to value }
    })
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pins = object : SubscriptionPins {
        override val values = flowOf(emptyMap<String, String>())
        override suspend fun set(key: String, expected: String?, value: String) = error("Unexpected pin update")
    }
    try {
        val repository = SourceRuleRepository(TestSourceRuleDao()) { it() }
        val catalog = SourceCatalog(repository, network, pins, scope, mirrors) {
            val rules = files.associateBy { it.name }
            BuiltinRulesLoader.load(rules.keys) { rules.getValue(it).inputStream() }
        }
        test(DiscoverService(catalog, network, mirrors), catalog)
    } finally {
        scope.cancel()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }
}
