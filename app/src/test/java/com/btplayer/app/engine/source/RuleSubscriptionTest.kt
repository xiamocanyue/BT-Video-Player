package com.btplayer.app.engine.source

import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.data.db.SourceRuleDao
import com.btplayer.app.data.db.SourceRuleEntity
import com.btplayer.app.data.db.SourceRuleRepository
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.SubscriptionTrust
import com.btplayer.app.domain.UpdateResult
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class RuleSubscriptionTest {
    fun verifiesSignedCanonicalManifestAndRejectsTampering() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded.takeLast(32).toByteArray())
        val digest = "a".repeat(64)
        val payload = """{"publisher":"fixture","publicKey":"$publicKey","rules":[{"sourceId":"fixture/source","revision":"r1","url":"rules/source.json","sha256":"$digest"}]}"""
        val signature = Signature.getInstance("Ed25519").run {
            initSign(pair.private)
            update(payload.encodeToByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        val reordered = """
            {
              "signature": "$signature", "rules": [
                { "sha256": "$digest", "url": "rules/source.json", "revision": "r1", "sourceId": "fixture/source" }
              ],
              "publicKey": "$publicKey", "publisher": "fixture"
            }
        """.trimIndent()
        val url = "https://fixture.example/index.json".toHttpUrl()
        val parsed = decodeSubscriptionManifest(reordered, url)
        assertEquals("https://fixture.example/rules/source.json", parsed.entries.single().url.toString())
        check(parsed.fingerprint?.matches(Regex("[0-9a-f]{64}")) == true)
        assertThrows<RuleInvalid> { decodeSubscriptionManifest(reordered.replace("r1", "r2"), url) }
        assertThrows<RuleInvalid> { decodeSubscriptionManifest(reordered.replace("fixture/source", "other/source"), url) }
        assertThrows<RuleInvalid> { decodeSubscriptionManifest(reordered.replace("rules/source.json", "file:///secret"), url) }
    }

    fun switchesOriginsAndRollsBackWithoutReplacingTheBuiltin() = runBlocking {
        val repository = SourceRuleRepository(TestSourceRuleDao()) { block -> block() }
        val id = "fixture/source"
        repository.syncBuiltins(mapOf(id to ("builtin" to """{"name":"Builtin"}""")), 1)
        assertEquals(SourceOriginKind.BUILTIN, repository.find(id)?.originKind)
        check(repository.activateValidated(id, "https://fixture.example/index.json", null, "sub1", "{}", 2))
        check(repository.activateValidated(id, "https://fixture.example/index.json", "sub1", "sub2", """{"name":"Update"}""", 3))
        assertEquals("sub2", repository.find(id)?.activeRevision)
        check(repository.selectOrigin(id, SourceOriginKind.BUILTIN, 4))
        assertEquals("builtin", repository.find(id)?.activeRevision)
        check(repository.selectOrigin(id, SourceOriginKind.SUBSCRIPTION, 5))
        check(repository.rollback(id, "sub2", 6))
        assertEquals("sub1", repository.find(id)?.activeRevision)
        check(!repository.activateValidated(id, "https://different.example/index.json", "sub1", "sub3", "{}", 7))
        check(!repository.activateValidated(id, "https://fixture.example/index.json", "wrong", "sub3", "{}", 8))
        check(!repository.activateValidated(id, "https://fixture.example/index.json", "sub1", "sub1", """{"changed":true}""", 9))
        repository.syncBuiltins(mapOf(id to ("builtin2" to "{}"), "fixture/removed" to ("v1" to "{}")), 10)
        repository.syncBuiltins(emptyMap(), 11)
        assertEquals(null, repository.find("fixture/removed"))
        assertEquals("sub1", repository.find(id)?.activeRevision)
        check(!repository.selectOrigin(id, SourceOriginKind.BUILTIN, 12))
    }

    fun catalogPinsSignedUpdatesAndPreservesPreviousOnFailure() = runBlocking {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        withCatalog { catalog, repository, server ->
            val id = "fixture/source"
            val rule1 = exampleRule("sub1")
            server["/rule.json"] = rule1
            server["/index.json"] = signedIndex(pair, "sub1", sha256Hex(rule1.encodeToByteArray()))
            val preview = (catalog.previewSubscription("https://fixture.example/index.json") as SourceResult.Success).value
            check(preview.trust is SubscriptionTrust.Signed)
            assertEquals(null, repository.find(id))
            check(catalog.confirmSubscription(preview) is SourceResult.Success)
            val rule2 = exampleRule("sub2")
            server["/rule.json"] = rule2
            server["/index.json"] = signedIndex(pair, "sub2", "0".repeat(64))
            check(catalog.checkUpdates().single() is UpdateResult.Failed)
            assertEquals("sub1", repository.find(id)?.activeRevision)
            server["/index.json"] = signedIndex(other, "sub2", sha256Hex(rule2.encodeToByteArray()))
            check(catalog.checkUpdates().single() is UpdateResult.Failed)
            assertEquals("sub1", repository.find(id)?.activeRevision)
            server["/index.json"] = signedIndex(pair, "sub2", sha256Hex(rule2.encodeToByteArray()))
            check(catalog.checkUpdates().single() is UpdateResult.Updated)
            assertEquals("sub2", repository.find(id)?.activeRevision)
            check(catalog.rollback(id) is SourceResult.Success)
            assertEquals("sub1", repository.find(id)?.activeRevision)
        }
    }

    fun catalogRequiresConfirmationForUnsignedUpdates() = runBlocking {
        withCatalog { catalog, repository, server ->
            val id = "fixture/source"
            server["/rule.json"] = exampleRule("sub1")
            val preview = (catalog.previewSubscription("https://fixture.example/rule.json") as SourceResult.Success).value
            assertEquals(SubscriptionTrust.Unsigned, preview.trust)
            check(catalog.confirmSubscription(preview.copy(confirmationId = null)) is SourceResult.Failure)
            check(catalog.confirmSubscription(preview) is SourceResult.Success)
            server["/rule.json"] = exampleRule("sub2")
            val update = catalog.checkUpdates().single() as UpdateResult.ManualConfirmationRequired
            assertEquals("sub1", repository.find(id)?.activeRevision)
            check(catalog.confirmSubscription(update.preview) is SourceResult.Success)
            assertEquals("sub2", repository.find(id)?.activeRevision)
        }
    }

    private fun exampleRule(revision: String): String {
        val asset = "src/test/resources/legacy-rules/jackett-thepiratebay.json"
        val file = listOf(File("app/$asset"), File(asset)).first { it.isFile }
        val original = RuleCodec.decode(file.readBytes())
        return file.readText().replace(original.sourceId, "fixture/source").replace(original.revision, revision)
    }

    private fun signedIndex(pair: KeyPair, revision: String, digest: String): String {
        val key = Base64.getEncoder().encodeToString(pair.public.encoded.takeLast(32).toByteArray())
        val payload = """{"publisher":"fixture","publicKey":"$key","rules":[{"sourceId":"fixture/source","revision":"$revision","url":"/rule.json","sha256":"$digest"}]}"""
        val signature = Signature.getInstance("Ed25519").run {
            initSign(pair.private)
            update(payload.encodeToByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        return payload.dropLast(1) + ""","signature":"$signature"}"""
    }

    private suspend fun withCatalog(
        run: suspend (SourceCatalog, SourceRuleRepository, MutableMap<String, String>) -> Unit,
    ) {
        val server = java.util.concurrent.ConcurrentHashMap<String, String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = server[request.url.encodedPath]
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 404 else 200).message("fixture").body(body.orEmpty().toResponseBody()).build()
        }.build()
        val repository = SourceRuleRepository(TestSourceRuleDao()) { it() }
        val pins = object : SubscriptionPins {
            override val values = MutableStateFlow<Map<String, String>>(emptyMap())
            override suspend fun set(key: String, expected: String?, value: String): Boolean {
                if (values.value[key] != expected) return false
                values.value += key to value
                return true
            }
        }
        try {
            val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
            val catalog = SourceCatalog(repository, network, pins, scope) { BuiltinRulePack(emptyMap(), emptyList()) }
            run(catalog, repository, server)
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}

internal class TestSourceRuleDao : SourceRuleDao {
    private val rows = MutableStateFlow<List<SourceRuleEntity>>(emptyList())
    override fun observeAll() = rows
    override suspend fun all() = rows.value
    override suspend fun find(sourceId: String) = rows.value.firstOrNull { it.sourceId == sourceId }
    override suspend fun upsert(rule: SourceRuleEntity) {
        rows.value = (rows.value.filterNot { it.sourceId == rule.sourceId } + rule).sortedBy { it.sourceId }
    }
    override suspend fun delete(sourceId: String) {
        rows.value = rows.value.filterNot { it.sourceId == sourceId }
    }
}
