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
    val cover: CoverRef? = null,
    val exactCodeMatch: Boolean = false,
    val alternateSources: List<SharePayload.SourceMedia> = emptyList(),
    val availability: ResourceAvailability = ResourceAvailability(),
    val uniqueMagnet: String? = null,
) {
    override fun toString(): String = "DiscoverFeedItem(exactCodeMatch=$exactCodeMatch)"
}

data class ResourceAvailability(val magnetCount: Int? = null, val online: Boolean? = null)

data class ActorRef(val sourceId: String, val actorKey: String) {
    override fun toString(): String = "ActorRef(<redacted>)"
}

data class ActorCandidate(
    val sourceId: String,
    val actorKey: String,
    val name: String,
    val avatar: CoverRef? = null,
    val alternateSources: List<ActorRef> = emptyList(),
) {
    override fun toString(): String = "ActorCandidate(<redacted>)"
}

data class CoverRef(val sourceId: String, val url: String) {
    override fun toString(): String = "CoverRef(<redacted>)"
}

/** An internal rule-produced identifier. Never use a resolved URL as a stream reference. */
data class StreamRef(val opaqueId: String) {
    init {
        require(opaqueId.matches(OPAQUE_ID)) { "Invalid stream reference" }
    }

    override fun toString(): String = "StreamRef(<redacted>)"

    private companion object {
        val OPAQUE_ID = Regex("[A-Za-z0-9_.-]{1,256}")
    }
}

/** A compact handoff reference. Encode/decode and user confirmation are handled by the share flow. */
sealed interface SharePayload {
    data class Magnet(val aliases: Set<TorrentHashAlias>) : SharePayload
    data class SourceMedia(
        val sourceId: String,
        val stableMediaId: String,
        val version: Int = 1,
    ) : SharePayload
}
