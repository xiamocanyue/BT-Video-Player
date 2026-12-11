package com.btplayer.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.btplayer.app.core.model.HashKind
import kotlinx.coroutines.flow.Flow

@Dao
interface TorrentDao {
    @Query("SELECT * FROM torrents ORDER BY lastAccessAt DESC, torrentId")
    fun observeAll(): Flow<List<TorrentEntity>>

    @Query("SELECT * FROM torrents WHERE torrentId = :torrentId")
    suspend fun find(torrentId: String): TorrentEntity?

    @Query("SELECT * FROM torrent_hash_aliases WHERE hashKind = :kind AND hashBytes = :hash")
    suspend fun findAlias(kind: HashKind, hash: ByteArray): TorrentHashAliasEntity?

    @Query("SELECT * FROM torrent_hash_aliases WHERE torrentId = :torrentId")
    suspend fun aliases(torrentId: String): List<TorrentHashAliasEntity>

    @Query("SELECT * FROM torrent_files WHERE torrentId = :torrentId ORDER BY fileIndex")
    suspend fun files(torrentId: String): List<TorrentFileEntity>

    @Insert
    suspend fun insert(torrent: TorrentEntity)

    @Insert
    suspend fun insertAlias(alias: TorrentHashAliasEntity)

    @Update
    suspend fun update(torrent: TorrentEntity)

    @Upsert
    suspend fun upsertFiles(files: List<TorrentFileEntity>)

    @Query("UPDATE torrent_hash_aliases SET torrentId = :keepId WHERE torrentId = :duplicateId")
    suspend fun moveAliases(duplicateId: String, keepId: String)

    @Query("DELETE FROM torrents WHERE torrentId = :torrentId")
    suspend fun delete(torrentId: String): Int

    @Query("SELECT coverPath FROM torrents WHERE coverPath IS NOT NULL")
    suspend fun coverPaths(): List<String>
}

@Dao
interface PlaybackHistoryDao {
    @Query("SELECT * FROM playback_history ORDER BY updatedAt DESC, mediaKey")
    fun observeAll(): Flow<List<PlaybackHistoryEntity>>

    @Query("SELECT * FROM playback_history WHERE mediaKey = :mediaKey")
    suspend fun find(mediaKey: String): PlaybackHistoryEntity?

    @Query("SELECT * FROM playback_history WHERE torrentId = :torrentId")
    suspend fun forTorrent(torrentId: String): List<PlaybackHistoryEntity>

    @Upsert
    suspend fun upsert(entry: PlaybackHistoryEntity)

    @Query("DELETE FROM playback_history WHERE mediaKey = :mediaKey")
    suspend fun delete(mediaKey: String): Int

    @Query("DELETE FROM playback_history")
    suspend fun deleteAll(): Int

    @Query("SELECT coverPath FROM playback_history WHERE coverPath IS NOT NULL")
    suspend fun coverPaths(): List<String>
}

@Dao
interface SourceRuleDao {
    @Query("SELECT * FROM source_rules ORDER BY sourceId")
    fun observeAll(): Flow<List<SourceRuleEntity>>

    @Query("SELECT * FROM source_rules WHERE sourceId = :sourceId")
    suspend fun find(sourceId: String): SourceRuleEntity?

    @Query("SELECT * FROM source_rules ORDER BY sourceId")
    suspend fun all(): List<SourceRuleEntity>

    @Upsert
    suspend fun upsert(rule: SourceRuleEntity)

    @Query("DELETE FROM source_rules WHERE sourceId = :sourceId")
    suspend fun delete(sourceId: String)
}
