package com.btplayer.app.engine.source

import com.btplayer.app.core.network.withSourceHttpFixture
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl.Companion.toHttpUrl

private val site = "https://media.example/".toHttpUrl()

class RuleEngineTest {
    fun rejectsMissingRuleFieldsAndOversizedInput() {
        assertThrows<RuleInvalid> { RuleCodec.decode("""{"schema":1}""".toByteArray()) }
        assertThrows<RuleInvalid> { readRuleBytes(ByteArrayInputStream(ByteArray(MAX_RULE_BYTES + 1))) }
    }

    fun rejectsInvalidSourceNamespace() {
        listOf("single", "site/a/other", "site/../a", "Site/a").forEach { invalid ->
            assertThrows<RuleInvalid> { parseRule(defaultRule.replace("media.example/sample", invalid)) }
        }
    }

    fun rejectsOversizedRegexAndCssRegexBypasses() {
        val tooLong = defaultRule.replace("ID_CAPTURE", "a".repeat(513))
        assertThrows<RuleInvalid> { parseRule(tooLong) }
        assertThrows<RuleInvalid> { parseRule(defaultRule.replace("article.entry", "article:matches(a)")) }
        assertThrows<RuleInvalid> { parseRule(defaultRule.replace("article.entry", "article[title~=a]")) }
    }

    fun rejectsIllegalTemplatesAndEncodesValues() {
        assertThrows<RuleInvalid> { parseRule(defaultRule.replace("{query}", "{cookie}")) }
        assertThrows<RuleInvalid> { parseRule(defaultRule.replace("/search?q={query}", "//private.example/{query}")) }
        val got = RuleEngine().endpointUrl(parseRule(defaultRule), "search", site, mapOf("query" to "林 /?#&%+"))
        assertEquals("%E6%9E%97%20%2F%3F%23%26%25%2B", got.encodedQuery?.substringAfter("q="))
        assertEquals(site.host, got.host)
    }

    fun extractsHtmlListUsingCssAndXpathAndKeepsUnknownHints() {
        val rule = parseRule(defaultRule)
        val list = value(RuleEngine().extractList(listHtml, rule, "search", site)).feed
        assertEquals(listOf("1", "2"), list.items.map { it.stableMediaId })
        assertEquals("First", list.items.first().title)
        assertEquals("https://media.example/first.jpg", list.items.first().cover?.url)
        assertEquals(3, list.items.first().availability.magnetCount)
        assertEquals(null, list.items[1].availability.magnetCount)
        check(list.hasMore)
    }

    fun extractsDetailActorsAndMagnets() {
        val media = value(RuleEngine().extractDetail(detailHtml, parseRule(defaultRule), site, "1"))
        assertEquals("First", media.title)
        assertEquals("ABC-123", media.code)
        assertEquals(listOf("Lin"), media.actorNames)
        assertEquals("lin", media.actors.single().actorKey)
        val candidate = media.magnets.single()
        assertEquals("A".repeat(40), candidate.infoHash)
        assertEquals(1_610_612_736L, candidate.sizeBytes)
        assertEquals(magnetEpochDay("2026-1-5"), candidate.epochDay)
        assertEquals(listOf("HD"), candidate.tags)
        assertEquals(12, candidate.seeders)
    }

    fun extractsJsonMagnetRowsAndActorsByEndpoint() {
        val rule = parseRule(magnetRule)
        val engine = RuleEngine()
        val hash = "B".repeat(40)
        val input = """{"data":{"list":[{"name":"Sample","code":"X-12","hash":"$hash","seeds":5}],"more":true}}"""
        val page = value(engine.extractList(input, rule, "search", site))
        check(page.feed.items.isEmpty() && page.feed.hasMore)
        assertEquals("X-12", page.magnets.single().code)
        assertEquals(hash, page.magnets.single().infoHash)
        assertEquals(5, page.magnets.single().seeders)
        check(rule.capabilities().actorSearch && rule.capabilities().magnetSearch)
        val actorInput = """{"actors":[{"id":"abc","name":"Lin","avatar":"/avatar.webp"}]}"""
        val actor = value(engine.extractList(actorInput, rule, "actorSearch", site)).feed.actors.single()
        assertEquals("abc", actor.actorKey)
        assertEquals("https://media.example/avatar.webp", actor.avatar?.url)
    }

