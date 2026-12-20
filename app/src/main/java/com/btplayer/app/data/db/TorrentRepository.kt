package com.btplayer.app.data.db

import androidx.room.withTransaction
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.model.UserRunIntent
import java.util.UUID

data class VerifiedTorrentMetadata(
    /** Relative file name inside the surviving torrent's meta directory. */
    val storageRef: String,
    val title: String,
    val pieceLength: Int,
    val isPrivate: Boolean,
    val files: List<TorrentFileLayout>,
) {
    init {
        require(storageRef.isNotBlank() && storageRef != "." && storageRef != "..")
        require(storageRef.none { it == '/' || it == '\\' || it == '\u0000' })
        require(pieceLength > 0)
    }
}

sealed interface HybridMergeResult {
    data class Merged(val torrentId: String, val retiredStorage: TorrentStorageIdentity?) : HybridMergeResult
    data class Conflict(val reason: String) : HybridMergeResult
}

class TorrentRepository(private val db: BtPlayerDatabase) {
    private val torrents = db.torrents()
    private val history = db.playbackHistory()

    fun observeTorrents() = torrents.observeAll()
    fun observeHistory() = history.observeAll()
    suspend fun find(torrentId: String) = torrents.find(torrentId)
    suspend fun findByHash(kind: HashKind, hashBytes: ByteArray): TorrentEntity? =
        torrents.findAlias(kind, hashBytes)?.let { torrents.find(it.torrentId) }
    suspend fun aliases(torrentId: String) = torrents.aliases(torrentId)
    suspend fun files(torrentId: String) = torrents.files(torrentId)
    suspend fun findHistory(mediaKey: String) = history.find(mediaKey)
    suspend fun historyForTorrent(torrentId: String) = history.forTorrent(torrentId)

    suspend fun findOrCreate(
        kind: HashKind,
        hashBytes: ByteArray,
        volumeId: String,
        now: Long,
    ): TorrentEntity {
        require(hashBytes.size == kind.byteCount)
        val hash = hashBytes.copyOf()
        return db.withTransaction {
            val existing = torrents.findAlias(kind, hash)
            if (existing != null) {
                requireNotNull(torrents.find(existing.torrentId))
            } else {
                val torrent = TorrentEntity(
                    torrentId = UUID.randomUUID().toString(),
                    lifecycle = TorrentLifecycle.ADDING,
                    retention = RetentionIntent.PINNED,
                    userRunIntent = UserRunIntent.PAUSE,
                    storageVolumeId = volumeId,
                    storageGeneration = 0,
                    metadataRef = null,
                    title = "",
                    code = null,
                    coverPath = null,
                    totalBytes = null,
                    pieceLength = null,
                    isPrivate = null,
                    errorCode = null,
                    errorMessage = null,
                    createdAt = now,
                    updatedAt = now,
                    lastAccessAt = now,
                )
                torrents.insert(torrent)
                torrents.insertAlias(TorrentHashAliasEntity(kind, hash, torrent.torrentId))
                torrent
            }
        }
    }

    suspend fun markMetadataPending(identity: TorrentStorageIdentity, now: Long): Boolean = db.withTransaction {
        val current = findIdentity(identity) ?: return@withTransaction false
        if (current.lifecycle == TorrentLifecycle.METADATA_PENDING) return@withTransaction true
        if (current.lifecycle != TorrentLifecycle.ADDING) return@withTransaction false
        torrents.update(current.copy(lifecycle = TorrentLifecycle.METADATA_PENDING, updatedAt = now))
        true
    }

    suspend fun commitMetadata(
        identity: TorrentStorageIdentity,
        metadata: VerifiedTorrentMetadata,
        now: Long,
    ): Boolean {
        val layout = checkedLayout(metadata)
        return db.withTransaction {
            val current = findIdentity(identity) ?: return@withTransaction false
            if (!current.acceptsMetadata()) return@withTransaction false
            val existing = torrents.files(current.torrentId)
            if (!matchesLayout(existing, layout)) return@withTransaction false
            commitLayout(current, metadata, layout, existing, now)
            true
        }
    }

