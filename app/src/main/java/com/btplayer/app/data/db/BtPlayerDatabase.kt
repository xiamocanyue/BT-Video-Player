package com.btplayer.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent

@Database(
    entities = [
        TorrentEntity::class,
        TorrentHashAliasEntity::class,
        TorrentFileEntity::class,
        PlaybackHistoryEntity::class,
        SourceRuleEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
@TypeConverters(DatabaseConverters::class)
abstract class BtPlayerDatabase : RoomDatabase() {
    abstract fun torrents(): TorrentDao
    abstract fun playbackHistory(): PlaybackHistoryDao
    abstract fun sourceRules(): SourceRuleDao

    companion object {
        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE torrents ADD COLUMN forgetRequested INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""
                    CREATE TABLE playback_history_v2 (
                        mediaKey TEXT NOT NULL PRIMARY KEY, torrentId TEXT, fileIndex INTEGER, localUri TEXT,
                        sourceId TEXT, stableMediaId TEXT, positionMs INTEGER NOT NULL, durationMs INTEGER,
                        title TEXT NOT NULL, coverPath TEXT, updatedAt INTEGER NOT NULL, torrentMagnet TEXT
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO playback_history_v2
                        (mediaKey, torrentId, fileIndex, localUri, sourceId, stableMediaId, positionMs,
                         durationMs, title, coverPath, updatedAt)
                    SELECT mediaKey, torrentId, fileIndex, localUri, sourceId, stableMediaId, positionMs,
                           durationMs, title, coverPath, updatedAt FROM playback_history
                """.trimIndent())
                db.execSQL("DROP TABLE playback_history")
                db.execSQL("ALTER TABLE playback_history_v2 RENAME TO playback_history")
                db.execSQL("CREATE INDEX index_playback_history_torrentId_fileIndex ON playback_history (torrentId, fileIndex)")
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS followed_actors")
                db.execSQL("DELETE FROM playback_history WHERE mediaKey GLOB 'ONLINE:*'")
                db.execSQL("""
                    CREATE TABLE playback_history_v3 (
                        mediaKey TEXT NOT NULL PRIMARY KEY, torrentId TEXT, fileIndex INTEGER, localUri TEXT,
                        positionMs INTEGER NOT NULL, durationMs INTEGER, title TEXT NOT NULL, coverPath TEXT,
                        updatedAt INTEGER NOT NULL, torrentMagnet TEXT
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO playback_history_v3
                        (mediaKey, torrentId, fileIndex, localUri, positionMs, durationMs,
                         title, coverPath, updatedAt, torrentMagnet)
                    SELECT mediaKey, torrentId, fileIndex, localUri, positionMs, durationMs,
                           title, coverPath, updatedAt, torrentMagnet FROM playback_history
                """.trimIndent())
                db.execSQL("DROP TABLE playback_history")
                db.execSQL("ALTER TABLE playback_history_v3 RENAME TO playback_history")
                db.execSQL("CREATE INDEX index_playback_history_torrentId_fileIndex ON playback_history (torrentId, fileIndex)")
            }
        }

        fun open(context: Context): BtPlayerDatabase = Room.databaseBuilder(
            context.applicationContext,
            BtPlayerDatabase::class.java,
            "btplayer.db",
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
}

typealias BTPlayerDatabase = BtPlayerDatabase

class DatabaseConverters {
    @TypeConverter fun lifecycleToString(value: TorrentLifecycle): String = value.name
    @TypeConverter fun stringToLifecycle(value: String): TorrentLifecycle = TorrentLifecycle.valueOf(value)
    @TypeConverter fun retentionToString(value: RetentionIntent): String = value.name
    @TypeConverter fun stringToRetention(value: String): RetentionIntent = RetentionIntent.valueOf(value)
    @TypeConverter fun runIntentToString(value: UserRunIntent): String = value.name
    @TypeConverter fun stringToRunIntent(value: String): UserRunIntent = UserRunIntent.valueOf(value)
    @TypeConverter fun hashKindToString(value: HashKind): String = value.name
    @TypeConverter fun stringToHashKind(value: String): HashKind = HashKind.valueOf(value)
    @TypeConverter fun originKindToString(value: SourceOriginKind): String = value.name
    @TypeConverter fun stringToOriginKind(value: String): SourceOriginKind = SourceOriginKind.valueOf(value)
}
