package com.btplayer.app.engine.source

import android.database.sqlite.SQLiteException
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.diagnostics.diagnosticStackTrace
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.SourceRuleSummary
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceHttpResponse
import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.data.db.RuleActivation
import com.btplayer.app.data.db.SourceRuleEntity
import com.btplayer.app.data.db.SourceRuleRepository
import com.btplayer.app.domain.*
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl

// Keep the same priority in the source list and search queue, including on existing installs.
private fun List<SourceRuleEntity>.inSearchOrder() = sortedBy { row ->
    if (row.originKind != SourceOriginKind.BUILTIN) return@sortedBy 0
    when (row.sourceId) {
        "jackett/sukebeinyaasi" -> -2
        "jackett/torrentkitty" -> -1
        else -> 0
    }
}

internal class ActiveSource(val rule: RuleV1, val origin: SourceOriginKind) {
    val javBusMagnets get() = usesJavBusMagnets(rule.sourceId, origin)
}

internal class SourceCatalog(
    private val repository: SourceRuleRepository,
    private val network: NetworkStack,
    private val pins: SubscriptionPins,
    scope: CoroutineScope,
    private val mirrors: SourceMirrors? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val builtinPack: () -> BuiltinRulePack,
) : SourceCatalogApi {
    private val lock = Mutex()
    private val initializationLock = Mutex()
    private var initialized = false
    private val previews = linkedMapOf<String, PendingSubscription>()
    private val errors = MutableStateFlow<Map<String, SourceError>>(emptyMap())
    private data class Lookup(val revision: String, val mirror: String?, val error: SourceError?)
    private val lookups = MutableStateFlow<Map<String, Lookup>>(emptyMap())

    internal suspend fun recordLookup(rule: RuleV1, error: SourceError?) {
        val mirror = mirrors?.let { it.current(rule, it.states.first()) }
        lookups.update { it + (rule.sourceId to Lookup(rule.revision, mirror, error)) }
    }
    private val loadStatus = MutableStateFlow(BuiltinRuleLoadStatus(loading = true))
    override val builtinRuleLoadStatus = loadStatus.asStateFlow()

    init {
        scope.launch { capture { ensureInitialized() } }
    }

    private val observedRules = flow {
        loadStatus.first { !it.loading && it.initializationError == null }
        emitAll(repository.observeRules().map { it.inSearchOrder() })
    }

    internal val activeRules = observedRules.map { rows ->
        rows.filter { it.enabled }.mapNotNull { decodeStoredRule(it.activeRuleJson) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val mirrorStates = mirrors?.states ?: kotlinx.coroutines.flow.flowOf(emptyMap())
    override val sources = combine(observedRules, pins.values, errors, mirrorStates, lookups) { rows, trusted, failures, states, searches ->
        rows.mapNotNull { row ->
            val rule = decodeStoredRule(row.activeRuleJson) ?: return@mapNotNull null
            val mirror = mirrors?.current(rule, states)
            val lookup = searches[row.sourceId]?.takeIf { it.revision == row.activeRevision && it.mirror == mirror }
            val failure = failures[row.sourceId] ?: lookup?.error
            val origin = row.originKind
            SourceSummary(
                rule = SourceRuleSummary(row.sourceId, row.enabled, origin, row.activeRevision,
                    row.rollbackRevision.takeIf { origin == SourceOriginKind.SUBSCRIPTION }, row.updatedAt),
                name = rule.name,
                capabilities = if (usesJavBusMagnets(row.sourceId, origin)) rule.capabilities().copy(magnets = true)
                    else rule.capabilities(),
                currentMirror = mirror,
                mirrorDegraded = mirrors?.degraded(rule, states) == true,
                lastError = failure,
                health = when (failure) {
                    null -> if (lookup == null) SourceHealth.UNKNOWN else SourceHealth.OK
                    is SourceError.Challenge -> SourceHealth.CHALLENGE
                    is SourceError.RuleBroken -> SourceHealth.RULE_BROKEN
                    else -> SourceHealth.ERROR
                },
                provenance = SourceProvenance(rule.origin.license, rule.origin.repo, rule.origin.commit),
                subscriptionTrust = row.subscriptionRef?.takeIf { origin == SourceOriginKind.SUBSCRIPTION }?.let { ref ->
                    trust(trusted[pinKey(ref)], rule.sourceId.substringBefore('/'))
                },
                availableRuleOrigins = buildSet {
                    if (row.builtinRevision != null) add(SourceOriginKind.BUILTIN)
                    if (row.subscriptionRevision != null) add(SourceOriginKind.SUBSCRIPTION)
                },
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override suspend fun retryBuiltinRules(): SourceResult<Unit> = capture { ensureInitialized(reload = true) }

    private suspend fun ensureInitialized(reload: Boolean = false) = initializationLock.withLock {
        if (initialized && !reload) return@withLock
        val previous = loadStatus.value
        loadStatus.value = previous.copy(loading = true)
        initialized = false
        var rejected = previous.rejectedFiles
        try {
            val loaded = withContext(Dispatchers.IO) {
                val pack = builtinPack()
                rejected = pack.rejectedFiles
                for (file in rejected) {
                    DiagnosticLog.w(TAG, "内置规则未能加载 · ${file.fileName} · ${file.reason}")
                }
                repository.syncBuiltins(
                    pack.rules.values.associate { it.sourceId to (it.revision to RuleCodec.encode(it)) },
                    now(),
                    // An incomplete pack cannot establish which previous entries were removed.
                    removeMissing = rejected.isEmpty(),
                )
                pack.rules.keys.toList()
            }
            initialized = true
            loadStatus.value = BuiltinRuleLoadStatus(loadedFiles = loaded, rejectedFiles = rejected)
            DiagnosticLog.i(TAG, "内置规则加载成功 ${loaded.size} 条")
        } catch (cancelled: CancellationException) {
            loadStatus.value = previous
            throw cancelled
        } catch (failure: Throwable) {
            val reason = "内置规则初始化失败（${failure.javaClass.simpleName}）"
            loadStatus.value = previous.copy(loading = false, rejectedFiles = rejected, initializationError = reason)
            logFailure(reason, failure)
            throw InitializationFailure(reason)
        }
    }

    override suspend fun previewSubscription(url: String): SourceResult<SubscriptionPreview> = locked {
        val index = SourceNetworkPolicy().url(url.trim())
        checkRule(index.fragment == null && index.toString().length <= 2048, "订阅地址无效")
        val ref = index.toString()
        val bundle = loadIndex(index)
        val currentPin = pins.values.first()[pinKey(ref)]
        checkPinnedFingerprint(currentPin, bundle.fingerprint)
        val candidates = bundle.rules.map { loadRule(ref, it) }
        preparePreview(ref, bundle.publisher, currentPin, bundle.fingerprint, candidates)
    }

    override suspend fun confirmSubscription(preview: SubscriptionPreview): SourceResult<Unit> = locked {
        val pending = previews[preview.confirmationId] ?: throw RuleInvalid("确认已过期，请重新预览")
        checkRule(pending.preview == preview, "确认内容与预览不一致")
        for (candidate in pending.rules) {
            val row = repository.find(candidate.rule.sourceId)
            checkRule(row?.subscriptionRef == null || row.subscriptionRef == preview.url, "此源已由另一个订阅管理")
            checkRule(row?.subscriptionRevision == candidate.expectedRevision, "源版本已变化，请重新预览")
            checkRule(row?.subscriptionRevision != candidate.rule.revision || row.subscriptionRuleJson == candidate.json,
                "同一订阅版本的内容已变化")
            checkRule(row?.rollbackRevision != candidate.rule.revision || row.rollbackRuleJson == candidate.json,
                "订阅版本与已保存的回滚内容冲突")
        }
        checkRule(pins.set(pinKey(preview.url), pending.expectedPin, pending.fingerprint ?: UNSIGNED),
            "订阅信任已变化，请重新预览")
        val changes = pending.rules.map { RuleActivation(it.rule.sourceId, it.expectedRevision, it.rule.revision, it.json) }
        checkRule(repository.activateBatch(preview.url, changes, now()), "源版本或订阅归属已变化")
        errors.value -= changes.map { it.sourceId }.toSet()
        previews.remove(preview.confirmationId)
        Unit
    }

    override suspend fun checkUpdates(): List<UpdateResult> = when (val checked = locked {
        val trusted = pins.values.first()
        val installed = repository.all().filter { it.subscriptionRef != null }
        buildList {
            for ((ref, rows) in installed.groupBy { checkNotNull(it.subscriptionRef) }) {
                val attempt = capture {
                    val pin = trusted[pinKey(ref)] ?: throw RuleInvalid("订阅信任记录缺失，请重新确认")
                    val index = loadIndex(SourceNetworkPolicy().url(ref))
                    checkPinnedFingerprint(pin, index.fingerprint)
                    val entries = index.rules.associateBy { it.sourceId }
                    val manual = mutableListOf<PendingRule>()
                    for (row in rows) {
                        val id = row.sourceId
                        val result = capture {
                            val target = entries[id] ?: throw RuleInvalid("订阅清单已移除此源")
                            val candidate = loadRule(ref, target)
                            if (row.subscriptionRevision == candidate.rule.revision) {
                                checkRule(row.subscriptionRuleJson == candidate.json, "同一订阅版本的内容已变化")
                                UpdateResult.NoUpdate(id)
                            } else if (pin == UNSIGNED || index.fingerprint == null) {
                                manual += candidate
                                null
                            } else {
                                activate(ref, candidate)
                                UpdateResult.Updated(id, checkNotNull(row.subscriptionRevision), candidate.rule.revision)
                            }
                        }
                        when (result) {
                            is SourceResult.Success -> {
                                errors.value -= id
                                result.value?.let(::add)
                            }
                            is SourceResult.Failure -> add(failedUpdate(id, result.error))
                        }
                    }
                    if (manual.isNotEmpty()) {
                        val preview = preparePreview(ref, index.publisher, pin, index.fingerprint, manual)
                        add(UpdateResult.ManualConfirmationRequired(manual.first().rule.sourceId, preview))
                    }
                }
                if (attempt is SourceResult.Failure) {
                    for (row in rows) add(failedUpdate(row.sourceId, attempt.error))
                }
            }
        }
    }) {
        is SourceResult.Success -> checked.value
        is SourceResult.Failure -> listOf(UpdateResult.Failed(null, checked.error))
    }

    override suspend fun rollback(sourceId: String): SourceResult<Unit> = locked {
        val revision = repository.find(sourceId)?.subscriptionRevision ?: throw RuleInvalid("没有订阅版本")
        checkRule(repository.rollback(sourceId, revision, now()), "没有可回滚的当前订阅版本")
        errors.value -= sourceId
    }

    override suspend fun selectRuleOrigin(sourceId: String, origin: SourceOriginKind): SourceResult<Unit> = locked {
        checkRule(repository.selectOrigin(sourceId, origin, now()), "所选规则来源不可用")
        errors.value -= sourceId
    }

    override suspend fun setEnabled(sourceId: String, enabled: Boolean): SourceResult<Unit> = locked {
        checkRule(repository.setEnabled(sourceId, enabled, now()), "源规则不存在")
    }

    internal suspend fun availableRules(): List<RuleV1> = availableSources().map { it.rule }

    internal suspend fun availableSources(): List<ActiveSource> {
        ensureInitialized()
        return repository.all().inSearchOrder().filter { it.enabled }.mapNotNull { row ->
            decodeStoredRule(row.activeRuleJson)?.let { ActiveSource(it, row.originKind) }
        }
    }

    private fun decodeStoredRule(json: String): RuleV1? = try {
        RuleCodec.decode(json.encodeToByteArray())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    override suspend fun probeMirrors(sourceId: String): SourceResult<List<MirrorProbe>> = locked {
        val engine = mirrors ?: throw RuleInvalid("镜像测速不可用")
        engine.probe(requireRule(sourceId))
    }

    override suspend fun overrideOrigin(sourceId: String, origin: String?): SourceResult<Unit> = locked {
        val engine = mirrors ?: throw RuleInvalid("镜像切换不可用")
        when (val result = engine.overrideOrigin(requireRule(sourceId), origin)) {
            is SourceResult.Success -> Unit
            is SourceResult.Failure -> throw SubscriptionFailure(result.error)
        }
    }

    private suspend fun requireRule(sourceId: String): RuleV1 {
        val row = repository.find(sourceId) ?: throw RuleInvalid("源规则不存在")
        return RuleCodec.decode(row.activeRuleJson.encodeToByteArray())
    }

    private suspend fun loadIndex(request: HttpUrl): SubscriptionIndex {
        val reply = get(request.toString(), request)
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body)).toString()
        val doc = Json.parseToJsonElement(text) as? JsonObject ?: throw RuleInvalid("订阅内容必须为 JSON 对象")
        if ("schema" in doc && "rules" !in doc) {
            val rule = RuleCodec.decode(reply.body)
            return SubscriptionIndex(rule.sourceId.substringBefore('/'), null,
                listOf(IndexRule(rule.sourceId, inline = rule)))
        }
        val manifest = decodeSubscriptionManifest(text, reply.url)
        return SubscriptionIndex(manifest.publisher, manifest.fingerprint,
            manifest.entries.map { IndexRule(it.sourceId, remote = it) })
    }

    private suspend fun loadRule(ref: String, target: IndexRule): PendingRule {
        val remote = target.remote
        val rule = if (remote != null) decodeSubscriptionRule(get(ref, remote.url).body, remote)
            else checkNotNull(target.inline)
        return PendingRule(rule, RuleCodec.encode(rule), repository.find(rule.sourceId)?.subscriptionRevision)
    }

    private suspend fun get(ref: String, url: HttpUrl): SourceHttpResponse {
        val fetched = network.get("subscription/${pinKey(ref)}", url.toString(), limitBytes = MAX_RULE_BYTES + 1)
        val response = when (fetched) {
            is SourceResult.Failure -> throw SubscriptionFailure(fetched.error)
            is SourceResult.Success -> fetched.value
        }
        if (response.status !in 200..299) throw SubscriptionFailure(SourceError.Network)
        checkRule(!response.truncated && response.body.size in 1..MAX_RULE_BYTES, "订阅响应大小无效")
        return response
    }

    private fun preparePreview(
        ref: String, publisher: String, expectedPin: String?, fingerprint: String?, rules: List<PendingRule>,
    ): SubscriptionPreview {
        val id = UUID.randomUUID().toString()
        val preview = SubscriptionPreview(ref, trust(fingerprint, publisher),
            rules.map { SubscriptionRule(it.rule.sourceId, it.rule.name, it.rule.revision) }, id)
        previews[id] = PendingSubscription(preview, expectedPin, fingerprint, rules)
        while (previews.size > 8) previews.remove(previews.keys.first())
        return preview
    }

    private suspend fun activate(ref: String, candidate: PendingRule) {
        val rule = candidate.rule
        checkRule(repository.activateValidated(rule.sourceId, ref, candidate.expectedRevision, rule.revision,
            candidate.json, now()), "源版本或订阅归属已变化")
        errors.value -= rule.sourceId
    }

    private fun failedUpdate(sourceId: String, error: SourceError): UpdateResult.Failed {
        errors.value += (sourceId to error)
        return UpdateResult.Failed(sourceId, error)
    }

    private suspend fun <T> locked(block: suspend () -> T): SourceResult<T> = lock.withLock {
        capture {
            ensureInitialized()
            block()
        }
    }

    private suspend fun <T> capture(block: suspend () -> T): SourceResult<T> = try {
        SourceResult.Success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: SubscriptionFailure) {
        SourceResult.Failure(error.error)
    } catch (error: InitializationFailure) {
        SourceResult.Failure(SourceError.Blocked(error.reason))
    } catch (error: RuleInvalid) {
        SourceResult.Failure(SourceError.RuleBroken(error.message ?: "订阅规则无效"))
    } catch (_: SerializationException) {
        SourceResult.Failure(SourceError.RuleBroken("订阅响应不是有效 JSON"))
    } catch (_: SQLiteException) {
        SourceResult.Failure(SourceError.Blocked("无法保存规则或读取规则库"))
    } catch (_: IOException) {
        SourceResult.Failure(SourceError.Blocked("订阅地址、编码或存储操作无效"))
    } catch (failure: Throwable) {
        logFailure("规则源操作失败", failure)
        SourceResult.Failure(SourceError.Blocked("规则源操作失败（${failure.javaClass.simpleName}）"))
    }

    private fun logFailure(message: String, failure: Throwable) {
        DiagnosticLog.e(TAG, message)
        diagnosticStackTrace(failure).lineSequence().filter { it.isNotEmpty() }.take(8).forEach {
            DiagnosticLog.e(TAG, it)
        }
    }

    private class InitializationFailure(val reason: String) : Exception(reason)
    private class SubscriptionFailure(val error: SourceError) : Exception()
    private class SubscriptionIndex(val publisher: String, val fingerprint: String?, val rules: List<IndexRule>)
    private class IndexRule(val sourceId: String, val remote: SubscriptionEntry? = null, val inline: RuleV1? = null)
    private class PendingRule(val rule: RuleV1, val json: String, val expectedRevision: String?)
    private class PendingSubscription(
        val preview: SubscriptionPreview,
        val expectedPin: String?,
        val fingerprint: String?,
        val rules: List<PendingRule>,
    )

    private companion object {
        const val TAG = "BtSource"
        const val UNSIGNED = "unsigned"
        fun pinKey(ref: String) = sha256Hex(ref.encodeToByteArray())
        fun trust(fingerprint: String?, publisher: String): SubscriptionTrust =
            if (fingerprint == null || fingerprint == UNSIGNED) SubscriptionTrust.Unsigned
            else SubscriptionTrust.Signed(publisher.ifBlank { "订阅发布者" }, fingerprint)

        fun checkPinnedFingerprint(pin: String?, received: String?) {
            checkRule(pin == null || pin == UNSIGNED || pin == received, "订阅公钥指纹变化，已保留现有版本")
        }
    }
}
