package com.btplayer.app.engine.player

import android.net.Uri
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.data.settings.BtSubtitlePreference
import com.btplayer.app.data.storage.AtomicSnapshot
import com.btplayer.app.engine.assertEquals
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

class SubtitleMemoryTest {
    private fun inDirectory(test: (File, SubtitleMemory) -> Unit) {
        val dir = Files.createTempDirectory("bt-subtitle-memory").toFile()
        try {
            test(dir, SubtitleMemory(dir, AtomicSnapshot()))
        } finally {
            dir.deleteRecursively()
        }
    }

    fun settingsArePerVideoAndResetRestoresDefaults() = inDirectory { root, first ->
        val other = SubtitleMemory(File(root, "other"), AtomicSnapshot())
        val off = SubtitleSettings(500, 1.2f, SavedSubtitle.Off)
        val embedded = SubtitleSettings(-60_000, 0.6f, SavedSubtitle.Embedded(3))
        first.write(off)
        assertEquals(SubtitleSettings(), other.read())
        other.write(embedded)
        assertEquals(off, SubtitleMemory(root, AtomicSnapshot()).read())
        first.write(SubtitleSettings())
        assertEquals(SubtitleSettings(), first.read())
        assertEquals(embedded, other.read())
    }

    fun embeddedSelectionFollowsLanguageAcrossBackendIds() = inDirectory { root, memory ->
        val mpv = listOf(SubtitleTrackInfo(1, language = "zho"), SubtitleTrackInfo(2, language = "eng"))
        val platform = listOf(SubtitleTrackInfo(2, language = "zh"), SubtitleTrackInfo(3, language = "EN"))
        val english = requireNotNull(rememberEmbedded(mpv, 2))
        memory.write(SubtitleSettings(choice = english))
        val restored = SubtitleMemory(root, AtomicSnapshot()).read().choice as SavedSubtitle.Embedded
        assertEquals(3L, restored.resolveId(platform))
        assertEquals(2L, restored.resolveId(mpv))
        assertEquals(1L, rememberEmbedded(platform, 2)?.resolveId(mpv))
        assertEquals(2L, rememberEmbedded(platform, 3)?.resolveId(mpv))
        check(restored.resolveId(platform.take(1)) == null)
    }

    fun embeddedSelectionDistinguishesRepeatedLanguagesAndIgnoresExternalTracks() {
        val mpv = listOf(
            SubtitleTrackInfo(1, language = "eng"),
            SubtitleTrackInfo(2, language = "eng", isExternal = true),
            SubtitleTrackInfo(3, language = "eng"),
        )
        val platform = listOf(
            SubtitleTrackInfo(3, language = "en"),
            SubtitleTrackInfo(4, language = "chi"),
            SubtitleTrackInfo(5, language = "en"),
        )
        check(rememberEmbedded(mpv, 2) == null)
        val second = requireNotNull(rememberEmbedded(mpv, 3))
        assertEquals(5L, second.resolveId(platform))
        check(second.resolveId(platform.dropLast(1)) == null)
        check(rememberEmbedded(mpv, 1)?.resolveId(platform.dropLast(1)) == null)
        val regional = listOf(SubtitleTrackInfo(1, language = "zh_Hans"), SubtitleTrackInfo(2, language = "zh-Hant"))
        assertEquals(4L, rememberEmbedded(regional, 2)?.resolveId(listOf(
            SubtitleTrackInfo(4, language = "chi-hant"), SubtitleTrackInfo(2, language = "zho-hans"),
        )))
    }

    fun untaggedAndLegacyEmbeddedSelectionsStaySeparate() {
        val tracks = listOf(
            SubtitleTrackInfo(2, language = "eng", isExternal = true),
            SubtitleTrackInfo(3, language = "und"),
            SubtitleTrackInfo(4, language = "eng"),
        )
        val untagged = requireNotNull(rememberEmbedded(listOf(SubtitleTrackInfo(4)), 4))
        assertEquals(3L, untagged.resolveId(tracks))
        check(untagged.resolveId(tracks.drop(2)) == null)
        assertEquals(4L, SavedSubtitle.Embedded(4).resolveId(tracks))
        check(SavedSubtitle.Embedded(2).resolveId(tracks) == null)
        check(SavedSubtitle.Embedded(1).resolveId(tracks) == null)
    }

