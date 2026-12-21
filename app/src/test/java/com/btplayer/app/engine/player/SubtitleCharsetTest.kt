package com.btplayer.app.engine.player

import android.net.Uri
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import com.btplayer.app.ui.player.subtitlePreview
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

class SubtitleCharsetTest {
    private val helper = SubtitleCharsetHelper()
    private fun cue(text: String) = "1\r\n00:00:01,000 --> 00:00:03,000\r\n$text\r\n\r\n"

    fun ambiguousGbkIsNotMistakenForMixedScriptUtf8() {
        val srt = cue("片尾")
        val bytes = srt.toByteArray(charset("GBK"))
        check(String(bytes, Charsets.UTF_8).contains("Ƭβ"))
        assertEquals(srt, helper.decode(bytes))
        assertEquals(srt, helper.decode(bytes, charset("GBK")))
        assertEquals(cue("拜拜"), helper.decode(cue("拜拜").toByteArray(charset("GBK"))))
        assertEquals(cue("Ƭβ"), helper.decode(bytes, Charsets.UTF_8))
        assertEquals(cue("Ƭβ"), helper.decode(byteArrayOf(-17, -69, -65) + bytes))
    }

    fun traditionalChineseAndManualOverrideUseOriginalBytes() {
        val big5 = charset("Big5")
        for (line in listOf("等等", "媽媽", "掌聲", "從前", "電影", "今天星期五", "請坐")) {
            val bytes = cue(line).toByteArray(big5)
            assertEquals(cue(line), helper.decode(bytes))
            assertEquals(cue(line), helper.decode(bytes, big5))
        }
        val bytes = cue("等等").toByteArray(big5)
        assertEquals(cue("单单"), helper.decode(bytes, charset("GBK")))
        assertEquals(cue("等等"), helper.decode(bytes, big5))
    }

    fun detectsOnlyCompleteIncreasingRangesWithDialogue() {
        for (text in listOf(
            cue(" \t"), "说明 00:01.000 --> 00:15 不是时间轴\n正文",
            "00:00:01,000 --> 00:72:00,000\n越界",
            "00:00:02,000 --> 00:00:01,000\n倒序",
            "00:00:02.50 --> 00:00:02,500\n零时长",
            "00:00:03,000 --> 00:00:04,000\n\n没有关联的说明",
        )) assertEquals(null, helper.detectFormat(text))
        assertEquals("srt", helper.detectFormat(cue("") + "2\n00:00:03 --> 00:00:04.1\n42"))
        assertEquals("srt", helper.detectFormat("00:00:00.09 --> 00:00:00,1 X1:10 X2:20\nA --> B"))
        assertEquals("srt", helper.detectFormat(cue("请打开 [Events]")))
    }

    fun webVttNotesAndStyleBlocksCannotSupplyCues() {
        val header = "WEBVTT\n\nNOTE 00:01.000 --> 00:03.000\n00:02.000 --> 00:05.000\n注释\n\n" +
            "STYLE\n00:01.000 --> 00:04.000\n样式\n\n"
        assertEquals(null, helper.detectFormat(header))
        assertEquals(null, helper.detectFormat(header + "00:05.000 --> 00:03.000\n倒序"))
        assertEquals("vtt", helper.detectFormat(header + "chapter\n00:02.250 --> 00:03.000 align:start\nNOTE 1"))
    }

    fun assNeedsTimedDialogueInTheEventsSection() {
        val prefix = "[Script Info]\nTitle: Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,标题\n[Events]\n"
        val valid = "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,你好,世界"
        assertEquals(null, helper.detectFormat(prefix + "Dialogue: "))
        assertEquals(null, helper.detectFormat(prefix + valid.substringBefore("你好")))
        assertEquals(null, helper.detectFormat(prefix + valid.replace("02.00", "00.90")))
        assertEquals("ass", helper.detectFormat(prefix + valid))
        assertEquals("ass", helper.detectFormat(prefix + valid.replaceFirst("0,", "Marked=0,")))
        assertEquals("ass", helper.detectFormat(prefix + "Format: Start, End, Text\nDialogue: 0:00:01.00,0:00:02.00,你好"))
    }