    /**
     * The coordinator supplies both hashes from verified hybrid metadata and owns the runtime handles.
     * It stages metadata in the surviving task's meta directory and quiesces the retiring task first.
     * A successful retirement returns the identity of the old directory for storage reconciliation.
     */
    suspend fun mergeHybrid(
        keep: TorrentStorageIdentity,
        duplicate: TorrentStorageIdentity?,
        v1: ByteArray,
        v2: ByteArray,
        metadata: VerifiedTorrentMetadata,
        now: Long,
    ): HybridMergeResult {
        require(duplicate?.torrentId != keep.torrentId)
        require(v1.size == HashKind.V1.byteCount && v2.size == HashKind.V2.byteCount)
        val verifiedHashes = mapOf(HashKind.V1 to v1.copyOf(), HashKind.V2 to v2.copyOf())
        val layout = checkedLayout(metadata)
        return db.withTransaction {
            val survivor = findIdentity(keep)
            val retired = duplicate?.let { findIdentity(it) }
            if (survivor == null || !survivor.acceptsMetadata() ||
                (duplicate != null && (retired == null || !retired.acceptsMetadata()))
            ) return@withTransaction HybridMergeResult.Conflict("Task state or storage generation changed")

            val keepAliases = torrents.aliases(keep.torrentId)
            val duplicateAliases = retired?.let { torrents.aliases(it.torrentId) }.orEmpty()
            if (keepAliases.isEmpty() || (retired != null && duplicateAliases.isEmpty()) ||
                (keepAliases + duplicateAliases).any {
                    !it.hashBytes.contentEquals(verifiedHashes.getValue(it.hashKind))
                }
            ) return@withTransaction HybridMergeResult.Conflict("Stored aliases differ from verified hashes")

            val owners = setOfNotNull(keep.torrentId, retired?.torrentId)
            val presentKinds = mutableSetOf<HashKind>()
            for ((kind, bytes) in verifiedHashes) {
                val alias = torrents.findAlias(kind, bytes) ?: continue
                if (alias.torrentId !in owners) {
                    return@withTransaction HybridMergeResult.Conflict("Verified alias belongs to another task")
                }
                presentKinds += kind
            }

            val keepFiles = torrents.files(keep.torrentId)
            val duplicateFiles = retired?.let { torrents.files(it.torrentId) }.orEmpty()
            if (!matchesLayout(keepFiles, layout) || !matchesLayout(duplicateFiles, layout)) {
                return@withTransaction HybridMergeResult.Conflict("Stored file layout differs from hybrid metadata")
            }

            val merged = if (retired == null) survivor else {
                val promoted = survivor.retention == RetentionIntent.EPHEMERAL &&
                    retired.retention == RetentionIntent.PINNED
                survivor.copy(
                    retention = if (promoted) retired.retention else survivor.retention,
                    userRunIntent = if (promoted) retired.userRunIntent else survivor.userRunIntent,
                    lastAccessAt = maxOf(survivor.lastAccessAt, retired.lastAccessAt),
                )
            }
            commitLayout(merged, metadata, layout, keepFiles + duplicateFiles, now)
            if (retired != null) {
                torrents.moveAliases(retired.torrentId, survivor.torrentId)
                for (entry in history.forTorrent(retired.torrentId)) {
                    val key = PlaybackMediaKey.Bt(survivor.torrentId, requireNotNull(entry.fileIndex)).encoded
                    val previous = history.find(key)
                    if (previous == null || entry.updatedAt > previous.updatedAt) {
                        history.upsert(entry.copy(torrentId = survivor.torrentId, mediaKey = key))
                    }
                    history.delete(entry.mediaKey)
                }
                torrents.delete(retired.torrentId)
            }
            for ((kind, bytes) in verifiedHashes) {
                if (kind !in presentKinds) {
                    torrents.insertAlias(TorrentHashAliasEntity(kind, bytes, survivor.torrentId))
                }
            }
            HybridMergeResult.Merged(survivor.torrentId, duplicate)
        }
    }

    suspend fun pinDownload(
        identity: TorrentStorageIdentity,
        selectedFileIndices: Set<Int>,
        now: Long,
        runIntent: UserRunIntent = UserRunIntent.RUN,
    ): Boolean = db.withTransaction {
        val current = findIdentity(identity) ?: return@withTransaction false
        if (current.lifecycle != TorrentLifecycle.READY) return@withTransaction false
        val files = torrents.files(current.torrentId)
        require(selectedFileIndices.isNotEmpty())
        require(selectedFileIndices.all { index -> files.any { it.fileIndex == index && !it.isPadding } })
        torrents.upsertFiles(files.map { it.copy(selectedForDownload = it.fileIndex in selectedFileIndices) })
        torrents.update(current.copy(
            retention = RetentionIntent.PINNED,
            userRunIntent = runIntent,
            updatedAt = now,
        ))
        true
    }

