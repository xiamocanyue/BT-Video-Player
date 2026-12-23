package com.btplayer.app.engine.source

import com.btplayer.app.core.model.PlaybackMediaKey
import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.data.db.TorrentRepository
import com.btplayer.app.domain.DownloadedSubtitle
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class SubtitleGroup(
    val task: TorrentStorageIdentity?,
    val folder: String,
    val title: String,
    val items: List<DownloadedSubtitle>,
) {
    val bytes = items.sumOf { it.sizeBytes }
}

internal class SubtitleInventory(val groups: List<SubtitleGroup>, val incomplete: Boolean) {
    val bytes = groups.sumOf { it.bytes }
    val count = groups.sumOf { it.items.size }
}

private val localFolder = Regex("[a-f0-9]{64}")

private fun isVideoFolder(name: String, bt: Boolean): Boolean =
    if (bt) name.toIntOrNull()?.let { it >= 0 && it.toString() == name } == true else localFolder.matches(name)

internal fun SubtitleDownloads.groups(
    root: File, task: TorrentStorageIdentity?, title: (String) -> String,
): List<SubtitleGroup> {
    if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return emptyList()
    if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid subtitle root")
    val folders = root.listFiles() ?: throw IOException("Cannot list subtitle directories")
    return folders.mapNotNull { dir ->
        if (!isVideoFolder(dir.name, task != null)) return@mapNotNull null
        val items = list(dir)
        if (items.isEmpty()) null else SubtitleGroup(task, dir.name, title(dir.name), items)
    }
}

internal class SubtitleLibrary(
    private val storage: StorageManager,
    private val repository: TorrentRepository,
    helper: SubtitleCharsetHelper,
) {
    private val files = SubtitleDownloads(helper)

    suspend fun scan(): SubtitleInventory = withContext(Dispatchers.IO) {
        val groups = mutableListOf<SubtitleGroup>()
        val titles = repository.observeHistory().first().mapNotNull { history ->
            val key = PlaybackMediaKey.parse(history.mediaKey) ?: return@mapNotNull null
            if (key is PlaybackMediaKey.Bt) return@mapNotNull null
            storage.mediaStorageKey(key) to history.title
        }.toMap()
        var incomplete = false
        try {
            groups += files.groups(storage.localSubtitleRoot(), null) { id ->
                titles[id]?.takeIf { it.isNotBlank() } ?: "本地视频 · ${id.take(8)}"
            }
        } catch (_: IOException) {
            incomplete = true
        }
        val tasks = repository.observeTorrents().first().filterNot { it.forgetRequested }.associateBy { it.storageIdentity() }
        for ((task, root) in storage.torrentSubtitleRoots(tasks.keys.toList())) {
            currentCoroutineContext().ensureActive()
            if (root == null) {
                incomplete = true
                continue
            }
            try {
                val names = repository.files(task.torrentId).associate { it.fileIndex to it.relativePath }
                groups += files.groups(root, task) { index ->
                    val name = names[index.toInt()]?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    val title = tasks.getValue(task).title
                    if (name == null) "$title · 文件 #$index" else if (name == title) name else "$title · $name"
                }
            } catch (_: IOException) {
                incomplete = true
            }
        }
        SubtitleInventory(groups.sortedByDescending { it.items.first().modifiedMs }, incomplete)
    }

    suspend fun remove(group: SubtitleGroup, item: DownloadedSubtitle?): Boolean = withContext(Dispatchers.IO) {
        val task = group.task
        if (!isVideoFolder(group.folder, task != null)) return@withContext false
        storage.btSubtitleWrites.withLock {
            val root = if (task == null) storage.localSubtitleRoot() else {
                val current = repository.find(task.torrentId) ?: return@withLock false
                if (current.forgetRequested || current.storageIdentity() != task) return@withLock false
                storage.torrentSubtitleRoot(task)
            }
            val dir = File(root, group.folder)
            if (item == null) files.removeAll(dir, group.items)
            else item in group.items && files.remove(dir, item)
        }
    }
}
