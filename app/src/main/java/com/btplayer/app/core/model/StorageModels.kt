package com.btplayer.app.core.model

data class TorrentStorageIdentity(
    val volumeId: String,
    val torrentId: String,
    val storageGeneration: Long,
) {
    init {
        require(volumeId.isNotBlank())
        requireManagedSegment(torrentId)
        require(storageGeneration >= 0)
    }
}

data class StorageBreakdown(
    val ephemeralPayloadAllocatedBytes: Long,
    val previewCacheAllocatedBytes: Long,
    val coverCacheAllocatedBytes: Long,
    val pinnedPayloadAllocatedBytes: Long,
    val availableBytesByVolume: Map<String, Long>,
    val unavailableVolumeIds: Set<String>,
)
