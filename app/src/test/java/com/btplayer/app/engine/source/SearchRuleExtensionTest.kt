package com.btplayer.app.engine.source

import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

class SearchRuleExtensionTest {
    private val engine = RuleEngine()
    private val hash = "a".repeat(40)
    private val uri = "magnet:?xt=urn:btih:$hash"
    private val site = "https://search.example/".toHttpUrl()

    private fun fixture(endpoint: String): RuleV1 = RuleCodec.decode("""
        {
            "schema":1, "sourceId":"test/magnet", "revision":"1", "name":"Test",
            "origin":{"repo":"https://search.example/","commit":"$hash","license":"test"},
            "kinds":["magnet"], "domains":{"candidates":["$site"]}, "access":{"html":["OKHTTP"]},
            "endpoints":{"search":{"path":"/search","list":"rows",$endpoint}},
            "lists":{"rows":{"item":"item","fields":{"title":"title","uri":{"sel":"enclosure","attr":"url"}}}}
        }
    """.trimIndent().encodeToByteArray())

    private fun fixtureRule(name: String): RuleV1 {
        val path = if (name == "jackett-sukebeinyaasi") "src/main/assets/rules/builtin/$name.json"
        else "src/test/resources/legacy-rules/$name.json"
        return RuleCodec.decode(listOf(File("app/$path"), File(path)).first(File::isFile).readBytes())
    }

    private fun results(rule: RuleV1, payload: String): RuleListExtraction =
        (engine.extractList(payload, rule, "search", rule.domains.candidates.first().toHttpUrl())
            as SourceResult.Success).value