    fun damagedSettingsFallBackWithoutOpeningArbitraryFiles() = inDirectory { root, memory ->
        val path = File(root, "selection.json")
        for (bad in listOf("{", """{"delayMs":60001}""", """{"scale":0.001}""", "x".repeat(8193))) {
            path.writeText(bad)
            assertEquals(SubtitleSettings(), memory.read())
        }
        val invalid = SavedSubtitle.Imported("../other.srt", "a.srt", SubtitleEncoding.AUTO)
        check(runCatching { memory.write(SubtitleSettings(choice = invalid)) }.isFailure)
        check(runCatching { memory.original(invalid) }.isFailure)
        val valid = SubtitleSettings(choice = SavedSubtitle.Off)
        memory.write(valid)
        memory.write(SubtitleSettings(500))
        path.writeText("corrupt")
        assertEquals(valid, memory.read())
    }

    fun importedSourcePreservesEncodingAndOnlyTheChosenEntry() = inDirectory { root, memory ->
        val source = SubtitleSource("folder/中文.srt", "等等".toByteArray(charset("Big5")))
        val unused = memory.copySource(SubtitleSource("other/中文.srt", "original".encodeToByteArray()))
        val copy = memory.copySource(source, unused)
        check(copy != unused && unused.readText() == "original")
        assertEquals(copy, memory.copySource(SubtitleSource(source.name, source.bytes.copyOf()), copy))
        val changed = memory.copySource(SubtitleSource(source.name, "modified".encodeToByteArray()), copy)
        check(changed != copy && changed.readText() == "modified")
        val unrelated = File(root, "original.srt").also { it.writeText("keep") }
        val track = SubtitleSession.Track(File(root, "converted.srt"), android.net.Uri.EMPTY, source.name, SubtitleEncoding.BIG5, null)
        track.cachedSource = copy
        memory.write(SubtitleSettings(choice = track.savedChoice()))
        memory.prune()
        val saved = memory.read().choice as SavedSubtitle.Imported
        val (file, reopened) = memory.original(saved)
        assertEquals(copy, file)
        assertEquals("中文.srt", reopened.name)
        assertEquals("等等", SubtitleCharsetHelper().decode(reopened.bytes, saved.encoding.charsetOrNull()))
        check(!unused.exists() && !changed.exists())
        memory.write(SubtitleSettings())
        memory.prune()
        check(!copy.exists() && unrelated.exists())
        check(runCatching { memory.original(saved) }.isFailure)
    }

    fun restoredDownloadMatchesOnlyItsOwnFileAndRetainsManualEncoding() = inDirectory { root, memory ->
        val name = "列車-繁體.srt"
        val id = "0123456789abcdef01234567"
        val managed = File(root, "online/$id-$name")
        val uri = Uri.fromFile(managed)
        val copy = memory.copySource(SubtitleSource(name, "等等".toByteArray(charset("Big5"))))
        fun track(origin: Uri) = SubtitleSession.Track(File(root, "play.srt"), origin, name, SubtitleEncoding.BIG5, null)
            .also { it.cachedSource = copy }
        memory.write(SubtitleSettings(choice = track(uri).savedChoice()))
        val saved = memory.read().choice as SavedSubtitle.Imported
        assertEquals(id, saved.downloadId)
        val restored = track(Uri.fromFile(copy)).also { it.downloadId = saved.downloadId }
        check(restored.matchesRestoredDownload(uri))
        check(!restored.matchesRestoredDownload(Uri.fromFile(File(root, "other/online/$id-$name"))))
        check(!restored.matchesRestoredDownload(Uri.fromFile(File(root, "online/${"a".repeat(24)}-$name"))))
        check(!restored.matchesRestoredDownload(Uri.fromFile(File(root, "online/$id-other.srt"))))
        val next = SubtitleSource(name, "再見".toByteArray(charset("Big5")))
        val draft = SubtitleDraft(SubtitleSession(), uri, next, restored, SubtitleCharsetHelper())
        assertEquals(SubtitleEncoding.BIG5, draft.initialEncoding)
        assertEquals("再見", runBlocking { draft.decode(draft.initialEncoding) }.text)
        assertEquals(saved, restored.savedChoice())
        check(!File(root, "selection.json").readText().contains(root.path))
    }

