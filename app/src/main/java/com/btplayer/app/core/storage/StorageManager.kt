package com.btplayer.app.core.storage

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager as AndroidStorageManager
import android.system.Os
import android.system.OsConstants
import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.StorageBreakdown
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.model.requireManagedSegment
import com.btplayer.app.data.storage.AtomicSnapshot
import com.btplayer.app.domain.DiskUsage
import com.btplayer.app.domain.StorageCleanupSummary
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

data class TorrentDirectories(val root: File, val payload: File, val meta: File)
data class ManagedCacheDirectories(val subtitles: File, val previews: File, val covers: File, val shareExports: File)
data class TorrentStorageUsageTarget(val identity: TorrentStorageIdentity, val retention: RetentionIntent)

class StorageManager(context: Context, private val snapshots: AtomicSnapshot = AtomicSnapshot()) {
    private val app = context.applicationContext
    private val storageManager = requireNotNull(app.getSystemService(AndroidStorageManager::class.java))
    private val directoryLock = Any()

    // A completed online download must not recreate meta/subtitles after a task is forgotten.
    // Serialize final writes and confirmed removals, including local downloads. Never hold during network I/O.
    internal val btSubtitleWrites = Mutex()

    companion object {
        const val INTERNAL_VOLUME_ID = "internal"
        const val PRIMARY_EXTERNAL_VOLUME_ID = "external:primary"
        private const val MARKER_MAX_BYTES = 4096
    }

    suspend fun availableVolumeIds(): Set<String> = withContext(Dispatchers.IO) { volumeRoots().keys.toSet() }

    /** Creates a new marked task or reopens exactly the same generation. */
    suspend fun prepareTorrent(identity: TorrentStorageIdentity): TorrentDirectories = withContext(Dispatchers.IO) {
        synchronized(directoryLock) {
            val dirs = torrentDirectories(identity)
            createPrivateRoot(dirs.root.parentFile!!)
            createDirectory(dirs.root)
            createDirectory(dirs.meta)
            val marker = markerFile(dirs)
            val current = readMarkerFrom(marker)
            if (current == null) {
                val rootEntries = dirs.root.list()?.toSet() ?: throw IOException("Unreadable task directory")
                val metaEntries = dirs.meta.list()?.toSet() ?: throw IOException("Unreadable meta directory")
                // A process killed during the first atomic write may leave a staging file.
                if (rootEntries != setOf("meta") ||
                    metaEntries.any { !it.startsWith(".snapshot-") || !it.endsWith(".tmp") }
                ) throw IOException("Task directory has data without a valid marker")
                writeMarker(marker, identity)
            } else {
                checkMarker(current, identity)
            }
            createDirectory(dirs.payload)
            dirs
        }
    }

    /** Inspect retained metadata without recreating a deleted payload directory. */
    internal suspend fun existingTorrentMetadata(identity: TorrentStorageIdentity): File? = withContext(Dispatchers.IO) {
        synchronized(directoryLock) {
            val dirs = torrentDirectories(identity)
            if (!Files.isDirectory(dirs.root.toPath(), NOFOLLOW_LINKS) ||
                !Files.isDirectory(dirs.meta.toPath(), NOFOLLOW_LINKS)
            ) return@synchronized null
            val marker = readMarkerFrom(markerFile(dirs)) ?: return@synchronized null
            checkMarker(marker, identity)
            dirs.meta
        }
    }

    suspend fun readMarker(volumeId: String, torrentId: String): TorrentStorageIdentity? =
        withContext(Dispatchers.IO) {
            val identity = TorrentStorageIdentity(volumeId, torrentId, 0)
            val marker = readMarkerFrom(markerFile(torrentDirectories(identity))) ?: return@withContext null
            if (marker.torrentId != torrentId) throw IOException("Directory marker belongs to another task")
            identity.copy(storageGeneration = marker.storageGeneration)
        }