    // No HTTP exchanged. Record each outbound attempt, including manual redirects.
    private fun network(responder: (Request, Response.Builder) -> Response): NetworkStack {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            responder(request, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("test").body("".toResponseBody()))
        }.build()
        clients += client
        return NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
    }

    private val clients = mutableListOf<OkHttpClient>()
    private fun checkWithNetwork(block: suspend () -> Unit) = runBlocking {
        try {
            block()
        } finally {
            for (client in clients) {
                client.dispatcher.executorService.shutdownNow()
                client.connectionPool.evictAll()
            }
            clients.clear()
        }
    }

    fun postBodiesAndPagingAreBounded() = checkWithNetwork {
        val spec = """"method":"POST_JSON","body":{"q":"{query}","f":"{offset}","s":"{limit}","flag":true},"pageSize":30"""
        val query = "测试\"&x=1+{page}"
        val values = mapOf("query" to query, "page" to "3")
        val requests = mutableListOf<Request>()
        var newLocation = "/moved"
        var redirect = 307
        val network = network { request, response ->
            requests.add(request)
            if (request.url.encodedPath == "/search") response.code(redirect).header("Location", newLocation)
            response.build()
        }
        val rule = fixture(spec)
        val url = engine.endpointUrl(rule, "search", site, values)
        check(engine.requestList(network, rule, "search", url, values) is SourceResult.Success)
        check(requests.map { it.method } == listOf("POST", "POST"))
        val post = requireNotNull(requests.last().body)
        check(post.contentType()?.subtype == "json")
        val fields = Json.parseToJsonElement(Buffer().also { post.writeTo(it) }.readUtf8()).jsonObject
        check(fields["q"] == JsonPrimitive(query) && fields["f"] == JsonPrimitive(60))
        check(fields["s"] == JsonPrimitive(30) && fields["flag"] == JsonPrimitive(true))
        redirect = 303
        val form = fixture(spec.replace("POST_JSON", "POST_FORM"))
        check(engine.requestList(network, form, "search", url, values) is SourceResult.Success)
        check((requests[2].body as FormBody).value(0) == query)
        check(requests.last().method == "GET" && requests.last().body == null)
        newLocation = "https://search.example:8443/moved"
        redirect = 308
        check(engine.requestList(network, rule, "search", url, values) is SourceResult.Failure)
        check(requests.size == 5)
        for (bad in listOf(spec.replace("POST_JSON", "GET"), spec.replace("{query}", "{cookie}"),
            spec.replace("30", "501"), spec.replace("true", "null"))) {
            check(runCatching { fixture(bad) }.exceptionOrNull() is RuleInvalid)
        }
    }

    fun xmlAndRssPreserveFieldStructure() {
        val item = """<item><title><![CDATA[Linux & More]]></title><enclosure url="$uri"/></item>"""
        for (format in listOf("xml", "rss")) {
            val rule = fixture(""""format":"$format"""")
            val body = "<rss><channel>$item</channel></rss>"
            val hit = results(rule, body).magnets.single()
            check(hit.title == "Linux & More" && hit.infoHash == hash.uppercase())
            val bad = engine.extractList("<!DOCTYPE rss>$body", rule, "search", site)
            check(bad is SourceResult.Failure && bad.error is SourceError.RuleBroken)
        }
    }

    fun lazyDetailsStayOnOrigin() = checkWithNetwork {
        val rule = fixtureRule("jackett-1337x")
        fun row(path: String) = """<tr><td class="coll-1"><a href="$path">Ubuntu</a></td></tr>"""
        val table = "<table>" + row("/torrent/1/#x") + row("/torrent/2/") + "</table>"
        var calls = 0
        val network = network { request, response ->
            calls++
            if (request.url.encodedPath.endsWith("2/")) {
                response.code(302).header("Location", "https://1337x.to:444/path")
            } else response.body("""<ul><li><a href="$uri">Get</a></li></ul>""".toResponseBody())
            response.build()
        }
        val candidates = results(rule, table).magnets
        check(calls == 0 && candidates.size == 2 && candidates.all { it.uri.isEmpty() })
        val first = candidates.first()
        check(first.detailUrl == "https://1337x.to/torrent/1/")
        val hit = (engine.resolveMagnet(network, rule, first) as SourceResult.Success).value
        check(hit.uri == uri && hit.infoHash == hash.uppercase() && hit.detailUrl == null && calls == 1)
        check(engine.resolveMagnet(network, rule, candidates.last()) is SourceResult.Failure)
        for (invalid in listOf("https://another.example/", "https://1337x.to:555/", "https://127.0.0.1/")) {
            check(engine.resolveMagnet(network, rule, first.copy(detailUrl = invalid)) is SourceResult.Failure)
        }
        check(calls == 2)
    }

    fun newSearchSourcesExtractExpectedFields() {
        val api = fixtureRule("btplayer-knaben")
        val url = engine.endpointUrl(api, "search", api.domains.candidates.single().toHttpUrl(),
            mapOf("query" to "A+B", "page" to "3"))
        check(url.queryParameter("f") == "60" && url.queryParameter("q") == "A+B")
        val json = """{"hits":[{"bytes":123,"title":"Linux","hash":"$hash","seeders":2,
            "trackerId":"nyaasi","lastSeen":"2025-10-24T12:00:00Z"}]}"""
        val knaben = results(api, json).magnets.single()
        check(knaben.seeders == 2 && knaben.infoHash == hash.uppercase() && knaben.sizeBytes == 123L)
        check(knaben.upstream == "nyaasi" && knaben.lastSeenDay == magnetEpochDay("2025-10-24"))
        val nyaa = """<table><tr class="default"><td></td><td><a>Linux</a></td><td><a href="$uri"></a></td>
            </tr></table><ul class="pagination"><li class="next"><a href="?p=2">Next</a></li></ul>"""
        for (name in listOf("jackett-nyaasi", "jackett-sukebeinyaasi")) {
            val page = results(fixtureRule(name), nyaa)
            check(page.feed.hasMore && page.magnets.single().title == "Linux")
        }
        val dmhy = """<table><tr><td><a href="/topics/view/1">中文</a><a href="$uri"></a></td></tr></table>
            <a href="/topics/list/page/2">下一頁</a>"""
        val page = results(fixtureRule("jackett-dmhy"), dmhy)
        check(page.feed.hasMore && page.magnets.single().title == "中文")
        val mikan = """<table class="table-striped"><tr><td><a href="/Home/Episode/1">Linux</a>
            <a data-clipboard-text="$uri"></a></td></tr></table>"""
        check(results(fixtureRule("jackett-mikan"), mikan).magnets.single().uri == uri)
        val club = """<div class="browsetableinside"><ul><li></li><li>
            <a href="/torrents/details/1">ABC-123</a></li></ul></div>"""
        check(results(fixtureRule("jackett-xxxclub"), club).magnets.single().detailUrl != null)
    }
}