    suspend fun setRunIntent(identity: TorrentStorageIdentity, intent: UserRunIntent, now: Long): Boolean =
        db.withTransaction {
            val current = findIdentity(identity) ?: return@withTransaction false
            if (!current.acceptsMetadata()) return@withTransaction false
            torrents.update(current.copy(userRunIntent = intent, updatedAt = now))
            true
        }

    suspend fun migrateLegacyTorrent(identity: TorrentStorageIdentity, selected: Set<Int>, now: Long) =
        db.withTransaction {
            val record = findIdentity(identity) ?: return@withTransaction
            if (record.retention != RetentionIntent.EPHEMERAL) return@withTransaction
            val files = torrents.files(record.torrentId)
            if (files.isNotEmpty()) torrents.upsertFiles(files.map {
                it.copy(selectedForDownload = !it.isPadding && it.fileIndex in selected)
            })
            torrents.update(record.copy(retention = RetentionIntent.PINNED, userRunIntent = UserRunIntent.PAUSE, updatedAt = now))
        }

    suspend fun setMissingCover(identity: TorrentStorageIdentity, path: String, now: Long): Boolean =
        db.withTransaction {
            val current = findIdentity(identity) ?: return@withTransaction false
            if (current.lifecycle != TorrentLifecycle.READY || current.coverPath != null) return@withTransaction false
            torrents.update(current.copy(coverPath = path, updatedAt = now))
            true
        }

    /** Clears a cover whose file is gone so it can be rebuilt. Unlike [setMissingCover] the stored path must match. */
    suspend fun clearMissingCover(identity: TorrentStorageIdentity, path: String, now: Long): Boolean =
        db.withTransaction {
            val current = findIdentity(identity) ?: return@withTransaction false
            if (current.coverPath != path) return@withTransaction false
            torrents.update(current.copy(coverPath = null, updatedAt = now))
            true
        }

    /** Every cover path a torrent row or a history row still points at; the cache sweep must keep these files. */
    suspend fun referencedCoverPaths(): Set<String> = db.withTransaction {
        torrents.coverPaths().toSet() + history.coverPaths()
    }

    /** Re-keys this torrent's history under [newId] in one transaction. On a key conflict the newer entry wins. */
    suspend fun moveHistoryToTorrent(oldId: String, newId: String) {
        if (oldId == newId) return
        db.withTransaction {
            for (entry in history.forTorrent(oldId)) {
                val key = PlaybackMediaKey.Bt(newId, requireNotNull(entry.fileIndex)).encoded
                val previous = history.find(key)
                if (previous == null || entry.updatedAt > previous.updatedAt) {
                    history.upsert(entry.copy(torrentId = newId, mediaKey = key))
                }
                history.delete(entry.mediaKey)
            }
        }
    }

    /** Persist before denying new references and draining native readers. */
    suspend fun markDeleting(identity: TorrentStorageIdentity, now: Long, forget: Boolean = false): Boolean = db.withTransaction {
        val current = findIdentity(identity) ?: return@withTransaction false
        if (current.lifecycle == TorrentLifecycle.DELETED && !forget) return@withTransaction false
        if (current.lifecycle != TorrentLifecycle.DELETING || (forget && !current.forgetRequested)) {
            torrents.update(current.copy(
                lifecycle = if (current.lifecycle == TorrentLifecycle.DELETED) current.lifecycle else TorrentLifecycle.DELETING,
                forgetRequested = forget || current.forgetRequested,
                updatedAt = now,
            ))
        }
        true
    }

    /**
     * Commit after closing handles and removing the old payload. Advance the directory marker
     * to the returned identity before redownloading. Room is authoritative during recovery.
     */
    suspend fun markDeletedKeepIdentity(
        identity: TorrentStorageIdentity,
        now: Long,
        removedCover: String? = null,
    ): TorrentStorageIdentity? =
        db.withTransaction {
            val current = torrents.find(identity.torrentId) ?: return@withTransaction null
            if (current.storageVolumeId != identity.volumeId) return@withTransaction null
            if (current.lifecycle == TorrentLifecycle.DELETED &&
                current.storageGeneration > 0 && current.storageGeneration - 1 == identity.storageGeneration
            ) return@withTransaction current.storageIdentity()
            if (!current.matchesIdentity(identity) || current.lifecycle != TorrentLifecycle.DELETING) {
                return@withTransaction null
            }
            val deleted = current.copy(
                lifecycle = TorrentLifecycle.DELETED,
                storageGeneration = Math.incrementExact(current.storageGeneration),
                userRunIntent = UserRunIntent.PAUSE,
                coverPath = current.coverPath?.takeUnless { it == removedCover },
                errorCode = null,
                errorMessage = null,
                updatedAt = now,
            )
            torrents.update(deleted)
            deleted.storageIdentity()
        }

