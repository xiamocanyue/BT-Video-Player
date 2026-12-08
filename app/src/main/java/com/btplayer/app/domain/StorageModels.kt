package com.btplayer.app.domain

data class DiskUsage(
    val logicalBytes: Long = 0,
    val allocatedBytes: Long = 0,
) {
    operator fun plus(other: DiskUsage) = DiskUsage(
        Math.addExact(logicalBytes, other.logicalBytes),
        Math.addExact(allocatedBytes, other.allocatedBytes),
    )
}

data class StorageCleanupSummary(
    val payload: DiskUsage,
    val metadata: DiskUsage,
    val subtitles: DiskUsage,
    val previews: DiskUsage,
    val covers: DiskUsage,
    val shareExports: DiskUsage,
    val unavailableVolumeIds: Set<String>,
) {
    val total: DiskUsage get() = payload + metadata + subtitles + previews + covers + shareExports
}
