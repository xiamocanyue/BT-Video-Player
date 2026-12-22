package com.btplayer.app.engine.source

import com.btplayer.app.domain.MirrorProbeStatus
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.engine.assertEquals
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import kotlinx.coroutines.flow.flowOf

class SourceMirrorsTest {
    fun probesSignatureAndFailsOverToVerifiedMirror() = runBlocking {
        val asset = "src/test/resources/legacy-rules/jackett-thepiratebay.json"
        val file = listOf(File("app/$asset"), File(asset)).first { it.isFile }
        val fixture = file.readText()
            .replace("\"https://apibay.org/\"", "\"https://primary.example/\", \"https://backup.example/\", \"https://invalid.example/\"")
            .replace("\"candidates\":", "\"signature\":{\"path\":\"/ping\",\"selector\":\"#site\",\"equals\":\"Fixture\"}, \"candidates\":")
        val rule = RuleCodec.decode(fixture.encodeToByteArray())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val title = if (request.url.host == "invalid.example") "Unexpected" else "Fixture"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body("<p id=site>$title</p>".toResponseBody()).build()
        }.build()
        val storage = object : MirrorStore {
            override val states = MutableStateFlow<Map<String, MirrorState>>(emptyMap())
            override suspend fun save(key: String, value: MirrorState) { states.value += key to value }
        }
        try {
            val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
            val mirrors = SourceMirrors(network, storage) { 100 }
            val results = mirrors.probe(rule)
            assertEquals(listOf(MirrorProbeStatus.OK, MirrorProbeStatus.OK, MirrorProbeStatus.SIGNATURE_MISMATCH),
                results.map { it.status })
            val first = mirrors.current(rule, storage.states.value).toHttpUrl().host
            val seen = mutableListOf<String>()
            val result = mirrors.use(rule) { _, origin ->
                seen += origin.host
                if (origin.host == first) SourceResult.Failure(SourceError.Network) else SourceResult.Success(origin.host)
            }
            check(result is SourceResult.Success && result.value != first)
            assertEquals(2, seen.size)
            check("invalid.example" !in seen)
            check(mirrors.degraded(rule, storage.states.value))
            check(mirrors.overrideOrigin(rule, "https://invalid.example") is SourceResult.Failure)
            check(mirrors.overrideOrigin(rule, "https://primary.example") is SourceResult.Success)
            assertEquals("primary.example", mirrors.current(rule, storage.states.value).toHttpUrl().host)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