    fun additionalRequestsEncodeExtractedValuesAndRejectForeignHosts() {
        val spec = """
            "requests":[{"name":"ajax","path":"/more?v={token}","variables":{"token":{"sel":"meta","attr":"content"}}}],
        """.trimIndent()
        val rule = parseRule(defaultRule.replace("DETAIL_REQUESTS", spec).replace("MAGNET_FROM", """"from":"ajax","""))
        val engine = RuleEngine()
        val request = value(engine.additionalRequests("<meta content='a&amp;b'>", rule, site, emptyMap())).single()
        assertEquals("https://media.example/more?v=a%26b", request.url.toString())
        check(engine.additionalRequests("<meta content=x>", rule, "https://other.example/".toHttpUrl(), emptyMap())
            is SourceResult.Failure)
        val detail = value(engine.extractDetail(detailHtml, rule, site, "1",
            mapOf("ajax" to RuleResponseDocument(detailHtml, request.url))))
        assertEquals(1, detail.magnets.size)
        val bad = spec.replace("/more?v=", "//other.example/?v=")
        assertThrows<RuleInvalid> { parseRule(defaultRule.replace("DETAIL_REQUESTS", bad)) }
        val tooMany = """"requests":[{"name":"a","path":"/a"},{"name":"b","path":"/b"},{"name":"c","path":"/c"}],"""
        assertThrows<RuleInvalid> { parseRule(defaultRule.replace("DETAIL_REQUESTS", tooMany)) }
    }

    fun regexDeadlineMapsToRuleBroken() {
        val elapsed = AtomicLong()
        val engine = RuleEngine(regex = RuleRegex { elapsed.getAndAdd(201_000_000) })
        val outcome = engine.extractList(listHtml, parseRule(defaultRule), "search", site)
        val failure = (outcome as SourceResult.Failure).error as SourceError.RuleBroken
        assertEquals("规则正则超时", failure.detail)
    }

    fun sharedRegexBudgetRejectsManyRowsAndFields() {
        val elapsed = AtomicLong()
        val engine = RuleEngine(regex = RuleRegex { elapsed.getAndAdd(2_000_000) })
        val rule = parseRule(defaultRule.replace(""" "title":{"xpath":".//a","text":true} """.trim(),
            """ "title":{"xpath":".//a","regex":"(First)"} """.trim()))
        val row = """<article class="entry"><a data-id="id:1">First</a></article>"""
        check(engine.extractList(row, rule, "search", site) is SourceResult.Success)
        val result = engine.extractList(row.repeat(200), rule, "search", site) as SourceResult.Failure
        val error = result.error as SourceError.RuleBroken
        assertEquals("规则抽取总耗时超限", error.detail)
        check(engine.extractList(row, rule, "search", site) is SourceResult.Success)
    }

    fun detailDecodesGbkAndPreservesRuleUserAgent() = runBlocking {
        val headers = AtomicReference<List<String?>>()
        withSourceHttpFixture({ exchange ->
            headers.set(listOf("User-Agent", "Accept", "Accept-Language").map(exchange.requestHeaders::get))
            exchange.responseHeaders.set("Content-Type", "text/html")
            exchange.send(200, "<meta charset=GBK><h1>中文资料</h1>".toByteArray(charset("GBK")))
        }) { network, origin, _, _ ->
            val rule = httpDetailRule(origin, """"headers":{"userAgent":"Fixture UA"},""")
            val media = value(RuleEngine(network).fetchDetail(rule, "$origin/view/1".toHttpUrl(), "1"))
            assertEquals("中文资料", media.title)
            assertEquals("Fixture UA", headers.get()[0])
            check(headers.get().drop(1).all { !it.isNullOrBlank() })
        }
    }

    fun detailDoesNotParseTruncatedPrimaryOrAuxiliaryPages() = runBlocking {
        val primary = "<h1>Complete-looking title</h1>".encodeToByteArray()
        val limited = ByteArray(MAX_RULE_DOCUMENT_BYTES) { ' '.code.toByte() }.apply { primary.copyInto(this) }
        withSourceHttpFixture({ exchange ->
            exchange.send(200, if (exchange.requestURI.path == "/view/primary" ||
                exchange.requestURI.path == "/aux") limited else primary)
        }) { network, origin, _, _ ->
            val engine = RuleEngine(network)
            val primaryRule = httpDetailRule(origin)
            val auxRule = httpDetailRule(origin, requests =
                """"requests":[{"name":"extra","path":"/aux"}],""")
            val first = engine.fetchDetail(primaryRule, "$origin/view/primary".toHttpUrl(), "primary")
            val second = engine.fetchDetail(auxRule, "$origin/view/other".toHttpUrl(), "other")
            listOf(first, second).forEach { result ->
                val error = (result as SourceResult.Failure).error as SourceError.RuleBroken
                check("结果不完整" in error.detail)
            }
        }
    }