    fun unicodeSubtitlesRespectBomAndStrictDecoding() {
        for (text in listOf("再见！", "簡體 / 繁體", "Ελληνικά", "Beyoncé — Здравствуйте", "こんにちは 🎞")) {
            val srt = cue(text)
            assertEquals(srt, helper.decode(srt.toByteArray()))
            assertEquals(srt, helper.decode(srt.toByteArray(Charsets.UTF_16BE)))
            assertEquals(srt, helper.decode(srt.toByteArray(Charsets.UTF_16LE)))
            assertEquals(srt, helper.decode(byteArrayOf(-1, -2) + srt.toByteArray(Charsets.UTF_16LE)))
            assertEquals(srt, helper.decode(byteArrayOf(-2, -1) + srt.toByteArray(Charsets.UTF_16BE)))
        }
        for (encoding in SubtitleEncoding.entries) {
            val cs = encoding.charsetOrNull() ?: Charsets.UTF_8
            assertEquals(cue("你好"), helper.decode(cue("你好").toByteArray(cs), cs))
        }
        assertThrows<IOException> { helper.decode(byteArrayOf(-1, -1), Charsets.UTF_8) }
        assertThrows<IOException> { helper.decode(byteArrayOf(0, 1, 2), Charsets.UTF_8) }
    }

    fun zipPreviewPreservesEntryAndChecksRemainder() {
        val first = cue("等等").toByteArray(charset("Big5"))
        val second = cue("片尾").toByteArray(charset("GBK"))
        val zip = archive(
            "sub/a.ass" to first,
            "readme.txt" to byteArrayOf(1),
            "sub/b.srt" to second,
            "繁體/b.srt" to first,
            "episode02.VTT" to second,
        )
        val normal = helper.readSource(zip.inputStream(), "mixed.ZIP", false)
        val platform = helper.readSource(zip.inputStream(), "mixed.zip", true)
        assertEquals("sub/a.ass", normal.name)
        assertEquals("sub/b.srt", platform.name)
        assertEquals(listOf("sub/a.ass", "sub/b.srt", "繁體/b.srt", "episode02.VTT"), normal.archiveEntries)
        assertEquals(listOf("sub/b.srt", "繁體/b.srt"), platform.archiveEntries)
        val sameName = helper.readSource(zip.inputStream(), "mixed.zip", true, "繁體/b.srt")
        assertEquals("繁體/b.srt", sameName.name)
        assertEquals(cue("等等"), helper.decode(sameName.bytes, charset("Big5")))
        assertEquals(platform.archiveEntries, sameName.archiveEntries)
        assertThrows<IOException> { helper.readSource(zip.inputStream(), "mixed.zip", true, "sub/a.ass") }
        assertThrows<IOException> { helper.readSource(zip.inputStream(), "mixed.zip", false, "b.srt") }
        assertEquals(emptyList<String>(), helper.readSource(first.inputStream(), "plain.srt", true).archiveEntries)
        val only = archive("one.srt" to first, "readme.txt" to second)
        assertEquals(listOf("one.srt"), helper.readSource(only.inputStream(), "one.zip", false).archiveEntries)
        val unknown = archive("manual.srt" to byteArrayOf(0, 1), "empty.srt" to byteArrayOf())
        assertEquals("manual.srt", helper.readSource(unknown.inputStream(), "unknown.zip", true).name)
        val mixed = archive("blank.srt" to byteArrayOf(), "ok.ass" to first, "ok.srt" to second)
        assertEquals("ok.ass", helper.readSource(mixed.inputStream(), "auto.zip", false).name)
        assertEquals("ok.srt", helper.readSource(mixed.inputStream(), "auto.zip", true).name)
        assertEquals(cue("等等"), helper.decode(normal.bytes, charset("Big5")))
        val again = helper.readSource(zip.inputStream(), "mixed.zip", false, platform.name)
        assertEquals(cue("片尾"), helper.decode(again.bytes, charset("GBK")))
        assertThrows<IOException> { helper.readSource(zip.inputStream(), "a.zip", false, "gone.srt") }
        val bad = archive("ok.srt" to first, "../bad.srt" to second)
        assertThrows<IOException> { helper.readSource(bad.inputStream(), "bad.zip", false) }
        assertThrows<IOException> { helper.readSource(bad.inputStream(), "bad.zip", false, "ok.srt") }
        val tooMany = archive(*Array(129) { "$it.srt" to first })
        assertThrows<IOException> { helper.readSource(tooMany.inputStream(), "many.zip", false) }
        assertThrows<IOException> {
            helper.readSource(ByteArray(4 * 1024 * 1024 + 1).inputStream(), "big.srt", false)
        }
    }

