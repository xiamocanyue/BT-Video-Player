package com.btplayer.app.engine.source

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceHttpResponse
import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.domain.MirrorProbe
import com.btplayer.app.domain.MirrorProbeStatus
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import org.jsoup.Jsoup

@Serializable
internal data class MirrorState(
    val probedAt: Long = 0,
    val healthy: List<String> = emptyList(),
    val selected: String? = null,
    val manual: String? = null,
    val degraded: Boolean = false,
)

internal interface MirrorStore {
    val states: Flow<Map<String, MirrorState>>
    suspend fun save(key: String, value: MirrorState)
}

private val Context.sourceMirrorStore by preferencesDataStore("source_mirrors")

internal class DataStoreMirrors(context: Context) : MirrorStore {
    private val store = context.applicationContext.sourceMirrorStore
    override val states = store.data.map { prefs ->
        prefs.asMap().mapNotNull { (key, value) ->
            val state = (value as? String)?.let { runCatching { Json.decodeFromString<MirrorState>(it) }.getOrNull() }
            state?.let { key.name to it }
        }.toMap()
    }

    override suspend fun save(key: String, value: MirrorState) {
        store.edit { it[stringPreferencesKey(key)] = Json.encodeToString(MirrorState.serializer(), value) }
    }
}

internal class SourceMirrors(
    private val network: NetworkStack,
    private val store: MirrorStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutation = Mutex()
    val states = store.states

    suspend fun effective(rule: RuleV1): RuleV1 = rule.withMirror(current(rule, states.first()))

    fun current(rule: RuleV1, states: Map<String, MirrorState>): String {
        val state = states[key(rule)]
        return state?.manual ?: state?.selected?.takeIf { fresh(state) } ?: rule.domains.candidates.first()
    }
    fun degraded(rule: RuleV1, states: Map<String, MirrorState>): Boolean =
        states[key(rule)]?.let { fresh(it) && it.degraded } == true

    suspend fun probe(rule: RuleV1): List<MirrorProbe> {
        val results = coroutineScope { rule.domains.candidates.map { async { probeOne(rule, it) } }.awaitAll() }
        val healthy = results.filter { it.status == MirrorProbeStatus.OK }
            .sortedBy { it.firstByteMs ?: Long.MAX_VALUE }.map { it.origin }
        mutation.withLock {
            val key = key(rule)
            val old = states.first()[key] ?: MirrorState()
            store.save(key, old.copy(probedAt = now(), healthy = healthy, selected = healthy.firstOrNull(), degraded = false))
        }
        return results
    }

    suspend fun overrideOrigin(rule: RuleV1, value: String?): SourceResult<Unit> {
        val manual = if (value == null) null else {
            val origin = try {
                root(rule, value)
            } catch (_: IOException) {
                return SourceResult.Failure(SourceError.Blocked("镜像必须为允许的公网根地址"))
            }
            if (probeOne(rule, origin.toString()).status != MirrorProbeStatus.OK) {
                return SourceResult.Failure(SourceError.Blocked("无法验证手动镜像"))
            }
            origin.toString()
        }
        mutation.withLock {
            val key = key(rule)
            store.save(key, (states.first()[key] ?: MirrorState()).copy(manual = manual, degraded = false))
        }
        return SourceResult.Success(Unit)
    }

    suspend fun <T> use(
        rule: RuleV1,
        request: suspend (RuleV1, HttpUrl) -> SourceResult<T>,
    ): SourceResult<T> {
        val saved = states.first()
        val state = saved[key(rule)]
        val primary = current(rule, saved)
        val result = request(rule.withMirror(primary), root(rule, primary))
        if (result !is SourceResult.Failure || result.error != SourceError.Network) return result
        if (state?.manual != null || rule.domains.candidates.size == 1) return result
        val healthy = if (state != null && fresh(state)) state.healthy else {
            probe(rule)
            states.first()[key(rule)]?.healthy.orEmpty()
        }
        for (fallback in healthy) {
            if (fallback == primary) continue
            val next = request(rule, root(rule, fallback))
            if (next is SourceResult.Success) {
                mutation.withLock {
                    val key = key(rule)
                    val latest = states.first()[key] ?: MirrorState()
                    if (latest.manual == null) store.save(key, latest.copy(selected = fallback, degraded = true))
                }
                return next
            }
            if ((next as SourceResult.Failure).error != SourceError.Network) return next
        }
        return result
    }

    private fun fresh(state: MirrorState) = now() - state.probedAt in 0 until 6 * 60 * 60 * 1000L

    private suspend fun probeOne(rule: RuleV1, raw: String): MirrorProbe {
        val origin = root(rule, raw)
        val signature = rule.domains.signature
        val probeRule = rule.withMirror(raw)
        val url = ruleUrl(origin, signature?.path ?: rule.domains.probePath ?: "/", emptyMap(), probeRule.policy(sameSource = true))
        val result = network.get(rule.sourceId, url.toString(),
            SourceNetworkPolicy(rule.domains.allowHttp, setOf(origin.host)), RuleEngine().headers(probeRule, url))
        val reply = (result as? SourceResult.Success)?.value
        val status = when {
            reply == null -> MirrorProbeStatus.ERROR
            reply.isBrowserChallenge() -> MirrorProbeStatus.CHALLENGE
            reply.status !in 200..299 || reply.truncated -> MirrorProbeStatus.ERROR
            signature != null && !matchesSignature(reply, signature) -> MirrorProbeStatus.SIGNATURE_MISMATCH
            else -> MirrorProbeStatus.OK
        }
        return MirrorProbe(origin.toString(), status, reply?.firstByteMs)
    }

    private fun matchesSignature(reply: SourceHttpResponse, signature: RuleSignature): Boolean {
        val element = Jsoup.parse(reply.decodeText()).selectFirst(signature.selector) ?: return false
        val value = signature.attr?.let(element::attr) ?: element.text()
        return value == signature.equals
    }

    private fun root(rule: RuleV1, value: String): HttpUrl = rule.policy().url(value).also {
        if (it.encodedPath != "/" || it.query != null || it.fragment != null) {
            throw com.btplayer.app.core.network.UnsafeSourceAddress()
        }
    }

    private fun key(rule: RuleV1) = sha256Hex(RuleCodec.encode(rule).encodeToByteArray())

    private fun RuleV1.withMirror(origin: String): RuleV1 {
        if (origin in domains.candidates) return this
        return RuleV1(schema, sourceId, revision, name, kinds, this.origin,
            RuleDomains(domains.candidates + origin, domains.publishPage, domains.signature, domains.allowHttp, domains.probePath),
            access, headers, endpoints, lists, detail)
    }
}

internal fun SourceHttpResponse.isBrowserChallenge(): Boolean {
    if (status != 403 && status != 503) return false
    if (headers["cf-mitigated"]?.equals("challenge", ignoreCase = true) == true) return true
    val prefix = decodeText().take(8192)
    return prefix.contains("/cdn-cgi/challenge-platform/", ignoreCase = true) ||
        prefix.contains("<title>Just a moment", ignoreCase = true)
}
