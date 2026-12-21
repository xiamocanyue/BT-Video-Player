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

    fun unnumberedSrtGetsIndicesOnlyInThePlaybackCopy() = runBlocking {
        val original = "00:00:00,000 --> 00:00:20,000\r\n出口 --> 右侧\r\n42\r\n" +
            "00:00:20,000 --> 00:00:45,000\r\n7\r\n00:00:45,000 --> 00:03:40,000\r\n8"
        val source = original.toByteArray(charset("GBK"))
        val dir = Files.createTempDirectory("bt-srt-playback").toFile()
        try {
            val output = helper.convert(source.inputStream(), "test.SRT", dir, charset("GBK"))
            val expected = "1\n00:00:00,000 --> 00:00:20,000\n出口 --> 右侧\n42\n\n" +
                "2\n00:00:20,000 --> 00:00:45,000\n7\n\n3\n00:00:45,000 --> 00:03:40,000\n8"
            assertEquals(expected, output.readText())
            assertEquals(original, helper.decode(source, charset("GBK")))
            assertEquals(expected, helper.playbackSrt(expected))
        } finally {
            dir.deleteRecursively()
        }
    }

    fun srtNumberingHandlesWholeSecondsAndKeepsExistingIndices() {
        val start = "00:00:01 --> 00:00:02\n<i>你好</i>\n\n"
        val first = "1\n00:00:01,000 --> 00:00:02,000\n<i>你好</i>\n\n"
        val next = "00:00:02,000 --> 00:00:04,000\n再见"
        assertEquals(first + "2\n" + next, helper.playbackSrt("\r\n" + start + next))
        assertEquals(first + "2\n" + next, helper.playbackSrt(start + "2\n" + next))
        val numbered = "27\r\n" + next.replace("\n", "\r\n")
        assertEquals(numbered, helper.playbackSrt(numbered))
        val malformed = "00:00:01,000 --> 00:72:00,000\ninvalid"
        assertEquals(malformed, helper.playbackSrt(malformed))
    }

    fun unnumberedSrtHandlesMixedTimestampPrecision() {
        val mixed = "00:00:00 --> 00:00:20,900\r\n混合 开始\r\n00:00:20.90 --> 00:00:35\r\n精确 切换\r\n" +
            "00:00:36 --> 00:03:40.5\r\n混合 结束"
        val expected = "1\n00:00:00,000 --> 00:00:20,900\n混合 开始\n\n" +
            "2\n00:00:20,900 --> 00:00:35,000\n精确 切换\n\n3\n00:00:36,000 --> 00:03:40,500\n混合 结束"
        assertEquals(expected, helper.playbackSrt(mixed))
        assertEquals(expected, helper.playbackSrt(expected))
    }

    fun shortSrtTimestampsGainHoursBeforeNumbering() {
        val raw = "00:00.000 --> 00:20,900\r\n站台入口\r\n00:20,90 --> 00:35.50\r\n候车大厅\r\n" +
            "01:00,050 --> 03:40.5\r\n最后一站"
        val expected = "1\n00:00:00,000 --> 00:00:20,900\n站台入口\n\n" +
            "2\n00:00:20,900 --> 00:00:35,500\n候车大厅\n\n3\n00:01:00,050 --> 00:03:40,500\n最后一站"
        assertEquals(expected, helper.playbackSrt(raw))
        assertEquals(expected, helper.playbackSrt(expected))
    }

    fun mixedHourSrtKeepsIndicesAndClockText() {
        val raw = "17\r\n00:00,000 --> 00:00:20,900 X1:20\r\n08:00 --> 12:00\r\n\r\n" +
            "18\r\n00:00:20.9 --> 01:35,500\r\n时间 11:20.3 --> 12:00.5\r\n"
        val expected = raw.replaceFirst("00:00,000", "00:00:00,000")
            .replace("00:00:20.9 --> 01:35,500", "00:00:20,900 --> 00:01:35,500")
        assertEquals(expected, helper.playbackSrt(raw))
        for (line in listOf("60:00,000 --> 70:00,000", "00:01.000 --> 00:61.000", "01:02 --> 03:04,000",
            "00:01,0000 --> 00:20,000", "00:01. --> 00:02.999")) {
            assertEquals(line, helper.playbackSrt(line))
        }
    }

    fun numberedSrtPadsShortFractionsWithoutRewritingDialogue() {
        val line = "00:00:02,05 --> 00:00:20.9 X1:20 X2:100"
        val file = "27\r\n$line\r\n<i>时间 00:00:02,05 --> 00:00:20.9</i>\r\n\r\n" +
            "28\r\n00:00:20,90 --> 00:00:35\r\n下半场\r\n"
        val expected = file.replaceFirst(line, "00:00:02,050 --> 00:00:20,900 X1:20 X2:100")
            .replace("00:00:20,90 --> 00:00:35", "00:00:20,900 --> 00:00:35,000")
        assertEquals(expected, helper.playbackSrt(file))
        val invalid = "27\n00:00:02,0512 --> 00:00:20.9\n00:00:20,90 --> 00:00:72\n"
        assertEquals(invalid, helper.playbackSrt(invalid))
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
        val zip = archive("sub/a.ass" to first, "sub/b.srt" to second)
        val normal = helper.readSource(zip.inputStream(), "mixed.ZIP", false)
        val platform = helper.readSource(zip.inputStream(), "mixed.zip", true)
        assertEquals("sub/a.ass", normal.name)
        assertEquals("sub/b.srt", platform.name)
        assertEquals(cue("等等"), helper.decode(normal.bytes, charset("Big5")))
        val again = helper.readSource(zip.inputStream(), "mixed.zip", false, platform.name)
        assertEquals(cue("片尾"), helper.decode(again.bytes, charset("GBK")))
        assertThrows<IOException> { helper.readSource(zip.inputStream(), "a.zip", false, "gone.srt") }
        val bad = archive("ok.srt" to first, "../bad.srt" to second)
        assertThrows<IOException> { helper.readSource(bad.inputStream(), "bad.zip", false) }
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
