package com.btplayer.app.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import com.btplayer.app.engine.assertEquals
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class Migration2To3Test {
    fun rebuildsHistoryAndPreservesOfflineData() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.execute("PRAGMA foreign_keys = ON")
            db.createFromRoomSchema(2)
            db.execute("""
                INSERT INTO torrents
                    (torrentId, lifecycle, retention, userRunIntent, storageVolumeId, storageGeneration,
                     title, createdAt, updatedAt, lastAccessAt, forgetRequested)
                VALUES ('task', 'READY', 'PINNED', 'RUN', 'volume', 2, 'Download', 10, 20, 30, 1)
            """.trimIndent())
            db.execute("INSERT INTO torrent_hash_aliases VALUES ('V1', zeroblob(20), 'task')")
            db.execute("INSERT INTO torrent_files VALUES ('task', 0, 'video.mkv', 123, 0, 1)")
            db.execute("""
                INSERT INTO source_rules (sourceId, enabled, originKind, activeRevision, activeRuleJson, updatedAt)
                VALUES ('sample/source', 1, 'SUBSCRIPTION', '1', '{}', 25)
            """.trimIndent())
            db.execute("""
                INSERT INTO followed_actors (sourceId, actorKey, displayName, profileRef)
                VALUES ('sample/source', 'actor', 'Actor', 'profile')
            """.trimIndent())
            db.execute("""
                INSERT INTO playback_history
                    (mediaKey, torrentId, fileIndex, localUri, sourceId, stableMediaId, positionMs,
                     durationMs, title, coverPath, updatedAt, torrentMagnet)
                VALUES
                    ('BT:task:0', 'task', 0, NULL, NULL, NULL, 11, 99, 'BT', 'cover', 41, 'magnet:?xt=example'),
                    ('BT:forgotten:2', 'forgotten', 2, NULL, NULL, NULL, 33, 100, 'Forgotten', NULL, 43, 'magnet:?xt=forgotten'),
                    ('LOCAL:ONLINE:import', NULL, NULL, 'content://video', NULL, NULL, 22, NULL, 'Local', NULL, 42, NULL),
                    ('ONLINE:13:sample/source:media', NULL, NULL, NULL, 'sample/source', 'media', 44, 100, 'Online', NULL, 44, NULL)
            """.trimIndent())

            val retainedTables = listOf("torrents", "torrent_hash_aliases", "torrent_files", "source_rules")
            val retainedRows = retainedTables.associateWith { db.rows("SELECT * FROM $it") }
            val historyQuery = """
                SELECT mediaKey, torrentId, fileIndex, localUri, positionMs, durationMs, title, coverPath,
                       updatedAt, torrentMagnet
                FROM playback_history WHERE mediaKey NOT GLOB 'ONLINE:*' ORDER BY mediaKey
            """.trimIndent()
            val offlineRows = db.rows(historyQuery)
            val expectedSource = listOf(listOf("sample/source", "1", "SUBSCRIPTION", null, "1", "{}", null, null, "25"))
            assertEquals(expectedSource, db.rows("SELECT * FROM source_rules"))
            val migrationDb = db.migrationDatabase()

            db.autoCommit = false
            BtPlayerDatabase.MIGRATION_2_3.migrate(migrationDb)
            db.commit()

            assertEquals(offlineRows, db.rows(historyQuery.replace("WHERE mediaKey NOT GLOB 'ONLINE:*' ", "")))
            assertEquals(retainedRows, retainedTables.associateWith { db.rows("SELECT * FROM $it") })
            assertEquals(expectedSource, db.rows("SELECT * FROM source_rules"))
            check(db.rows("PRAGMA foreign_key_check").isEmpty())
            db.assertMatchesSchema3()
        }
    }

    fun upgradesFromOneThroughThree() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.execute("PRAGMA foreign_keys = ON")
            db.createFromRoomSchema(1)
            db.execute("""
                INSERT INTO torrents (torrentId, lifecycle, retention, userRunIntent, storageVolumeId,
                                      storageGeneration, title, createdAt, updatedAt, lastAccessAt)
                VALUES ('task', 'READY', 'PINNED', 'RUN', 'volume', 2, 'Download', 10, 20, 30)
            """.trimIndent())
            db.execute("INSERT INTO torrent_hash_aliases VALUES ('V1', zeroblob(20), 'task')")
            db.execute("INSERT INTO torrent_files VALUES ('task', 0, 'video.mkv', 123, 0, 1)")
            db.execute("""
                INSERT INTO playback_history
                    (mediaKey, torrentId, fileIndex, localUri, sourceId, stableMediaId, positionMs, title, updatedAt)
                VALUES ('BT:task:0', 'task', 0, NULL, NULL, NULL, 11, 'BT', 41),
                       ('LOCAL:video', NULL, NULL, 'content://video', NULL, NULL, 22, 'Local', 42),
                       ('ONLINE:13:sample/source:media', NULL, NULL, NULL, 'sample/source', 'media', 44, 'Online', 44)
            """.trimIndent())
            db.execute("""
                INSERT INTO source_rules VALUES ('sample/source', 1, 'BUILTIN', NULL, '2', '{}', '1', '{}', 25)
            """.trimIndent())
            db.execute("INSERT INTO followed_actors (sourceId, actorKey, displayName, profileRef) VALUES ('sample/source', 'actor', 'Actor', 'profile')")
            val migrationDb = db.migrationDatabase()
            db.autoCommit = false
            BtPlayerDatabase.MIGRATION_1_2.migrate(migrationDb)
            BtPlayerDatabase.MIGRATION_2_3.migrate(migrationDb)
            db.commit()
            assertEquals(listOf(listOf("task", "0")), db.rows("SELECT torrentId, forgetRequested FROM torrents"))
            assertEquals(listOf(listOf("task", "0", "video.mkv")), db.rows("SELECT torrentId, fileIndex, relativePath FROM torrent_files"))
            assertEquals(listOf(listOf("V1", "20")), db.rows("SELECT hashKind, length(hashBytes) FROM torrent_hash_aliases"))
            assertEquals(listOf(listOf("BT:task:0", "11", null), listOf("LOCAL:video", "22", null)),
                db.rows("SELECT mediaKey, positionMs, torrentMagnet FROM playback_history ORDER BY mediaKey"))
            assertEquals(listOf(listOf("sample/source", "1", "BUILTIN", null, "2", "{}", "1", "{}", "25")),
                db.rows("SELECT * FROM source_rules"))
            check(db.rows("PRAGMA foreign_key_check").isEmpty())
            db.assertMatchesSchema3()
        }
    }

    private fun Connection.assertMatchesSchema3() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { fresh ->
            fresh.createFromRoomSchema(3)
            assertEquals(fresh.schema(), schema())
        }
    }

    private fun Connection.migrationDatabase(): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            check(method.name == "execSQL" && args?.size == 1)
            execute(args[0] as String)
        } as SupportSQLiteDatabase

    private fun Connection.createFromRoomSchema(version: Int) {
        val directory = "schemas/com.btplayer.app.data.db.BtPlayerDatabase"
        val file = listOf(File("app/$directory/$version.json"), File("$directory/$version.json")).first { it.isFile }
        val entities = Json.parseToJsonElement(file.readText()).jsonObject.getValue("database")
            .jsonObject.getValue("entities").jsonArray
        for (entity in entities) {
            val table = entity.jsonObject
            val name = table.getValue("tableName").jsonPrimitive.content
            execute(table.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
            for (index in table["indices"]?.jsonArray.orEmpty()) {
                execute(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
            }
        }
    }

    private fun Connection.schema(): Map<String, List<List<String?>>> {
        val tables = rows("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
        return buildMap {
            for ((name) in tables) {
                put("table $name", rows("PRAGMA table_info('$name')"))
                put("foreign keys $name", rows("PRAGMA foreign_key_list('$name')"))
                val indexes = rows("PRAGMA index_list('$name')")
                put("indexes $name", indexes)
                for (index in indexes) {
                    put("index ${index[1]}", rows("PRAGMA index_xinfo('${index[1]}')"))
                }
            }
        }
    }

    private fun Connection.execute(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.rows(sql: String): List<List<String?>> = createStatement().use { statement ->
        statement.executeQuery(sql).use { result ->
            val columns = 1..result.metaData.columnCount
            buildList {
                while (result.next()) add(columns.map(result::getString))
            }
        }
    }
}
