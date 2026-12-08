package com.btplayer.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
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
        FollowedActorEntity::class,
        SourceRuleEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(DatabaseConverters::class)
abstract class BtPlayerDatabase : RoomDatabase() {
    abstract fun torrents(): TorrentDao
    abstract fun playbackHistory(): PlaybackHistoryDao
    abstract fun followedActors(): FollowedActorDao
    abstract fun sourceRules(): SourceRuleDao

    companion object {
        fun open(context: Context): BtPlayerDatabase = Room.databaseBuilder(
            context.applicationContext,
            BtPlayerDatabase::class.java,
            "btplayer.db",
        ).build()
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
