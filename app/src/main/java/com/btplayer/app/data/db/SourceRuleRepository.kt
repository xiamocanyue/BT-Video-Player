package com.btplayer.app.data.db

import androidx.room.withTransaction
import com.btplayer.app.core.model.SourceOriginKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class SourceRuleRepository(private val db: BtPlayerDatabase) {
    private val rules = db.sourceRules()

    fun observeRules() = rules.observeAll()
    suspend fun find(sourceId: String) = rules.find(sourceId)

    /** Call after source identity, signature and semantic validation in the rule engine. */
    suspend fun activateValidated(
        sourceId: String,
        originKind: SourceOriginKind,
        subscriptionRef: String?,
        expectedRevision: String?,
        revision: String,
        ruleJson: String,
        now: Long,
    ): Boolean {
        require(sourceId.isNotBlank() && revision.isNotBlank())
        require(Json.parseToJsonElement(ruleJson) is JsonObject)
        require(originKind != SourceOriginKind.SUBSCRIPTION || !subscriptionRef.isNullOrBlank())
        return db.withTransaction {
            val current = rules.find(sourceId)
            if (current?.activeRevision != expectedRevision) return@withTransaction false
            if (current == null) {
                rules.insert(SourceRuleEntity(
                    sourceId, true, originKind, subscriptionRef, revision, ruleJson, null, null, now,
                ))
            } else {
                if (current.originKind != originKind || current.subscriptionRef != subscriptionRef) {
                    return@withTransaction false
                }
                if (revision == current.activeRevision) return@withTransaction ruleJson == current.activeRuleJson
                if (revision == current.previousRevision && ruleJson != current.previousRuleJson) {
                    return@withTransaction false
                }
                rules.update(current.copy(
                    activeRevision = revision,
                    activeRuleJson = ruleJson,
                    previousRevision = current.activeRevision,
                    previousRuleJson = current.activeRuleJson,
                    updatedAt = now,
                ))
            }
            true
        }
    }

    suspend fun rollback(sourceId: String, expectedRevision: String, now: Long): Boolean =
        db.withTransaction {
            val current = rules.find(sourceId) ?: return@withTransaction false
            if (current.activeRevision != expectedRevision) return@withTransaction false
            val previousRevision = current.previousRevision ?: return@withTransaction false
            val previousRuleJson = current.previousRuleJson ?: return@withTransaction false
            rules.update(current.copy(
                activeRevision = previousRevision,
                activeRuleJson = previousRuleJson,
                previousRevision = null,
                previousRuleJson = null,
                updatedAt = now,
            ))
            true
        }

    suspend fun setEnabled(sourceId: String, enabled: Boolean, now: Long): Boolean =
        db.withTransaction {
            val current = rules.find(sourceId) ?: return@withTransaction false
            rules.update(current.copy(enabled = enabled, updatedAt = now))
            true
        }
}
