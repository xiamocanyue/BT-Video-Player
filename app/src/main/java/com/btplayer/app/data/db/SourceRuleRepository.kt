package com.btplayer.app.data.db

import androidx.room.withTransaction
import com.btplayer.app.core.model.SourceOriginKind

internal class RuleActivation(val sourceId: String, val expectedRevision: String?, val revision: String, val json: String)

class SourceRuleRepository internal constructor(
    private val rules: SourceRuleDao,
    private val transaction: suspend (suspend () -> Boolean) -> Boolean,
) {
    constructor(db: BtPlayerDatabase) : this(db.sourceRules(), { action -> db.withTransaction { action() } })

    fun observeRules() = rules.observeAll()
    suspend fun find(sourceId: String) = rules.find(sourceId)
    suspend fun all() = rules.all()

    suspend fun syncBuiltins(pack: Map<String, Pair<String, String>>, now: Long, removeMissing: Boolean = true) {
        transaction {
            val existing = rules.all().associateBy { it.sourceId }
            for ((id, current) in existing) {
                if (!removeMissing || id in pack || current.builtinRevision == null) continue
                if (current.subscriptionRevision == null) rules.delete(id) else {
                    rules.upsert(current.copy(builtinRevision = null, builtinRuleJson = null,
                        preferredOrigin = SourceOriginKind.SUBSCRIPTION, updatedAt = now))
                }
            }
            for ((id, version) in pack) {
                val (revision, json) = version
                val row = existing[id] ?: newSource(id, now)
                if (row.builtinRevision != revision || row.builtinRuleJson != json) {
                    rules.upsert(row.copy(builtinRevision = revision, builtinRuleJson = json, updatedAt = now))
                }
            }
            true
        }
    }

    /** Invoked with a verified, decoded rule and the subscription revision observed before downloading. */
    suspend fun activateValidated(
        sourceId: String,
        subscriptionRef: String,
        expectedRevision: String?,
        revision: String,
        ruleJson: String,
        now: Long,
    ): Boolean = activateBatch(subscriptionRef, listOf(RuleActivation(sourceId, expectedRevision, revision, ruleJson)), now)

    internal suspend fun activateBatch(
        subscriptionRef: String,
        versions: List<RuleActivation>,
        now: Long,
    ): Boolean = transaction {
        val changes = mutableListOf<SourceRuleEntity>()
        for (version in versions) {
            val row = rules.find(version.sourceId) ?: newSource(version.sourceId, now)
            if (row.subscriptionRevision != version.expectedRevision ||
                (row.subscriptionRef != null && row.subscriptionRef != subscriptionRef)) return@transaction false
            if (row.subscriptionRevision == version.revision) {
                if (row.subscriptionRuleJson != version.json) return@transaction false
                continue
            }
            if (row.rollbackRevision == version.revision && row.rollbackRuleJson != version.json) return@transaction false
            changes += row.copy(
                subscriptionRef = subscriptionRef,
                subscriptionRevision = version.revision,
                subscriptionRuleJson = version.json,
                rollbackRevision = row.subscriptionRevision,
                rollbackRuleJson = row.subscriptionRuleJson,
                updatedAt = now,
            )
        }
        changes.forEach { rules.upsert(it) }
        true
    }

    suspend fun rollback(sourceId: String, expectedRevision: String, now: Long): Boolean = transaction {
        val row = rules.find(sourceId) ?: return@transaction false
        if (row.originKind != SourceOriginKind.SUBSCRIPTION || row.subscriptionRevision != expectedRevision ||
            row.rollbackRevision == null || row.rollbackRuleJson == null) return@transaction false
        rules.upsert(row.copy(
            subscriptionRevision = row.rollbackRevision,
            subscriptionRuleJson = row.rollbackRuleJson,
            rollbackRevision = null,
            rollbackRuleJson = null,
            updatedAt = now,
        ))
        true
    }

    suspend fun selectOrigin(sourceId: String, origin: SourceOriginKind, now: Long): Boolean = transaction {
        val row = rules.find(sourceId) ?: return@transaction false
        val available = when (origin) {
            SourceOriginKind.BUILTIN -> row.builtinRevision
            SourceOriginKind.SUBSCRIPTION -> row.subscriptionRevision
        }
        if (available == null) return@transaction false
        rules.upsert(row.copy(preferredOrigin = origin, updatedAt = now))
        true
    }

    suspend fun setEnabled(sourceId: String, enabled: Boolean, now: Long): Boolean = transaction {
        val row = rules.find(sourceId) ?: return@transaction false
        rules.upsert(row.copy(enabled = enabled, updatedAt = now))
        true
    }

    private fun newSource(id: String, now: Long) = SourceRuleEntity(
        id, true, null, null, null, null, null, null, null, null, now,
    )
}
