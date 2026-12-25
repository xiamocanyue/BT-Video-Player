package com.btplayer.app.engine.source

import com.btplayer.app.domain.CollectionKind
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.WorkCollection
import com.btplayer.app.ui.detail.WorksLookup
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

    fun collectionLinksStayWithTheirOwnLabelsAndSource() {
        val html = """
            <div class="info">
              <a href="/studio/A-2">Same</a>
              <a href="https://www.javbus.com/label/X_3/">Same</a>
              <a href="/series/abc">Series</a>
              <a href="/genre/0"></a>
              <a href="https://other.example/genre/1">External</a>
              <a href="/genre/2/3">Extra path</a>
              <a href="/genre/4?x=5">Query</a>
              <a href="/genre/6%2F7">Encoded</a>
              <a href="/genre/8"> Same </a><a href="/genre/9">Same</a>
              <a href="/genre/a">Last</a>
            </div>
        """.trimIndent()
        val detail = parse(primary, heading + html)
        assertEquals(listOf("External", "Extra path", "Query", "Encoded", "Same", "Last"), detail.tags)
        assertEquals(listOf(
            WorkCollection(detail.sourceId, CollectionKind.STUDIO, "A-2", "Same"),
            WorkCollection(detail.sourceId, CollectionKind.LABEL, "X_3", "Same"),
            WorkCollection(detail.sourceId, CollectionKind.SERIES, "abc", "Series"),
            WorkCollection(detail.sourceId, CollectionKind.GENRE, "8", "Same"),
            WorkCollection(detail.sourceId, CollectionKind.GENRE, "a", "Last"),
        ), detail.collections)
        val other = parse(primary, heading).copy(sourceId = "other/source", studio = "Same", tags = listOf("Last"))
        val merged = mergeWorkProfile(other, detail)
        assertEquals(detail.collections.slice(1..2), merged.collections)
        val many = (1..60).joinToString("") { """<a href="/genre/$it">T$it</a>""" }
        val bounded = parse(primary, heading + """<div class="info">$many</div>""")
        assertEquals(50, bounded.tags.size)
        assertEquals(bounded.tags, bounded.collections.map { it.name })
    }

    fun collectionPagesUseOnlyTheChosenSourceAndPath() = runBlocking {
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("www.javbus.com", request.url.host)
            paths += request.url.encodedPath
            val next = if (paths.size == 1) """<a id="next" href="/genre/G/2">Next</a>""" else ""
            val html = """<a class="movie-box" href="/ABC-123"><img title="Demo"></a>$next"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(html.toResponseBody()).build()
        }.build()
        val detail = parse(primary, heading + """
            <div class="info"><a href="/genre/G">ABC-123</a><a href="/studio/S">Studio</a>
            <a href="/label/L">Label</a><a href="/series/Z">Series</a></div>
        """.trimIndent())
        val genre = detail.collections.single { it.kind == CollectionKind.GENRE }
        withMediaCatalog(client, listOf(primary, fallback)) { api, catalog ->
            val lookup = WorksLookup.Collection(genre)
            val first = lookup.page(api, 1).last()
            check(first.hasMore && first.interpretedCode == null)
            assertEquals("Demo", first.items.single().title)
            check(!lookup.page(api, 2).last().hasMore)
            for (link in detail.collections - genre) {
                assertEquals("Demo", api.collectionWorks(link, 1).last().items.single().title)
            }
            check(api.collectionWorks(genre.copy(key = "../other"), 1).last().items.isEmpty())
            check(api.collectionWorks(genre, 0).last().items.isEmpty())
            check(catalog.setEnabled(detail.sourceId, false) is SourceResult.Success)
            check(lookup.page(api, 1).last().items.isEmpty())
            assertEquals(listOf("/genre/G/1", "/genre/G/2", "/studio/S/1", "/label/L/1", "/series/Z/1"), paths)
        }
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
