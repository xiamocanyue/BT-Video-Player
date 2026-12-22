package com.btplayer.app.engine.source

import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import java.io.File
import java.nio.file.Files

class SubtitleLibraryTest {
    private val downloads = SubtitleDownloads(SubtitleCharsetHelper())
    private val localId = "b".repeat(64)
    private val task = TorrentStorageIdentity("internal", "demo", 7)

    private fun fixture(test: (File) -> Unit) {
        val root = Files.createTempDirectory("subtitle-library").toFile()
        try {
            test(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun File.save(label: String, bytes: Int): File =
        resolve("online/${"a".repeat(24)}-$label.srt").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(bytes))
        }

    fun inventorySeparatesLocalAndBtAndCountsOnlyDownloads() = fixture { root ->
        root.resolve(localId).save("local", 10)
        root.resolve("4").save("episode", 5)
        root.resolve("4").save("broken", 0)
        root.resolve("04").save("leading zero", 10)
        root.resolve("4/online/other.srt").writeText("not a download")
        root.resolve("4/online/.subtitle-temp.part").writeText("pending")
        root.resolve("4/imported.srt").writeText("imported")
        root.resolve("-1").save("negative", 10)
        root.resolve("x".repeat(64)).save("invalid", 10)
        val local = downloads.groups(root, null) { "local video" }.single()
        val bt = downloads.groups(root, task) { "episode $it" }.single()
        check(local.folder == localId && local.task == null && local.bytes == 10L)
        check(bt.title == "episode 4" && bt.task == task && bt.bytes == 5L)
        val inventory = SubtitleInventory(listOf(local, bt), false)
        check(inventory.count == 3 && inventory.bytes == 15L)
    }

    fun confirmedRemovalRejectsChangedOrForeignFilesAndPreservesOtherVideos() = fixture { root ->
        val dir = root.resolve("4")
        val first = dir.save("one", 2)
        val second = dir.save("two", 4)
        val sibling = root.resolve("5").save("one", 2)
        val imported = dir.resolve("imported.srt").apply { writeText("original") }
        val pending = dir.resolve("online/.subtitle-temp.part").apply { writeText("partial") }
        val original = downloads.list(dir)
        check(!downloads.removeAll(dir, downloads.list(sibling.parentFile.parentFile)))
        check(!downloads.removeAll(dir, listOf(original.first(), original.first())))
        val recent = dir.save("three", 1)
        check(!downloads.removeAll(dir, original))
        check(first.exists() && second.exists() && recent.exists())
        val expanded = downloads.list(dir)
        first.appendText("replacement")
        check(!downloads.removeAll(dir, expanded))
        check(downloads.list(dir).size == 3)
        check(downloads.removeAll(dir, downloads.list(dir).reversed()))
        check(downloads.list(dir).isEmpty() && sibling.exists() && imported.exists() && pending.exists())
        check(!downloads.removeAll(dir, original))
    }
}
