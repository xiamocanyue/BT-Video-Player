package com.btplayer.app.engine.preview

import android.net.Uri
import com.btplayer.app.core.model.PreviewFrameItem
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.core.storage.StorageManager
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal object PreviewFrameCache {
    // Changing the target points or timestamps invalidates the old index.
    private const val SAMPLING_VERSION = 2
    private const val MANIFEST = "frames.tsv"
    private val frameName = Regex("frame-[0-9]+\\.jpg")

    suspend fun directory(
        storage: StorageManager, aliases: Collection<TorrentHashAlias>, index: Int, size: Long,
    ): File? = key(aliases)?.let {
        File(storage.previewDirectory(TorrentFileRef(it, index)), "v$SAMPLING_VERSION-$size")
    }

    suspend fun torrentDirectory(storage: StorageManager, aliases: Collection<TorrentHashAlias>): File? =
        key(aliases)?.let { storage.previewDirectory(TorrentFileRef(it, 0)).parentFile }

    private fun key(aliases: Collection<TorrentHashAlias>) =
        aliases.minByOrNull { it.hashKind }?.hashBytes?.joinToString("") { "%02x".format(it) }

    data class Entry(val complete: Boolean, val frames: List<PreviewFrameItem>)

    fun read(directory: File): Entry? {
        val manifest = File(directory, MANIFEST)
        if (!manifest.isFile || manifest.length() !in 1..8192) return null
        val lines = manifest.readLines()
        val complete = lines.firstOrNull() == "complete"
        if (!complete && lines.firstOrNull() != "partial") return null
        val entries = lines.drop(1)
        if (entries.isEmpty() || entries.size > 10) return null
        val frames = entries.map { line ->
            val (time, name) = line.split('\t', limit = 2).takeIf { it.size == 2 } ?: return null
            val timestamp = time.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            if (!frameName.matches(name)) return null
            val file = File(directory, name)
            if (!file.isFile || file.length() == 0L) return null
            PreviewFrameItem(timestamp, Uri.fromFile(file))
        }
        return Entry(complete, frames)
    }

    fun write(directory: File, frames: List<PreviewFrameItem>, complete: Boolean) {
        val previous = read(directory)
        if (!complete && (previous?.complete == true || (previous?.frames?.size ?: 0) > frames.size)) return
        val temp = Files.createTempFile(directory.toPath(), "frames-", ".tmp").toFile()
        try {
            temp.bufferedWriter().use { writer ->
                writer.appendLine(if (complete) "complete" else "partial")
                for (frame in frames) writer.appendLine("${frame.timestampMs}\t${frame.imageUri.lastPathSegment}")
            }
            Files.move(temp.toPath(), File(directory, MANIFEST).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            val installedNames = frames.mapTo(hashSetOf()) { it.imageUri.lastPathSegment }
            previous?.frames?.filter { it.imageUri.lastPathSegment !in installedNames }?.forEach {
                it.imageUri.path?.let { path -> File(path).delete() }
            }
        } finally {
            temp.delete()
        }
    }

    /** Deletes frame images in [directory] that the current valid manifest does not list. */
    fun pruneOrphanFrames(directory: File) {
        val keep = read(directory)?.frames?.mapNotNullTo(hashSetOf<String>()) { it.imageUri.lastPathSegment }.orEmpty()
        deleteOrphanFrames(directory, keep)
    }

    /** Returns how many `frame-*.jpg` files outside [keep] were removed; other files are never touched. */
    fun deleteOrphanFrames(directory: File, keep: Set<String>): Int {
        var deleted = 0
        for (file in directory.listFiles().orEmpty()) {
            if (file.isFile && frameName.matches(file.name) && file.name !in keep && file.delete()) deleted++
        }
        return deleted
    }
}
