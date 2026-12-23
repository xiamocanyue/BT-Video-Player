package com.btplayer.app.engine.source

import com.btplayer.app.domain.ProfileResult
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class ProfileFallbackTest {
    private val dir = listOf(File("app/src/main/assets/rules/builtin"), File("src/main/assets/rules/builtin"))
        .first(File::isDirectory)
    private val primary = dir.resolve("btplayer-javbus.json")
    private val fallback = dir.resolve("btplayer-jav321.json")

    fun onlyStandaloneCodeFormsCanBeFallbacks() {
        val json = fallback.readText()
        val rule = RuleCodec.decode(json.encodeToByteArray())
        check(rule.isProfileFallback && rule.capabilities().detail && !rule.capabilities().search)
        for (invalid in listOf(
            json.replace("POST_FORM", "POST_JSON"),
            json.replace("{query}", "{page}"),
            json.replace("\"sn\":", "\"extra\": \"abc\", \"sn\":"),
            json.replace("\"/search\"", "\"/search/{query}\""),
            json.replace("\"code\":", "\"other\":"),
            json.replace("\"candidates\":", "\"allowHttp\": true, \"candidates\":"),
        )) {
            check(runCatching { RuleCodec.decode(invalid.encodeToByteArray()) }.exceptionOrNull() is RuleInvalid)
        }
    }

    fun fullProfileSkipsFallbackAndPartialProfileOnlyFillsGaps() = runBlocking {
        withProfiles { api, catalog, calls ->
            api.search("sample", 1).last()
            check(calls.none { it.startsWith("POST") })
            val full = api.profileFor("ABC-101").toList().single() as ProfileResult.Found
            check(full.complete && full.media.actorNames == listOf("Alice"))
            check(calls.none { it.startsWith("POST") })

            val parts = api.profileFor("abc102").toList().map { it as ProfileResult.Found }
            assertEquals(listOf(false, true), parts.map { it.complete })
            val merged = parts.last()
            assertEquals(setOf("btplayer/javbus", "btplayer/jav321"), merged.sourceIds)
            assertEquals("Primary", merged.media.title)
            assertEquals(listOf("Alice"), merged.media.actorNames)
            assertEquals("https://www.jav321.com/covers/102.jpg", merged.media.coverRef?.url)
            assertEquals("2025-01-01", merged.media.releaseDate)
            assertEquals(listOf("POST ABC-102", "GET /video/102"), calls.takeLast(2))
            val count = calls.size
            assertEquals(merged, api.profileFor("ABC-102").last())
            assertEquals(count, calls.size)
            check(catalog.setEnabled("btplayer/jav321", false) is SourceResult.Success)
            val disabled = api.profileFor("ABC-102").last() as ProfileResult.Found
            check(disabled.complete && disabled.media.coverRef == null)
            assertEquals(1, calls.count { it.startsWith("POST") })
        }
    }

    fun missingAndFailedPrimariesUseExactCodeWithoutSendingRawText() = runBlocking {
        withProfiles { api, catalog, calls ->
            for (number in listOf(103, 104)) {
                val result = api.profileFor("ABC-$number").toList().single() as ProfileResult.Found
                assertEquals(setOf("btplayer/jav321"), result.sourceIds)
                assertEquals("Backup", result.media.title)
                assertEquals(listOf("Bob"), result.media.actorNames)
                assertEquals("2026-03-04", result.media.releaseDate)
                check(result.complete)
            }
            assertEquals(ProfileResult.Missing, api.profileFor("ABC-105").last())
            assertEquals(ProfileResult.Missing, api.profileFor("ABC-106").last())
            check(calls.none { it.contains("other.example") })
            check(catalog.setEnabled("btplayer/javbus", false) is SourceResult.Success)
            val before = calls.size
            assertEquals(ProfileResult.Missing, api.profileFor("private name.mp4").last())
            assertEquals(before, calls.size)
            check(api.profileFor("ABC-103").last() is ProfileResult.Found)
            assertEquals(listOf("POST ABC-103", "GET /video/103"), calls.drop(before))
        }
    }

    private suspend fun withProfiles(test: suspend (DiscoverService, SourceCatalog, List<String>) -> Unit) {
        val calls = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            val path = url.encodedPath
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            val body = when (url.host) {
                "www.javbus.com" -> {
                    calls += "GET $path"
                    when (path) {
                        "/search/ABC-101/1", "/search/ABC-102/1" -> {
                            val code = url.pathSegments[1]
                            """<a class="movie-box" href="/$code"><img title="Primary">
                               <div class="photo-info"><date>$code</date></div></a>"""
                        }
                        "/ABC-101", "/ABC-102" -> {
                            val cover = if (path == "/ABC-101") "href='/full.jpg'" else ""
                            """<a class="bigImage" $cover><img title="Primary"></a><div class="info">
                               <p><span style="color:red">${path.drop(1)}</span></p>
                               <p><span class="header">Date</span> 2025-01-01</p></div><div class="star-name">Alice</div>"""
                        }
                        "/search/ABC-104/1" -> { response.code(502); "" }
                        else -> ""
                    }
                }
                "www.jav321.com" -> if (path == "/search") {
                    val form = request.body as FormBody
                    check(request.method == "POST" && form.size == 1 && form.name(0) == "sn")
                    val code = form.value(0)
                    calls += "POST $code"
                    val location = if (code == "ABC-106") "https://other.example/" else "/video/${code.takeLast(3)}"
                    response.code(301).header("Location", location)
                    ""
                } else {
                    check(request.method == "GET" && request.body == null)
                    calls += "GET $path"
                    val number = path.substringAfterLast("/")
                    val code = if (number == "105") "ABC-1050" else "abc-$number"
                    val actor = if (number == "103") "<a href='/star/x'>Bob</a>" else "Bob"
                    """<div class="panel-heading"><h3>Backup <small>$code Bob</small></h3></div>
                       <div class="panel-body"><div class="col-md-3"><img src="/covers/$number.jpg"></div>
                       <div class="col-md-9"><b>出演者</b>: $actor<br><b>メーカー</b>: Demo<br>
                       <b>配信開始日</b>: 2026-03-04</div></div>"""
                }
                else -> error("Unexpected host")
            }
            response.body(body.toResponseBody()).build()
        }.build()
        withMediaCatalog(client, listOf(primary, fallback)) { api, catalog -> test(api, catalog, calls) }
    }
}
