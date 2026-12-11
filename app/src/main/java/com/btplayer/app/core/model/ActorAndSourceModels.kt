package com.btplayer.app.core.model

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
    val alternateSources: List<MediaRef> = emptyList(),
    val availability: ResourceAvailability = ResourceAvailability(),
    val uniqueMagnet: String? = null,
) {
    override fun toString(): String = "DiscoverFeedItem(exactCodeMatch=$exactCodeMatch)"
}

data class ResourceAvailability(val magnetCount: Int? = null)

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

data class MediaRef(val sourceId: String, val stableMediaId: String) {
    override fun toString(): String = "MediaRef(<redacted>)"
}

/** A compact handoff reference. Encode/decode and user confirmation are handled by the share flow. */
sealed interface SharePayload {
    data class Magnet(val aliases: Set<TorrentHashAlias>) : SharePayload
}
