package com.btplayer.app.engine.source

import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import java.io.File
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class WorkMetadataTest {
    private val dir = listOf(File("app/src/main/assets/rules/builtin"), File("src/main/assets/rules/builtin"))
        .first(File::isDirectory)
    private val primary = dir.resolve("btplayer-javbus.json")
    private val fallback = dir.resolve("btplayer-jav321.json")
    private val heading = """<a class="bigImage" href="/cover.jpg"><img title="Example"></a>"""

    private fun parse(file: File, html: String) = RuleCodec.decode(file.readBytes()).let { rule ->
        val url = rule.domains.candidates.first().toHttpUrl()
        (RuleEngine().extractDetail(html, rule, url, "ABC-123") as SourceResult.Success).value
    }

    fun tagsAndSamplesAreDistinctBoundedAndSourceBound() {
        val html = """
            <div class="info">
              <p><span class="header">長度</span> 128分鐘</p>
              <a href="/studio/a">Studio</a><a href="/label/b">Label</a><a href="/series/c">Series</a>
              <a href="/genre/1"> First </a><a href="/genre/2">First</a><a href="/genre/3">Second</a>
            </div>
            <a href="/genre/4">Unrelated</a>
        """.trimIndent()
        val paths = listOf("javascript:void(0)", "https://127.0.0.1/1", "http://example.org/1", "/pics/1.jpg") +
            (1..22).map { "/pics/$it.jpg" }
        val samples = paths.joinToString("") { """<a class="sample-box" href="$it"><img src="/small.jpg"></a>""" }
        val detail = parse(primary, heading + html + samples)
        assertEquals("Studio", detail.studio)
        assertEquals("Label", detail.label)
        assertEquals("Series", detail.series)
        assertEquals(128, detail.durationMinutes)
        assertEquals(listOf("First", "Second"), detail.tags)
        check(detail.sampleImages.all { it.sourceId == detail.sourceId })
        assertEquals((1..20).map { "https://www.javbus.com/pics/$it.jpg" }, detail.sampleImages.map { it.url })
    }

    fun optionalFieldsMergeWithoutMixingImageLists() {
        val empty = parse(primary, heading)
        check(empty.sampleImages.isEmpty() && empty.tags.isEmpty() && empty.durationMinutes == null)
        val later = parse(fallback, """
            <div class="panel-heading"><h3>Example <small>ABC-123</small></h3></div>
            <div class="col-md-9"><b>メーカー</b>: <a href="/company/1">Company</a><b>収録時間</b>: 90</div>
            <img src="/video/exampleps.jpg"><img src="/video/examplejp-1.jpg">
        """.trimIndent())
        val filled = mergeWorkProfile(empty, later)
        assertEquals("Company", filled.studio)
        assertEquals(90, filled.durationMinutes)
        assertEquals("https://www.jav321.com/video/examplejp-1.jpg", filled.sampleImages.single().url)
        assertEquals(later.sourceId, filled.sampleImages.single().sourceId)
        val first = empty.copy(studio = "Keep", durationMinutes = 80, sampleImages = listOfNotNull(empty.coverRef))
        assertEquals(first, mergeWorkProfile(first, later.copy(code = null)))
        val invalid = primary.readText().replace("\"attr\": \"href\", \"all\": true", "\"from\": \"missing\"")
        check(runCatching { RuleCodec.decode(invalid.encodeToByteArray()) }.exceptionOrNull() is RuleInvalid)
    }

    fun relatedNamesBypassCodeRecognition() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/search/ABC-123/1", request.url.encodedPath)
            val html = """<a class="movie-box" href="/DEF-456"><img title="Related"></a>"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(html.toResponseBody()).build()
        }.build()
        withMediaCatalog(client, listOf(primary)) { api, _ ->
            assertEquals("ABC-123", api.search("ABC-123", 1).last().interpretedCode)
            val related = api.searchRelated("ABC-123", 1).last()
            check(related.interpretedCode == null)
            assertEquals("Related", related.items.single().title)
        }
    }
}
