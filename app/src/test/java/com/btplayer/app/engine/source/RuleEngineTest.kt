package com.btplayer.app.engine.source

import com.btplayer.app.domain.FeedKind
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import java.io.ByteArrayInputStream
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
        assertEquals(true, list.items.first().availability.online)
        assertEquals(null, list.items[1].availability.magnetCount)
        check(list.hasMore)
        check(!rule.capabilities().supportsFeed(FeedKind.DAILY) && rule.capabilities().ranks.isEmpty())
    }

    fun extractsDetailActorsMagnetsAndTwoLevelStreams() {
        val result = value(RuleEngine().extractDetail(detailHtml, parseRule(defaultRule), site, "1"))
        val media = result.media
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
        assertEquals(listOf("Line A", "Line B"), media.streams.map { it.name })
        val episode = media.streams.first().episodes.single()
        assertEquals("https://media.example/live/1.m3u8", result.streamTargets[episode.stream.ref]?.toString())
        check(!episode.stream.ref.opaqueId.contains("https"))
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
        assertEquals(1, detail.media.magnets.size)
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

    private fun parseRule(json: String) = RuleCodec.decode(json.replace("ID_CAPTURE", "id:([0-9]+)")
        .replace("DETAIL_REQUESTS", "").replace("MAGNET_FROM", "").toByteArray())

    private fun <T> value(result: SourceResult<T>) = (result as SourceResult.Success).value
}

private val defaultRule = """
{
 "schema":1,"sourceId":"media.example/sample","name":"Sample","revision":"1","kinds":["media"],
 "origin":{"repo":"https://example.com/rules","commit":"${"a".repeat(40)}","license":"MIT"},
 "domains":{"candidates":["https://media.example"]},
 "access":{"html":["OKHTTP"],"media":["DIRECT"]},
 "endpoints":{"search":{"path":"/search?q={query}","list":"works"},"detail":{"path":"/view/{mediaId}"}},
 "lists":{"works":{"item":"article.entry","fields":{
   "mediaId":{"xpath":".//a","attr":"data-id","regex":"ID_CAPTURE"},
   "title":{"xpath":".//a","text":true},"cover":{"sel":"img","attr":"src"},
   "magnetHint":{"sel":"small"},"onlineHint":{"sel":"i"}},"hasMore":{"sel":"a.next"}}},
 "detail":{
   DETAIL_REQUESTS
   "title":{"sel":"h1"},"code":{"sel":"b"},
   "actors":{"item":"a.actor","fields":{"name":{"xpath":"."},"actorKey":{"xpath":".","attr":"data-id"}}},
   "magnets":{MAGNET_FROM"item":"tr.magnet","fields":{"uri":{"sel":"a","attr":"href"},"size":{"sel":".size"},
       "date":{"sel":".date"},"seeders":{"sel":".seeds"},"tags":{"sel":".tag","all":true}}},
   "streams":{"lines":{"item":{"xpath":"//section[@class='line']"},"name":{"xpath":".//h2"},
       "episodes":{"item":{"xpath":".//a"},"fields":{"url":{"xpath":".","attr":"href"},"title":{"xpath":"."}}}}}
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
<article class="entry"><a data-id="id:1">First</a><img src="/first.jpg"><small>3</small><i>yes</i></article>
<article class="entry"><a data-id="id:2">Second</a></article><a class="next" href="/next">Next</a>
"""

private val detailHtml = """
<h1>First</h1><b>ABC-123</b><a class="actor" data-id="lin">Lin</a>
<table><tr class="magnet"><td><a href="magnet:?xt=urn:btih:${"a".repeat(40)}">Magnet</a></td>
<td class="size">1.5 GiB</td><td class="date">2026/1/5</td><td class="seeds">12</td><td class="tag">HD</td></tr></table>
<section class="line"><h2>Line A</h2><a href="/live/1.m3u8">Episode One</a></section>
<section class="line"><h2>Line B</h2><a href="https://cdn.example/episode.m3u8">Mirror</a></section>
""".trimIndent()