    suspend fun prepareRedownload(
        identity: TorrentStorageIdentity, now: Long, intent: UserRunIntent,
    ): TorrentStorageIdentity? =
        db.withTransaction {
            val current = findIdentity(identity) ?: return@withTransaction null
            if (current.lifecycle != TorrentLifecycle.DELETED || current.forgetRequested) return@withTransaction null
            torrents.update(current.copy(
                lifecycle = if (current.metadataRef == null) TorrentLifecycle.ADDING else TorrentLifecycle.READY,
                userRunIntent = intent,
                updatedAt = now,
                lastAccessAt = now,
            ))
            identity
        }

    /** Call after removing the remaining managed metadata and task-owned assets. */
    suspend fun forget(identity: TorrentStorageIdentity): Boolean = db.withTransaction {
        val current = torrents.find(identity.torrentId) ?: return@withTransaction true
        if (!current.matchesIdentity(identity) || current.lifecycle != TorrentLifecycle.DELETED) {
            return@withTransaction false
        }
        torrents.delete(identity.torrentId) == 1
    }

    suspend fun saveHistory(entry: PlaybackHistoryEntity): Boolean = db.withTransaction {
        val current = history.find(entry.mediaKey)
        if (current != null && current.updatedAt > entry.updatedAt) return@withTransaction false
        if (entry.torrentId != null) {
            val owner = torrents.find(entry.torrentId) ?: return@withTransaction false
            if (owner.lifecycle != TorrentLifecycle.READY || owner.forgetRequested) return@withTransaction false
        }
        history.upsert(entry.copy(torrentMagnet = entry.torrentMagnet ?: current?.torrentMagnet))
        true
    }

    suspend fun archiveTorrentHistory(torrentId: String, magnet: String?, covers: Map<String, String?>) = db.withTransaction {
        for (entry in history.forTorrent(torrentId)) {
            val cover = if (entry.mediaKey in covers) covers[entry.mediaKey] else entry.coverPath
            history.upsert(entry.copy(coverPath = cover, torrentMagnet = magnet ?: entry.torrentMagnet))
        }
    }

    suspend fun deleteHistory(mediaKey: String) {
        history.delete(mediaKey)
    }

    suspend fun clearAllHistory() {
        history.deleteAll()
    }

    private suspend fun findIdentity(identity: TorrentStorageIdentity) =
        torrents.find(identity.torrentId)?.takeIf { it.matchesIdentity(identity) }

    private fun TorrentEntity.matchesIdentity(identity: TorrentStorageIdentity) =
        storageVolumeId == identity.volumeId && storageGeneration == identity.storageGeneration

    private fun TorrentEntity.acceptsMetadata() =
        lifecycle != TorrentLifecycle.DELETING && lifecycle != TorrentLifecycle.DELETED

    private fun checkedLayout(metadata: VerifiedTorrentMetadata): List<TorrentFileLayout> {
        val layout = metadata.files.sortedBy { it.fileIndex }
        require(layout.isNotEmpty() && layout.withIndex().all { (index, file) -> file.fileIndex == index })
        return layout
    }

    private fun matchesLayout(existing: List<TorrentFileEntity>, layout: List<TorrentFileLayout>) =
        existing.isEmpty() || existing.map { it.layout() } == layout

    private suspend fun commitLayout(
        current: TorrentEntity,
        metadata: VerifiedTorrentMetadata,
        layout: List<TorrentFileLayout>,
        previous: List<TorrentFileEntity>,
        now: Long,
    ) {
        val selected = previous.filter { it.selectedForDownload }.mapTo(mutableSetOf()) { it.fileIndex }
        val files = layout.map { file ->
            TorrentFileEntity(
                current.torrentId, file.fileIndex, file.relativePath, file.sizeBytes, file.isPadding,
                !file.isPadding && file.fileIndex in selected,
            )
        }
        torrents.upsertFiles(files)
        torrents.update(current.copy(
            lifecycle = TorrentLifecycle.READY,
            metadataRef = metadata.storageRef,
            title = metadata.title,
            totalBytes = layout.fold(0L) { total, file -> Math.addExact(total, file.sizeBytes) },
            pieceLength = metadata.pieceLength,
            isPrivate = metadata.isPrivate,
            errorCode = null,
            errorMessage = null,
            updatedAt = now,
        ))
    }
}