    fun restoredLocalAndArchiveEntriesNeverClaimDownloadsByTitle() = inDirectory { root, memory ->
        val prefix = "0123456789abcdef01234567-"
        val copy = memory.copySource(SubtitleSource("示例.srt", "123".encodeToByteArray()))
        for (uri in listOf(Uri.fromFile(File(root, "online/${prefix}pack.zip")), Uri.fromFile(File(root, prefix + "示例.srt")),
            Uri.fromFile(File(root, "online/invalid-示例.srt")), Uri.parse("content://docs/online/${prefix}示例.srt"))) {
            val track = SubtitleSession.Track(File(root, "play.srt"), uri, "示例.srt", SubtitleEncoding.AUTO, null)
            track.cachedSource = copy
            val saved = track.savedChoice() as SavedSubtitle.Imported
            check(saved.downloadId == null)
            check(!track.matchesRestoredDownload(Uri.fromFile(File(root, "online/${prefix}示例.srt"))))
        }
    }

    fun downloadedZipRestoresTheExactMemberAndSurvivesArchiveRemoval() = inDirectory { root, memory ->
        val archive = File(root, "online/0123456789abcdef01234567-列車合集.zip")
        archive.parentFile.mkdirs()
        val path = "第二集/列車.srt"
        val bytes = "再見".toByteArray(charset("Big5"))
        java.util.zip.ZipOutputStream(archive.outputStream()).use { zip ->
            for (entry in listOf("第一集/列車.srt", path)) {
                zip.putNextEntry(java.util.zip.ZipEntry(entry))
                zip.write(if (entry == path) bytes else "first".encodeToByteArray())
                zip.closeEntry()
            }
        }
        val track = SubtitleSession.Track(File(root, "play.srt"), Uri.fromFile(archive), path, SubtitleEncoding.BIG5, null)
        track.cachedSource = memory.copySource(SubtitleSource(path, bytes))
        memory.write(SubtitleSettings(choice = track.savedChoice()))
        memory.prune()
        val reopened = SubtitleMemory(root, AtomicSnapshot())
        val saved = reopened.read().choice as SavedSubtitle.Imported
        assertEquals(archive.name, saved.archiveName)
        assertEquals(path, saved.name)
        assertEquals(archive, reopened.downloadedArchive(saved))
        val helper = SubtitleCharsetHelper()
        val selected = archive.inputStream().use { helper.readSource(it, archive.name, false, saved.name) }
        assertEquals("再見", helper.decode(selected.bytes, saved.encoding.charsetOrNull()))
        check(!File(root, "selection.json").readText().contains(root.path))
        check(archive.delete())
        assertEquals(archive, reopened.downloadedArchive(saved))
        check(reopened.original(saved).second.bytes.contentEquals(bytes))
    }

    fun missingZipKeepsItsIdentityUntilItIsDownloadedAgain() = inDirectory { root, memory ->
        val archive = File(root, "online/0123456789abcdef01234567-列車合集.zip")
        val entry = "第二集/列車.srt"
        val bytes = "再見".toByteArray(charset("Big5"))
        val copy = memory.copySource(SubtitleSource(entry, bytes))
        val choice = SavedSubtitle.Imported(copy.name, entry, SubtitleEncoding.BIG5, archiveName = archive.name)
        memory.write(SubtitleSettings(choice = choice))
        val reopened = SubtitleMemory(root, AtomicSnapshot())
        val saved = reopened.read().choice as SavedSubtitle.Imported
        val origin = reopened.downloadedArchive(saved) ?: copy
        val track = SubtitleSession.Track(File(root, "play.srt"), Uri.fromFile(origin), entry, saved.encoding, null)
        track.cachedSource = copy
        val cached = runBlocking { reopened.readForEncoding(track, false) { throw FileNotFoundException() } }
        check(cached.bytes.contentEquals(bytes) && !archive.exists())
        assertEquals(choice, track.savedChoice())

        check(requireNotNull(archive.parentFile).mkdir())
        assertEquals(archive, reopened.downloadedArchive(saved))
        check(archive.mkdir())
        check(reopened.downloadedArchive(saved) == null)
        check(archive.delete())
        java.util.zip.ZipOutputStream(archive.outputStream()).use { zip ->
            for (episode in listOf("第一集/列車.srt", entry)) {
                zip.putNextEntry(java.util.zip.ZipEntry(episode))
                zip.write((if (episode == entry) "更新完成" else "等等").toByteArray(charset("Big5")))
                zip.closeEntry()
            }
        }
        assertEquals(Uri.fromFile(archive), track.uri)
        val helper = SubtitleCharsetHelper()
        val selected = archive.inputStream().use { helper.readSource(it, archive.name, false, track.entryName) }
        val draft = SubtitleDraft(SubtitleSession(), track.uri, selected, track, helper)
        assertEquals(SubtitleEncoding.BIG5, draft.initialEncoding)
        assertEquals("更新完成", runBlocking { draft.decode(draft.initialEncoding) }.text)
    }