    /** Advance the marker after Room commits cleanup and the old payload has been removed. */
    suspend fun advanceGeneration(previous: TorrentStorageIdentity, next: TorrentStorageIdentity) =
        withContext(Dispatchers.IO) {
            synchronized(directoryLock) {
                require(next == previous.copy(storageGeneration = Math.incrementExact(previous.storageGeneration)))
                val dirs = torrentDirectories(previous)
                val markerFile = markerFile(dirs)
                val marker = readMarkerFrom(markerFile) ?: run {
                    if (Files.notExists(dirs.root.toPath(), NOFOLLOW_LINKS)) return@synchronized
                    throw IOException("Missing task marker")
                }
                if (marker == DirectoryMarker(next.torrentId, next.storageGeneration)) return@synchronized
                checkMarker(marker, previous)
                if (!Files.notExists(dirs.payload.toPath(), NOFOLLOW_LINKS)) {
                    throw IOException("Previous payload still exists")
                }
                writeMarker(markerFile, next)
            }
        }

    /** Idempotent for a missing task or payload. Invoke after the coordinator drains all readers. */
    internal suspend fun isPayloadPath(identity: TorrentStorageIdentity, file: File): Boolean = withContext(Dispatchers.IO) {
        file.canonicalFile.toPath().startsWith(torrentDirectories(identity).payload.canonicalFile.toPath())
    }

