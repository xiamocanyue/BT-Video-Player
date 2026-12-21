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

    fun previewKeepsArrowsAndNumbersInUnnumberedCues() {
        val text = "00:00:00 --> 00:00:20,900\r\n出口 --> 右侧\r\n42\r\n" +
            "00:00:20.90 --> 00:00:35\r\n7\r\n00:00:36 --> 00:03:40.5\r\n8"
        assertEquals("出口 --> 右侧\n42\n7", subtitlePreview(text))
        assertEquals("42", subtitlePreview(cue("42")))
    }

    fun previewDistinguishesSrtIndicesFromNumericDialogue() {
        val text = "\uFEFF17\n00:00:00,000 --> 00:00:20,000\n站台\n2026\n 018 \n" +
            "00:00:21,000 --> 00:00:45,000 X1:20 X2:100\n<i>下一站</i>"
        assertEquals("站台\n2026\n下一站", subtitlePreview(text))
        assertEquals("2\n3", subtitlePreview(cue("2") + "9\n00:00:03,000 --> 00:00:04,000\n3"))
        val noSeparator = "1\n00:00:01,000 --> 00:00:02,000\n2\n00:00:02,000 --> 00:00:03,000\n3"
        assertEquals("2\n3", subtitlePreview(noSeparator))
    }

    fun previewKeepsDialogueInWebVttAndAssWithoutCueMetadata() {
        val vtt = "WEBVTT\n\nNOTE editor\nhidden\n\nintro\n00:01.000 --> 00:03.000 align:start\n" +
            "<b>出口 --> 右侧</b>\n\n2\n00:03.000 --> 00:04.000\n42"
        assertEquals("出口 --> 右侧\n42", subtitlePreview(vtt))
        val ass = "[Events]\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\\b1}出口 --> 右侧\\N42"
        assertEquals("出口 --> 右侧 42", subtitlePreview(ass))
    }

    fun previewTreatsEventsInsideTimedCuesAsDialogue() {
        val srt = cue("请打开 [Events] 选项\n[Events]\n返回")
        assertEquals("请打开 [Events] 选项\n[Events]\n返回", subtitlePreview(srt))
        val vtt = "WEBVTT\n\n00:00.000 --> 00:02.000\n[Events]\n\n00:02.000 --> 00:03.000\n继续"
        assertEquals("[Events]\n继续", subtitlePreview(vtt))
    }

    fun previewSkipsEntireWebVttMetadataBlocks() {
        val timing = "00:01.000 --> 00:03.000"
        val header = "\uFEFFWEBVTT\n\nNOTE\t编辑\n$timing\n注释\n\nSTYLE\n$timing\n样式\n\n" +
            "REGION\n$timing\n区域\n\nNOTE\n$timing\n忽略\n\n"
        assertEquals("", subtitlePreview(header))
        val text = header + "chapter\n$timing align:start\nNOTE 1\nSTYLE\nREGION"
        assertEquals("NOTE 1\nSTYLE\nREGION", subtitlePreview(text.replace("\n", "\r\n")))
    }

    fun previewReadsAssTextFromTheDeclaredEventsFormat() {
        val text = "[Script Info]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,标题\n" +
            "[V4+ Styles]\nFormat: Name, Fontname\n[Events]\nFormat: Start, End, Text\n" +
            "Comment: 0:00:01.00,0:00:02.00,注释\nDialogue: 0:00:01.00,0:00:02.00,{\\b1}你好,世界\\N再见\n" +
            "Format: Layer, Start, End, TEXT\nDialogue: 0,0:00:02.00,0:00:03.00,第二行\n" +
            "[Fonts]\nDialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,忽略"
        assertEquals("你好,世界 再见\n第二行", subtitlePreview(text))
        val ssa = "Dialogue: Marked=0,0:00:01.00,0:00:03.00,Default,,0,0,0,,默认,格式"
        assertEquals("默认,格式", subtitlePreview(ssa))
    }

    fun previewFindsAssDialogueAfterLongHeadersAndComments() {
        val header = "[Script Info]\n" + "; production notes\n".repeat(4_000) +
            "[Events]\nFormat: Start, End, Text\n" +
            "Comment: 0:00:00.00,0:00:02.00,注释\n".repeat(2_000)
        assertEquals("", subtitlePreview(header))
        val dialogue = "Dialogue: 0:00:02.00,0:00:03.00,{\\i1}你好,世界\\N再见"
        assertEquals("你好,世界 再见", subtitlePreview(header + dialogue))
    }

    fun previewSkipsLongVttNotesWithoutLosingTheFirstCue() {
        val timing = "00:01.000 --> 00:03.000"
        val header = "WEBVTT\n\nNOTE\n" + "Production note\n".repeat(9_000) + "$timing\n注释\n\n"
        assertEquals("", subtitlePreview(header))
        assertEquals("甲\n乙\n丙", subtitlePreview(header + "$timing\n<v 旁白>甲<br>乙\n丙\n丁"))
    }

    fun previewKeepsComparisonsAndLiteralBrackets() {
        val text = "2 < 3 且 5 > 4\nA --> B\n<未知> <b>结束</b>"
        assertEquals("2 < 3 且 5 > 4\nA --> B\n<未知> 结束", subtitlePreview(cue(text)))
        assertEquals("a<b && c>d", subtitlePreview(cue("a<b && c>d")))
    }

    fun previewShowsOnlyThreeLinesAfterSubtitleBreaks() {
        val text = "{\\an8}<I>开门</I><br />请下车<BR><font color=\"#ff6600\">出口 &amp; 入口</font>\n结束"
        assertEquals("开门\n请下车\n出口 & 入口", subtitlePreview(cue(text)))
    }

    fun previewDecodesEntitiesOnceAndSkipsVttCueTags() {
        val text = "WEBVTT\n\n00:01.000 --> 00:04.000\n<v 主持人><c.red>1</c><00:02.000> &lt;i&gt; " +
            "&#x4E2D;&#25991; &amp;lt; &unknown; AT&T</v>"
        assertEquals("1 <i> 中文 &lt; &unknown; AT&T", subtitlePreview(text))
    }

    fun platformTextKeepsLineBreaksAndUnrecognizedMarkup() {
        assertEquals("下一站\n终点", plainSubtitleText("<i>下一站</i>\n<B>终点</B>"))
        assertEquals("开门\n请下车", plainSubtitleText("{\\an8}开门<br>请下车"))
        val literal = "2 < 3 且 5 > 4\nA --> B\n<未知> &copy &oops; <b\n> 42"
        assertEquals(literal, plainSubtitleText(literal))
        assertEquals("<b> &lt; & 中文", plainSubtitleText("&lt;b&gt; &amp;lt; &amp; &#x4e2d;&#25991;"))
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