    fun previewShowsDialogueAndKeepsTimingAndMarkupOnDisk() = runBlocking {
        val text = "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\\b1}你好,世界\\N再见"
        assertEquals("你好,世界 再见", subtitlePreview(text))
        assertEquals("等等", subtitlePreview(cue("<i>等等</i>")))
        assertEquals("晚上好", subtitlePreview("WEBVTT\n\n00:01.000 --> 00:03.000\n晚上好\n"))
        val dir = Files.createTempDirectory("bt-subtitle-test").toFile()
        try {
            val source = text.toByteArray(charset("GBK"))
            val file = helper.convert(source.inputStream(), "test.ass", dir, charset("GBK"))
            assertEquals(text, file.readText(Charsets.UTF_8))
            assertEquals("ass", file.extension)
            val failure = runCatching { helper.convert(byteArrayOf(-1).inputStream(), "test.srt", dir, Charsets.UTF_8) }
            check(failure.exceptionOrNull() is IOException)
            assertEquals(listOf(file), dir.listFiles()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun archiveEntriesReuseOnlyTheirOwnTrackAndEncoding() = runBlocking {
        val dir = Files.createTempDirectory("bt-zip-tracks").toFile()
        val session = SubtitleSession()
        val zh = "繁體/Episode 01.srt"
        val en = "English/Episode 01.srt"
        val zip = archive(zh to cue("謝謝").toByteArray(charset("Big5")), en to cue("Thanks").toByteArray())
        fun pick(path: String, editing: SubtitleSession.Track? = null): SubtitleDraft {
            val source = helper.readSource(zip.inputStream(), "download.zip", false, path)
            return SubtitleDraft(session, Uri.parse("content://docs/download.zip"), source, editing, helper)
        }
        suspend fun install(draft: SubtitleDraft, encoding: SubtitleEncoding) =
            session.install(draft, encoding, draft.decode(encoding), dir, helper) {}
        try {
            val first = install(pick(zh), SubtitleEncoding.BIG5)
            val preview = pick(zh)
            check(preview.editing == null && preview.replacing === session.tracks.single())
            val english = pick(en, preview.editing)
            check(english.replacing == null)
            val edited = pick(en, session.tracks.single())
            check(edited.editing === session.tracks.single() && edited.replacing === edited.editing)
            assertEquals(SubtitleEncoding.AUTO, english.initialEncoding)
            val second = install(english, SubtitleEncoding.UTF8)
            assertEquals(listOf(zh, en), session.tracks.map { it.entryName })
            val again = pick(zh)
            assertEquals(SubtitleEncoding.BIG5, again.initialEncoding)
            val refreshed = install(again, again.initialEncoding)
            assertEquals(listOf(refreshed, second), session.tracks.map { it.file })
            check(!first.exists() && "謝謝" in refreshed.readText() && "Thanks" in second.readText())
            assertEquals(SubtitleEncoding.UTF8, pick(en).initialEncoding)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun editingAnotherZipEntryDetectsItsOwnEncoding() = runBlocking {
        val dir = Files.createTempDirectory("bt-zip-encoding").toFile()
        val session = SubtitleSession()
        val uri = Uri.parse("content://docs/episodes.zip")
        val en = "en/episode.srt"
        val zh = "zh/episode.srt"
        val zip = archive(en to cue("Hello").encodeToByteArray(), zh to cue("繁體字幕 歡迎觀看").toByteArray(charset("Big5")))
        fun pick(path: String, editing: SubtitleSession.Track? = null) =
            SubtitleDraft(session, uri, helper.readSource(zip.inputStream(), "episodes.zip", false, path), editing, helper)
        suspend fun install(draft: SubtitleDraft, encoding: SubtitleEncoding) =
            session.install(draft, encoding, draft.decode(encoding), dir, helper) {}
        try {
            val original = install(pick(en), SubtitleEncoding.UTF8)
            val track = session.tracks.single()
            val changed = pick(zh, track)
            check(changed.replacing === track)
            assertEquals(SubtitleEncoding.AUTO, changed.initialEncoding)
            assertEquals(cue("繁體字幕 歡迎觀看"), changed.decode(changed.initialEncoding).text)
            assertEquals(SubtitleEncoding.UTF8, pick(en, changed.editing).initialEncoding)
            assertEquals(cue("Hello"), original.readText())

            val updated = install(changed, changed.initialEncoding)
            check(!original.exists() && session.tracks.single().file == updated)
            assertEquals(zh, session.tracks.single().entryName)
            assertEquals(cue("繁體字幕 歡迎觀看"), updated.readText())
            install(pick(zh), SubtitleEncoding.BIG5)
            assertEquals(SubtitleEncoding.BIG5, pick(zh).initialEncoding)
            assertEquals(SubtitleEncoding.AUTO, pick(en, session.tracks.single()).initialEncoding)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun archiveEditsCannotDuplicateAnotherLoadedEntry() = runBlocking {
        val dir = Files.createTempDirectory("bt-zip-edit").toFile()
        val session = SubtitleSession()
        val entries = listOf("zh/episode.srt", "en/episode.srt", "fr/episode.srt")
        fun pick(path: String, editing: SubtitleSession.Track? = null) = SubtitleDraft(
            session, Uri.parse("content://docs/pack.zip"), SubtitleSource(path, cue(path).encodeToByteArray(), entries), editing, helper,
        )
        var attached = 0
        suspend fun install(draft: SubtitleDraft) =
            session.install(draft, SubtitleEncoding.UTF8, draft.decode(SubtitleEncoding.UTF8), dir, helper) { attached++ }
        try {
            val first = install(pick(entries[0]))
            val editing = session.tracks.single()
            val pendingEdit = pick(entries[1], editing)
            val pendingImport = pick(entries[1])
            val second = install(pick(entries[1]))
            check(pendingEdit.entriesOnOtherTracks.isEmpty() && pick(entries[1]).entriesOnOtherTracks.isEmpty())
            assertEquals(setOf(entries[1]), pick(entries[0], editing).entriesOnOtherTracks)
            for (draft in listOf(pendingEdit, pendingImport, pick(entries[1], editing))) {
                assertThrows<IOException> { install(draft) }
            }
            assertEquals(2, attached)
            assertEquals(listOf(first, second), session.tracks.map { it.file })
            assertEquals(setOf(first, second), dir.listFiles()!!.toSet())
            val third = install(pick(entries[2], editing))
            assertEquals(listOf(third, second), session.tracks.map { it.file })
            check(!first.exists() && second.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun repeatedDocumentsRefreshOnlyTheirOwnTrack() = runBlocking {
        val dir = Files.createTempDirectory("bt-reimport").toFile()
        val session = SubtitleSession()
        fun pick(folder: String, text: String) = SubtitleDraft(
            session, Uri.parse("content://docs/$folder/same.srt"),
            SubtitleSource("same.srt", cue(text).toByteArray(charset("Big5"))), null, helper,
        )
        suspend fun load(draft: SubtitleDraft, encoding: SubtitleEncoding = draft.initialEncoding) =
            session.install(draft, encoding, draft.decode(encoding), dir, helper) {}
        try {
            val pending = pick("a", "舊版")
            val first = load(pick("a", "等等"), SubtitleEncoding.BIG5)
            assertThrows<IOException> { load(pending) }
            val other = pick("b", "謝謝")
            assertEquals(SubtitleEncoding.AUTO, other.initialEncoding)
            val second = load(other, SubtitleEncoding.BIG5)
            val refresh = pick("a", "再見")
            assertEquals(SubtitleEncoding.BIG5, refresh.initialEncoding)
            check(refresh.editing == null && refresh.replacing === session.tracks.first())
            assertEquals(cue("等等"), first.readText())
            val updated = load(refresh)
            assertEquals(listOf(updated, second), session.tracks.map { it.file })
            assertEquals(cue("再見"), updated.readText())
            assertEquals(cue("謝謝"), second.readText())
            assertThrows<IOException> { load(refresh) }
            assertEquals(setOf(updated, second), dir.listFiles()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun missingDocumentUrisDoNotGroupUnrelatedTracks() = runBlocking {
        val dir = Files.createTempDirectory("bt-unnamed").toFile()
        val session = SubtitleSession()
        try {
            for (line in listOf("First", "Second")) {
                val source = SubtitleSource("same.srt", cue(line).encodeToByteArray())
                val draft = SubtitleDraft(session, Uri.EMPTY, source, null, helper)
                session.install(draft, draft.initialEncoding, draft.decode(draft.initialEncoding), dir, helper) {}
            }
            assertEquals(listOf(cue("First"), cue("Second")), session.tracks.map { it.file.readText() })
        } finally {
            dir.deleteRecursively()
        }
    }

    fun replacementRollsBackAndRejectsStaleDrafts() = runBlocking {
        val dir = Files.createTempDirectory("bt-subtitle-track").toFile()
        val session = SubtitleSession()
        val source = SubtitleSource("sample.srt", cue("等等").toByteArray(charset("Big5")))
        val first = SubtitleDraft(session, Uri.EMPTY, source, null, helper)
        try {
            val gbk = first.decode(SubtitleEncoding.GBK)
            val initial = session.install(first, SubtitleEncoding.GBK, gbk, dir, helper) {}
            val edit = SubtitleDraft(session, Uri.EMPTY, source, session.tracks.single(), helper)
            assertEquals(SubtitleEncoding.GBK, edit.initialEncoding)
            val corrected = edit.decode(SubtitleEncoding.BIG5)
            // Dismissing the preview or failing to attach must leave the first track untouched.
            assertEquals(cue("单单"), initial.readText())
            val rejected = runCatching {
                session.install(edit, SubtitleEncoding.BIG5, corrected, dir, helper) { throw IOException("rejected") }
            }
            check(rejected.exceptionOrNull() is IOException)
            assertEquals(initial, session.tracks.single().file)
            assertEquals(listOf(initial), dir.listFiles()!!.toList())
            val updated = session.install(edit, SubtitleEncoding.BIG5, corrected, dir, helper) {
                check(initial.exists())
                assertEquals(cue("等等"), it.readText())
            }
            assertEquals(updated, session.tracks.single().file)
            assertEquals(SubtitleEncoding.BIG5, session.tracks.single().encoding)
            assertEquals(listOf(updated), dir.listFiles()!!.toList())
            for (stale in listOf(session, SubtitleSession())) {
                val result = runCatching {
                    stale.install(edit, SubtitleEncoding.BIG5, corrected, dir, helper) { error("Stale attachment") }
                }
                check(result.exceptionOrNull() is IOException)
            }
            assertEquals(listOf(updated), dir.listFiles()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun archive(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