    fun rejectsApibayPlaceholderAndZeroInfoHashes() {
        val name = "jackett-thepiratebay.json"
        val asset = listOf(File("app/src/test/resources/legacy-rules/$name"), File("src/test/resources/legacy-rules/$name"))
            .first { it.isFile }
        val rule = RuleCodec.decode(asset.readBytes())
        val zero = "0".repeat(40)
        val real = "a".repeat(40)
        val apibay = """
            [
                {"name":"No results returned","info_hash":"$zero","seeders":"0","size":"0"},
                {"name":"ABC-123 placeholder","info_hash":"$zero","seeders":"0","size":"0"},
                {"name":"ABC-123 valid","info_hash":"$real","seeders":"8","size":"12"}
            ]
        """.trimIndent()
        val page = value(RuleEngine().extractList(apibay, rule, "search", "https://apibay.org/".toHttpUrl()))
        assertEquals(listOf(real.uppercase()), page.magnets.map { it.infoHash })
    }

    private fun httpDetailRule(origin: String, headers: String = "", requests: String = "") =
        parseRule(defaultRule.replace("https://media.example", origin)
            .replace(""""domains":{"candidates"""", """$headers"domains":{"allowHttp":true,"candidates"""")
            .replace("DETAIL_REQUESTS", requests))

    private fun parseRule(json: String) = RuleCodec.decode(json.replace("ID_CAPTURE", "id:([0-9]+)")
        .replace("DETAIL_REQUESTS", "").replace("MAGNET_FROM", "").toByteArray())

    private fun <T> value(result: SourceResult<T>) = (result as SourceResult.Success).value
}

private val defaultRule = """
{
 "schema":1,"sourceId":"media.example/sample","name":"Sample","revision":"1","kinds":["media"],
 "origin":{"repo":"https://example.com/rules","commit":"${"a".repeat(40)}","license":"MIT"},
 "domains":{"candidates":["https://media.example"]},
 "access":{"html":["OKHTTP"]},
 "endpoints":{"search":{"path":"/search?q={query}","list":"works"},"detail":{"path":"/view/{mediaId}"}},
 "lists":{"works":{"item":"article.entry","fields":{
   "mediaId":{"xpath":".//a","attr":"data-id","regex":"ID_CAPTURE"},
   "title":{"xpath":".//a","text":true},"cover":{"sel":"img","attr":"src"},
   "magnetHint":{"sel":"small"}},"hasMore":{"sel":"a.next"}}},
 "detail":{
   DETAIL_REQUESTS
   "title":{"sel":"h1"},"code":{"sel":"b"},
   "actors":{"item":"a.actor","fields":{"name":{"xpath":"."},"actorKey":{"xpath":".","attr":"data-id"}}},
   "magnets":{MAGNET_FROM"item":"tr.magnet","fields":{"uri":{"sel":"a","attr":"href"},"size":{"sel":".size"},
       "date":{"sel":".date"},"seeders":{"sel":".seeds"},"tags":{"sel":".tag","all":true}}}
 }
}
""".trimIndent()

private val magnetRule = """
{
 "schema":1,"sourceId":"media.example/magnet","name":"Magnet","revision":"1","kinds":["magnet"],
 "origin":{"repo":"https://example.com/rules","commit":"${"a".repeat(40)}","license":"MIT"},
 "domains":{"candidates":["https://media.example"]},"access":{"html":["OKHTTP"]},
 "endpoints":{"search":{"path":"/search?q={query}","format":"json","list":"rows"},
              "actorSearch":{"path":"/actors?q={query}","format":"json","list":"names"}},
 "lists":{
  "rows":{"item":{"json":"$.data.list[*]"},"hasMore":{"json":"$.data.more"},"fields":{
    "title":{"json":"$.name"},"code":{"json":"$.code"},"infoHash":{"json":"$.hash"},"seeders":{"json":"$.seeds"}}},
  "names":{"item":{"json":"$.actors[*]"},"fields":{
    "actorKey":{"json":"$.id"},"name":{"json":"$.name"},"avatar":{"json":"$.avatar"}}}
 }
}
""".trimIndent()

private const val listHtml = """
<article class="entry"><a data-id="id:1">First</a><img src="/first.jpg"><small>3</small></article>
<article class="entry"><a data-id="id:2">Second</a></article><a class="next" href="/next">Next</a>
"""

private val detailHtml = """
<h1>First</h1><b>ABC-123</b><a class="actor" data-id="lin">Lin</a>
<table><tr class="magnet"><td><a href="magnet:?xt=urn:btih:${"a".repeat(40)}">Magnet</a></td>
<td class="size">1.5 GiB</td><td class="date">2026/1/5</td><td class="seeds">12</td><td class="tag">HD</td></tr></table>
""".trimIndent()