    fun archiveMemoryRejectsUnsafeNamesAndUnmanagedSources() = inDirectory { root, memory ->
        val zip = "0123456789abcdef01234567-pack.zip"
        val entry = "en/sample.srt"
        val copy = memory.copySource(SubtitleSource(entry, "text".encodeToByteArray()))
        val saved = SavedSubtitle.Imported(copy.name, entry, SubtitleEncoding.AUTO, archiveName = zip)
        for (bad in listOf("../$zip", "other/$zip", zip + ".txt", "pack.zip")) {
            val invalid = saved.copy(archiveName = bad)
            check(memory.downloadedArchive(invalid) == null)
            check(runCatching { memory.write(SubtitleSettings(choice = invalid)) }.isFailure)
        }
        for (bad in listOf("/$entry", "../$entry", "a/../$entry", "a\\$entry", "C:/$entry")) {
            check(runCatching { memory.write(SubtitleSettings(choice = saved.copy(name = bad))) }.isFailure)
        }
        val local = SubtitleSession.Track(File(root, "play.srt"), Uri.fromFile(File(root, zip)), entry, SubtitleEncoding.AUTO, null)
        local.cachedSource = copy
        val choice = local.savedChoice() as SavedSubtitle.Imported
        check(choice.archiveName == null && choice.name == "sample.srt")
    }

    fun cleanupLeavesARecoverableSelectionWhenTheMainFileIsDamaged() = inDirectory { root, memory ->
        val first = memory.copySource(SubtitleSource("first.srt", "English".encodeToByteArray()))
        memory.write(SubtitleSettings(choice = SavedSubtitle.Imported(first.name, "first.srt", SubtitleEncoding.AUTO)))
        val text = "歡迎觀看".toByteArray(charset("Big5"))
        val second = memory.copySource(SubtitleSource("second.srt", text))
        val saved = SavedSubtitle.Imported(second.name, "second.srt", SubtitleEncoding.BIG5)
        val settings = SubtitleSettings(125, 1.2f, saved)
        memory.write(settings)
        memory.prune()
        check(!first.exists() && second.isFile)

        val primary = File(root, "selection.json")
        primary.writeText("{")
        val reopened = SubtitleMemory(root, AtomicSnapshot())
        assertEquals(settings, reopened.read())
        reopened.prune()
        check(primary.isFile && reopened.original(saved).second.bytes.contentEquals(text))
        assertEquals(settings, reopened.read())
    }

    fun failedBackupDoesNotDiscardSourceFiles() = inDirectory { root, memory ->
        val extra = memory.copySource(SubtitleSource("old.srt", "previous".encodeToByteArray()))
        val selected = memory.copySource(SubtitleSource("new.srt", "selected".encodeToByteArray()))
        val saved = SavedSubtitle.Imported(selected.name, "new.srt", SubtitleEncoding.UTF8)
        memory.write(SubtitleSettings(choice = saved))
        val blocked = File(root, "selection.json.bak")
        check(blocked.mkdir())
        File(blocked, "occupied").writeText("keep")
        check(runCatching { memory.prune() }.exceptionOrNull() is IOException)
        check(extra.isFile && selected.isFile)
        assertEquals(saved, memory.read().choice)
    }

