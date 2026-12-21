package com.btplayer.app.engine.player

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
