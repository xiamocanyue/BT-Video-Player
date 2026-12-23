package com.btplayer.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.core.model.requireManagedSegment

@Entity(tableName = "torrents")
data class TorrentEntity(
    @PrimaryKey val torrentId: String,
    val lifecycle: TorrentLifecycle,
    val retention: RetentionIntent,
    val userRunIntent: UserRunIntent,
    val storageVolumeId: String,
    val storageGeneration: Long,
    val metadataRef: String?,
    val title: String,
    val code: String?,
    val coverPath: String?,
    val totalBytes: Long?,
    val pieceLength: Int?,
    val isPrivate: Boolean?,
    val errorCode: String?,
    val errorMessage: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessAt: Long,
    @ColumnInfo(defaultValue = "0") val forgetRequested: Boolean = false,
) {
    init {
        requireManagedSegment(torrentId)
        require(storageVolumeId.isNotBlank() && storageGeneration >= 0)
    }

    fun storageIdentity() = TorrentStorageIdentity(storageVolumeId, torrentId, storageGeneration)
}

@Entity(
    tableName = "torrent_hash_aliases",
    primaryKeys = ["hashKind", "hashBytes"],
    indices = [Index(value = ["torrentId", "hashKind"], unique = true)],
    foreignKeys = [ForeignKey(
        entity = TorrentEntity::class,
        parentColumns = ["torrentId"],
        childColumns = ["torrentId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
class TorrentHashAliasEntity(
    val hashKind: HashKind,
    val hashBytes: ByteArray,
    val torrentId: String,
) {
    init {
        require(hashBytes.size == hashKind.byteCount)
    }
}

@Entity(
    tableName = "torrent_files",
    primaryKeys = ["torrentId", "fileIndex"],
    foreignKeys = [ForeignKey(
        entity = TorrentEntity::class,
        parentColumns = ["torrentId"],
        childColumns = ["torrentId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class TorrentFileEntity(
    val torrentId: String,
    val fileIndex: Int,
    val relativePath: String,
    val sizeBytes: Long,
    val isPadding: Boolean,
    val selectedForDownload: Boolean,
) {
    fun layout() = TorrentFileLayout(fileIndex, relativePath, sizeBytes, isPadding)
}

@Entity(
    tableName = "playback_history",
    indices = [Index(value = ["torrentId", "fileIndex"])],
)
data class PlaybackHistoryEntity(
    @PrimaryKey val mediaKey: String,
    val torrentId: String? = null,
    val fileIndex: Int? = null,
    val localUri: String? = null,
    val positionMs: Long,
    val durationMs: Long?,
    val title: String,
    val coverPath: String?,
    val updatedAt: Long,
    val torrentMagnet: String? = null,
) {
    init {
        require(positionMs >= 0 && (durationMs == null || durationMs >= 0))
        require((torrentId == null) == (fileIndex == null))
        require(torrentId == null || localUri == null)
        when {
            torrentId != null -> require(PlaybackMediaKey.parse(mediaKey) == PlaybackMediaKey.Bt(torrentId, requireNotNull(fileIndex)))
            localUri != null -> require(PlaybackMediaKey.parse(mediaKey) is PlaybackMediaKey.Local && localUri.isNotBlank())
            else -> require(PlaybackMediaKey.parse(mediaKey) is PlaybackMediaKey.Online && torrentMagnet == null)
        }
    }
}

@Entity(tableName = "source_rules")
data class SourceRuleEntity(
    @PrimaryKey val sourceId: String,
    val enabled: Boolean,
    val preferredOrigin: SourceOriginKind?,
    val builtinRevision: String?,
    val builtinRuleJson: String?,
    val subscriptionRef: String?,
    val subscriptionRevision: String?,
    val subscriptionRuleJson: String?,
    val rollbackRevision: String?,
    val rollbackRuleJson: String?,
    val updatedAt: Long,
) {
    val originKind: SourceOriginKind
        get() = when {
            builtinRevision == null -> SourceOriginKind.SUBSCRIPTION
            subscriptionRevision == null -> SourceOriginKind.BUILTIN
            else -> preferredOrigin ?: SourceOriginKind.SUBSCRIPTION
        }

    val activeRevision: String
        get() = checkNotNull(if (originKind == SourceOriginKind.BUILTIN) builtinRevision else subscriptionRevision)

    val activeRuleJson: String
        get() = checkNotNull(if (originKind == SourceOriginKind.BUILTIN) builtinRuleJson else subscriptionRuleJson)

    override fun toString() = "SourceRuleEntity(origin=$originKind, enabled=$enabled)"
}