    fun cleanupProtectsTheFirstImportAndDoesNotUndoReset() = inDirectory { root, memory ->
        val copy = memory.copySource(SubtitleSource("first.srt", "Good morning".encodeToByteArray()))
        val saved = SavedSubtitle.Imported(copy.name, "first.srt", SubtitleEncoding.UTF8)
        val settings = SubtitleSettings(-500, 1.1f, saved)
        memory.write(settings)
        memory.prune()
        val primary = File(root, "selection.json")
        check(primary.delete())
        assertEquals(settings, memory.read())
        memory.write(SubtitleSettings())
        memory.prune()
        check(!copy.exists())
        primary.writeText("damaged")
        assertEquals(SubtitleSettings(), memory.read())
    }

    fun missingDocumentUsesOnlyTheCurrentTracksOriginalBytes() = inDirectory { root, memory ->
        val source = SubtitleSource("繁體/Episode 01.srt", "等等".toByteArray(charset("Big5")))
        val track = SubtitleSession.Track(File(root, "converted.srt"), android.net.Uri.EMPTY, source.name, SubtitleEncoding.BIG5, null)
        track.cachedSource = memory.copySource(source)
        val other = memory.copySource(SubtitleSource("英文/Episode 01.srt", "English".encodeToByteArray()))
        memory.write(SubtitleSettings(choice = SavedSubtitle.Imported(other.name, "Episode 01.srt", SubtitleEncoding.AUTO)))
        runBlocking {
            for (failure in listOf(FileNotFoundException(), SecurityException())) {
                val reopened = memory.readForEncoding(track, true) { throw failure }
                assertEquals(source.name, reopened.name)
                check(source.bytes.contentEquals(reopened.bytes))
                assertEquals("等等", SubtitleCharsetHelper().decode(reopened.bytes, charset("Big5")))
            }
            check(requireNotNull(track.cachedSource).delete())
            check(runCatching { memory.readForEncoding(track, true) { throw FileNotFoundException() } }.isFailure)
        }
    }

    fun cachedSubtitleDoesNotOverrideLiveFilesOrValidationErrors() = inDirectory { root, memory ->
        val source = SubtitleSource("episode.ass", "original".encodeToByteArray())
        val track = SubtitleSession.Track(File(root, "converted.ass"), android.net.Uri.EMPTY, source.name, SubtitleEncoding.AUTO, null)
        track.cachedSource = memory.copySource(source)
        val changed = SubtitleSource(source.name, "updated".encodeToByteArray())
        runBlocking {
            check(memory.readForEncoding(track, false) { changed } === changed)
            val unsafe = IOException("Unsafe subtitle archive path")
            check(runCatching { memory.readForEncoding(track, false) { throw unsafe } }.exceptionOrNull() === unsafe)
            check(runCatching { memory.readForEncoding(track, true) { throw SecurityException() } }.isFailure)
            val other = SubtitleMemory(File(root, "other"), AtomicSnapshot())
            check(runCatching { other.readForEncoding(track, false) { throw FileNotFoundException() } }.isFailure)
        }
    }

    fun rememberedBtIndexBeatsAutomaticLanguageButNotNewUserChoices() = inDirectory { _, memory ->
        val english = BtSubtitle(TorrentFileRef("task", 7), 3, BtSubtitlePreference.MANUAL)
        val simplified = BtSubtitle(TorrentFileRef("task", 2), 0, BtSubtitlePreference.SIMPLIFIED)
        val saved = SavedSubtitle.Bt(7, SubtitleEncoding.GBK)
        memory.write(SubtitleSettings(choice = saved))
        val choice = memory.read().choice
        assertEquals(saved, choice)
        check(english.shouldSelect(null, choice))
        check(english.shouldSelect(SubtitleChoice(null, autoRank = simplified.rank), choice))
        check(!english.shouldSelect(SubtitleChoice(null), choice))
        check(!english.shouldSelect(SubtitleChoice(5), choice))
        check(!simplified.shouldSelect(SubtitleChoice(null, File("en.srt")), choice))
        check(!english.shouldSelect(null, null))
    }
}