    suspend fun deletePayload(identity: TorrentStorageIdentity) = withContext(Dispatchers.IO) {
        synchronized(directoryLock) {
            val dirs = torrentDirectories(identity)
            val path = dirs.payload.toPath()
            if (Files.notExists(path, NOFOLLOW_LINKS)) return@synchronized
            val marker = readMarkerFrom(markerFile(dirs)) ?: throw IOException("Missing task marker")
            checkMarker(marker, identity)
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    suspend fun cacheDirectories(): ManagedCacheDirectories = withContext(Dispatchers.IO) {
        val dirs = cachePaths()
        listOf(dirs.subtitles, dirs.previews, dirs.covers, dirs.shareExports).forEach(::createPrivateRoot)
        dirs
    }

    suspend fun previewDirectory(file: TorrentFileRef): File = withContext(Dispatchers.IO) {
        val root = cachePaths().previews
        createPrivateRoot(root)
        child(child(root, file.torrentId), file.fileIndex.toString())
    }

    suspend fun coverDirectory(mediaKey: PlaybackMediaKey): File = withContext(Dispatchers.IO) {
        val root = cachePaths().covers
        createPrivateRoot(root)
        child(root, mediaStorageKey(mediaKey))
    }

    /** BT subtitles live inside the task's meta directory so they are removed on forget. */
    suspend fun subtitleDirectory(identity: TorrentStorageIdentity, fileIndex: Int): File =
        withContext(Dispatchers.IO) {
            require(fileIndex >= 0)
            child(torrentSubtitleRoot(identity), fileIndex.toString())
        }

    internal fun torrentSubtitleRoot(identity: TorrentStorageIdentity): File =
        checkedSubtitleRoot(torrentDirectories(identity), identity)

    private fun checkedSubtitleRoot(dirs: TorrentDirectories, identity: TorrentStorageIdentity): File {
        val marker = readMarkerFrom(markerFile(dirs)) ?: throw IOException("Missing task marker")
        checkMarker(marker, identity)
        return child(dirs.meta, "subtitles")
    }

    internal fun localSubtitleRoot(): File = child(app.filesDir.canonicalFile, "subtitles")

    // Resolve volumes only once per scan. Omit tasks without subtitles, mark unavailable roots as null.
    internal fun torrentSubtitleRoots(identities: List<TorrentStorageIdentity>): Map<TorrentStorageIdentity, File?> {
        val volumes = volumeRoots()
        return buildMap {
            for (id in identities) {
                val root = try {
                    val volume = volumes[id.volumeId] ?: throw IOException("Volume unavailable")
                    val dirs = torrentDirectories(volume, id.torrentId)
                    if (Files.notExists(child(dirs.meta, "subtitles").toPath(), NOFOLLOW_LINKS)) continue
                    checkedSubtitleRoot(dirs, id)
                } catch (_: IOException) {
                    null
                }
                put(id, root)
            }
        }
    }

    suspend fun subtitleDirectory(mediaKey: PlaybackMediaKey): File = withContext(Dispatchers.IO) {
        require(mediaKey !is PlaybackMediaKey.Bt)
        val root = localSubtitleRoot()
        createPrivateRoot(root)
        child(root, mediaStorageKey(mediaKey))
    }

    suspend fun availableBytes(volumeId: String): Long = withContext(Dispatchers.IO) {
        StatFs(requireVolume(volumeId).path).availableBytes
    }

    suspend fun hasAvailableSpace(volumeId: String, requiredBytes: Long): Boolean {
        require(requiredBytes >= 0)
        return availableBytes(volumeId) >= requiredBytes
    }

    suspend fun taskPayloadUsage(identity: TorrentStorageIdentity): DiskUsage = withContext(Dispatchers.IO) {
        payloadUsage(torrentDirectories(identity), identity, mutableSetOf())
    }

    suspend fun storageBreakdown(tasks: Collection<TorrentStorageUsageTarget>): StorageBreakdown =
        withContext(Dispatchers.IO) {
            require(tasks.distinctBy { it.identity.torrentId }.size == tasks.size)
            val volumes = volumeRoots()
            val seen = mutableSetOf<Pair<Long, Long>>()
            var ephemeral = 0L
            var pinned = 0L
            for (task in tasks) {
                val root = volumes[task.identity.volumeId] ?: continue
                val dirs = torrentDirectories(root, task.identity.torrentId)
                val bytes = payloadUsage(dirs, task.identity, seen).allocatedBytes
                when (task.retention) {
                    RetentionIntent.EPHEMERAL -> ephemeral = Math.addExact(ephemeral, bytes)
                    RetentionIntent.PINNED -> pinned = Math.addExact(pinned, bytes)
                }
            }
            val caches = cachePaths()
            StorageBreakdown(
                ephemeralPayloadAllocatedBytes = ephemeral,
                previewCacheAllocatedBytes = directoryUsage(caches.previews, seen).allocatedBytes,
                coverCacheAllocatedBytes = directoryUsage(caches.covers, seen).allocatedBytes,
                pinnedPayloadAllocatedBytes = pinned,
                availableBytesByVolume = volumes.mapValues { (_, root) -> StatFs(root.path).availableBytes },
                unavailableVolumeIds = tasks.map { it.identity.volumeId }.toSet() - volumes.keys,
            )
        }

    private fun payloadUsage(
        dirs: TorrentDirectories,
        identity: TorrentStorageIdentity,
        seen: MutableSet<Pair<Long, Long>>,
    ): DiskUsage {
        if (Files.notExists(dirs.payload.toPath(), NOFOLLOW_LINKS)) return DiskUsage()
        val marker = readMarkerFrom(markerFile(dirs)) ?: throw IOException("Missing task marker")
        checkMarker(marker, identity)
        return directoryUsage(dirs.payload, seen)
    }

    /** Pass the volume IDs present in Room to include currently disconnected volumes in the report. */
    suspend fun cleanupSummary(knownVolumeIds: Set<String> = emptySet()): StorageCleanupSummary =
        withContext(Dispatchers.IO) {
            val volumes = volumeRoots()
            val seen = mutableSetOf<Pair<Long, Long>>()
            var payload = DiskUsage()
            var metadata = DiskUsage()
            for (root in volumes.values) {
                val btRoot = child(root, "bt").toPath()
                if (Files.notExists(btRoot, NOFOLLOW_LINKS)) continue
                Files.newDirectoryStream(btRoot).use { dirs ->
                    for (dir in dirs) {
                        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
                        payload += directoryUsage(child(dir.toFile(), "payload"), seen)
                        metadata += directoryUsage(child(dir.toFile(), "meta"), seen)
                    }
                }
            }
            val dirs = cachePaths()
            StorageCleanupSummary(
                payload, metadata, directoryUsage(dirs.subtitles, seen), directoryUsage(dirs.previews, seen),
                directoryUsage(dirs.covers, seen), directoryUsage(dirs.shareExports, seen),
                knownVolumeIds - volumes.keys,
            )
        }

    private fun volumeRoots(): Map<String, File> = buildMap {
        put(INTERNAL_VOLUME_ID, app.filesDir.canonicalFile)
        for (external in app.getExternalFilesDirs(null).filterNotNull()) {
            if (Environment.getExternalStorageState(external) != Environment.MEDIA_MOUNTED) continue
            val volume = storageManager.getStorageVolume(external) ?: continue
            val adoptedUuid = if (volume.uuid == null && volume.isPrimary) {
                try {
                    storageManager.getUuidForPath(external)
                        .takeUnless { it == AndroidStorageManager.UUID_DEFAULT }
                } catch (_: IOException) {
                    null
                }
            } else null
            val uuid = volume.uuid ?: adoptedUuid?.toString()
            val id = if (uuid != null) "external:$uuid"
                else if (volume.isPrimary) PRIMARY_EXTERNAL_VOLUME_ID else continue
            put(id, external.canonicalFile)
        }
    }

    private fun requireVolume(id: String): File =
        volumeRoots()[id] ?: throw IOException("Managed volume unavailable: $id")

    private fun torrentDirectories(identity: TorrentStorageIdentity): TorrentDirectories =
        torrentDirectories(requireVolume(identity.volumeId), identity.torrentId)

    private fun torrentDirectories(volume: File, torrentId: String): TorrentDirectories {
        requireManagedSegment(torrentId)
        val root = child(child(volume, "bt"), torrentId)
        return TorrentDirectories(root, child(root, "payload"), child(root, "meta"))
    }

    private fun cachePaths() = ManagedCacheDirectories(
        localSubtitleRoot(),
        child(app.cacheDir.canonicalFile, "previews"),
        child(app.cacheDir.canonicalFile, "covers"),
        child(app.cacheDir.canonicalFile, "share_exports"),
    )

    private fun child(parent: File, name: String): File = File(parent, name).also {
        if (Files.isSymbolicLink(it.toPath())) throw IOException("Symbolic link in managed directory")
    }

    private fun createDirectory(dir: File) {
        if (!dir.mkdirs() && !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Cannot create managed directory: $dir")
        }
    }

    private fun createPrivateRoot(dir: File) {
        createDirectory(dir)
        val noMedia = child(dir, ".nomedia")
        if (!noMedia.createNewFile() && !Files.isRegularFile(noMedia.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Invalid .nomedia path")
        }
    }

    private fun markerFile(dirs: TorrentDirectories) = child(dirs.meta, "directory.json")

    private fun readMarkerFrom(file: File): DirectoryMarker? {
        val backup = snapshots.backupFile(file)
        if (Files.isSymbolicLink(backup.toPath())) throw IOException("Invalid marker backup")
        val bytes = snapshots.read(file, MARKER_MAX_BYTES) { decodeMarker(it) != null }
        if (bytes != null) return decodeMarker(bytes)
        if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) || !Files.notExists(backup.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Invalid or unreadable storage marker")
        }
        return null
    }

    internal fun mediaStorageKey(mediaKey: PlaybackMediaKey): String =
        MessageDigest.getInstance("SHA-256").digest(mediaKey.encoded.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun writeMarker(file: File, identity: TorrentStorageIdentity) {
        val marker = DirectoryMarker(identity.torrentId, identity.storageGeneration)
        snapshots.write(file, Json.encodeToString(marker).encodeToByteArray(), MARKER_MAX_BYTES) {
            decodeMarker(it)?.torrentId == identity.torrentId
        }
    }

    private fun decodeMarker(bytes: ByteArray): DirectoryMarker? = try {
        Json.decodeFromString<DirectoryMarker>(bytes.decodeToString()).also {
            requireManagedSegment(it.torrentId)
            require(it.storageGeneration >= 0)
        }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun checkMarker(marker: DirectoryMarker, identity: TorrentStorageIdentity) {
        if (marker != DirectoryMarker(identity.torrentId, identity.storageGeneration)) {
            throw IOException("Task storage generation or directory marker mismatch")
        }
    }

    private fun directoryUsage(root: File, seen: MutableSet<Pair<Long, Long>>): DiskUsage {
        if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return DiskUsage()
        var usage = DiskUsage()
        Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                count(dir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) count(file)
                return FileVisitResult.CONTINUE
            }

            private fun count(path: Path) {
                val stat = Os.lstat(path.toString())
                val isFile = OsConstants.S_ISREG(stat.st_mode)
                if ((isFile || OsConstants.S_ISDIR(stat.st_mode)) && seen.add(stat.st_dev to stat.st_ino)) {
                    usage += DiskUsage(
                        if (isFile) stat.st_size else 0L,
                        Math.multiplyExact(stat.st_blocks, 512L),
                    )
                }
            }
        })
        return usage
    }

    @Serializable
    private data class DirectoryMarker(val torrentId: String, val storageGeneration: Long)
}
