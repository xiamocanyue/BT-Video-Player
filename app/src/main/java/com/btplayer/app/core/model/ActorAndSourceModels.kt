package com.btplayer.app.core.model

data class FollowedActorItem(
    val sourceId: String,
    val actorKey: String,
    val displayName: String,
    val profileRef: String,
    val avatarRef: String?,
    val lastSeenReleaseId: String?,
    val latestObservedReleaseId: String?,
    val lastCheckedAt: Long?,
) {
    val hasNewRelease: Boolean
        get() = latestObservedReleaseId != null && latestObservedReleaseId != lastSeenReleaseId
}

enum class SourceOriginKind { BUILTIN, SUBSCRIPTION }

data class SourceRuleSummary(
    val sourceId: String,
    val enabled: Boolean,
    val originKind: SourceOriginKind,
    val activeRevision: String,
    val previousRevision: String?,
    val updatedAt: Long,
)

data class DiscoverFeedItem(
    val sourceId: String,
    val stableMediaId: String,
    val title: String,
    val code: String? = null,
    val coverRef: String? = null,
    val detailRef: String? = null,
)

/** A compact handoff reference. Encode/decode and user confirmation are handled by the share flow. */
sealed interface SharePayload {
    data class Magnet(val aliases: Set<TorrentHashAlias>) : SharePayload
    data class SourceMedia(
        val sourceId: String,
        val stableMediaId: String,
        val version: Int = 1,
    ) : SharePayload
}
