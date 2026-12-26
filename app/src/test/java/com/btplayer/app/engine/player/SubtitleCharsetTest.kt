package com.btplayer.app.engine.player

import android.net.Uri
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import com.btplayer.app.ui.player.subtitlePreview
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

class SubtitleCharsetTest {
    private val helper = SubtitleCharsetHelper()

    fun westernSubtitlesSupportFallbackAndExplicitCorrection() = runBlocking {
        val western = charset("windows-1252")
        val text = cue("“Café” — déjà vu!")
        val bytes = text.toByteArray(western)
        val decoded = helper.decodeWithCharset(bytes)
        assertEquals(western, decoded.charset)
        assertEquals(text, decoded.text)
        assertEquals("“Café” — déjà vu!", subtitlePreview(decoded.text))
        val ambiguous = cue("François").toByteArray(western)
        assertEquals(charset("GB18030"), helper.decodeWithCharset(ambiguous).charset)
        val source = SubtitleSource("sample.srt", ambiguous)
        val draft = SubtitleDraft(SubtitleSession(), Uri.EMPTY, source, null, helper)
        assertThrows<IOException> { helper.decode(byteArrayOf(-17, -69, -65) + bytes) }
        assertThrows<IOException> { helper.decode(bytes + 0.toByte()) }
        assertThrows<IOException> { helper.decode(byteArrayOf(-1)) }
        assertEquals(cue("François"), draft.decode(SubtitleEncoding.WINDOWS_1252).text)
    }

    fun smartApostrophesInEnglishContractionsSurviveAutomaticDecoding() = runBlocking {
        val western = charset("windows-1252")
        for (line in listOf("Don’t move.", "I’m ready!", "They’ve left. We’ll see.", "IT’S OK.", "You’re here, I’d stay.")) {
            val original = cue(line)
            val bytes = original.toByteArray(western)
            val source = helper.readSource(bytes.inputStream(), "English.srt", false)
            val draft = SubtitleDraft(SubtitleSession(), Uri.EMPTY, source, null, helper)
            val decoded = draft.decode(SubtitleEncoding.AUTO)
            assertEquals(western, decoded.charset)
            assertEquals(original, decoded.text)
            assertEquals(line, subtitlePreview(decoded.text))
            // Explicit Chinese decoding of the very same bytes must still be possible.
            val chinese = draft.decode(SubtitleEncoding.GB18030)
            assertEquals(String(bytes, charset("GB18030")), chinese.text)
            check(chinese.text != original)
            check(source.bytes.contentEquals(bytes))
        }
    }

    fun smartApostropheDetectionRequiresWholeWordsAndNoOtherHighBytes() {
        val gbk = charset("GBK")
        val pair = String(byteArrayOf(0x92.toByte(), 't'.code.toByte()), gbk)
        for (line in listOf("ABC$pair", "XDon$pair", "Don${pair}x", "Don$pair 你好", "Don$pair ABC$pair")) {
            val text = cue(line)
            assertEquals(text, helper.decode(text.toByteArray(gbk)))
        }
        val utf8 = cue("Don’t move. 别动！")
        assertEquals(utf8, helper.decode(utf8.encodeToByteArray()))
        val bytes = cue("Don’t").toByteArray(charset("windows-1252"))
        assertThrows<IOException> { helper.decode(byteArrayOf(-17, -69, -65) + bytes) }
        assertThrows<IOException> { helper.decode(bytes + 0.toByte()) }
    }

    fun westernFallbackRequiresMoreThanAnAdjacentMultibyteRun() {
        val western = charset("windows-1252")
        for ((line, cs) in listOf("Hello你好" to charset("GBK"), "ABC世界" to Charsets.UTF_8)) {
            val original = cue(line).trimEnd().toByteArray(cs)
            val truncated = original.copyOf(original.size - 1)
            assertThrows<IOException> { helper.decode(truncated) }
            assertThrows<IOException> { helper.decode(truncated + "\r\n".encodeToByteArray()) }
            assertEquals(String(truncated, western), helper.decode(truncated, western))
        }
        // A standalone dash forces the legacy multibyte decoders to fail without supplying
        // an ASCII neighbour of its own. The word must supply the evidence for the fallback.
        for (line in listOf("Café", "“Été”", "¿Qué tal?", "It’s fine!")) {
            val text = cue("— $line")
            val bytes = text.toByteArray(western)
            assertEquals(text, helper.decode(bytes))
        }
    }

    private fun cue(text: String) = "1\r\n00:00:01,000 --> 00:00:03,000\r\n$text\r\n\r\n"

    fun unsupportedArchivesAreIdentifiedBeforeSubtitlePreview() {
        val rar = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
        val sevenZip = byteArrayOf(55, 122, -68, -81, 39, 28)
        for (platform in listOf(false, true)) {
            for ((name, bytes) in listOf("pack.RaR" to byteArrayOf(), "pack.7Z" to byteArrayOf(),
                "pack.zip" to rar, "file.srt" to sevenZip)) {
                assertThrows<UnsupportedSubtitleArchive> { helper.readSource(bytes.inputStream(), name, platform) }
            }
        }
    }

    fun renamedZipUsesArchiveSelectionAndValidation() {
        val first = cue("第一条").encodeToByteArray()
        val second = cue("第二条").toByteArray(charset("GBK"))
        val zip = archive("first.ass" to first, "sub/second.srt" to second)
        for (name in listOf("renamed.srt", "download")) {
            check(helper.readSource(zip.inputStream(), name, false).name == "first.ass")
            check(helper.readSource(zip.inputStream(), name, true).bytes.contentEquals(second))
            val chosen = helper.readSource(zip.inputStream(), name, false, "sub/second.srt")
            check(chosen.name == "sub/second.srt" && chosen.bytes.contentEquals(second))
            assertThrows<IOException> { helper.readSource(zip.inputStream(), name, false, "missing.srt") }
        }
        val bad = archive("ok.srt" to first, "../bad.srt" to second)
        assertThrows<IOException> { helper.readSource(bad.inputStream(), "bad.srt", false) }
        assertThrows<IOException> { helper.readSource(zip.copyOf(4).inputStream(), "short.srt", false) }
    }

    fun archiveProbePreservesShortReadsAndOtherFailures() {
        val bytes = cue("片尾").toByteArray(charset("GBK"))
        for (name in listOf("movie.rar.srt", "movie.7z.zip")) {
            val data = if (name.endsWith(".zip")) archive("test.srt" to bytes) else bytes
            val input = object : java.io.InputStream() {
                var index = 0
                override fun read() = if (index < data.size) data[index++].toInt() and 255 else -1
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(1, len))
            }
            check(helper.readSource(input, name, true).bytes.contentEquals(bytes))
        }
        val short = byteArrayOf(82, 97, 114)
        check(helper.readSource(short.inputStream(), "short.srt", false).bytes.contentEquals(short))
        val error = runCatching { helper.readSource(short.inputStream(), "broken.zip", false) }.exceptionOrNull()
        check(error is IOException && error !is UnsupportedSubtitleArchive)
    }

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

    fun srtPreambleDoesNotHideTheFirstCueOrModifyTheOriginal() = runBlocking {
        val time = "00:00:01,000 --> 00:00:03,000 X1:20"
        val body = "$time\r\n<i>早上好</i>\r\n2026\r\n\r\n18\r\n00:00:04,000 --> 00:00:05,000\r\n片名"
        val header = "片名 01\r\n# 说明\r\n[offset:0]\r\n\r\n"
        val text = header + " \t017 \t\r\n  " + body
        val bytes = text.toByteArray(charset("GBK"))
        val dir = Files.createTempDirectory("bt-srt-intro").toFile()
        val output = helper.convert(bytes.inputStream(), "film.SRT", dir, charset("GBK"))
        try {
            val expected = "017\r\n$body"
            assertEquals(expected, output.readText())
            assertEquals(expected, helper.playbackSrt(expected))
            assertEquals(text, helper.decode(bytes, charset("GBK")))
            assertEquals("早上好\n2026\n片名", subtitlePreview(text))
        } finally {
            output.delete()
            dir.delete()
        }
    }

    fun srtPreambleKeepsUntimedFilesOtherFormatsAndEarlierCues() {
        val time = "00:00:01,000 --> 00:00:03,000"
        val cue = "$time\n你好"
        assertEquals("1\n$cue", helper.playbackSrt("影片\n\n$cue"))
        assertEquals("23\n$cue", helper.playbackSrt("\n   \n23\n$cue"))
        assertEquals("2\n$cue", helper.playbackSrt("制作说明\n1\n00:00:00 --> 00:00:01\n\n2\n$cue"))
        for (text in listOf(
            "只有标题", "制作说明\n$time\n\n", "WEBVTT\n\n$cue",
            "1\n00:00:00,000 --> 00:60:00,000\n保留\n\n2\n$cue",
            "[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,对白\n$cue",
        )) assertEquals(text, helper.playbackSrt(text))
        assertEquals("未识别的文本", subtitlePreview("未识别的文本"))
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

    fun srtTimingWhitespaceLoadsAndSeeksWithoutLeakingMetadata() {
        for (gap in listOf("", "\t", "  ", "\u3000", "\u00A0", "\u202F", "\u200B")) {
            val separator = if (gap.length == 1) gap else " "
            val first = "00:00:01,000$gap-->$gap" + "00:00:03,000${separator}X1:20 X2:100"
            val raw = "　17　\r\n\t$first\r\n第一句\r\n\r\n\uFEFF18\r\n\uFEFF00:00:03,000-->00:00:05,000\r\n第二句"
            val expected = "17\r\n00:00:01,000 --> 00:00:03,000 X1:20 X2:100\r\n第一句\r\n\r\n" +
                "18\r\n00:00:03,000 --> 00:00:05,000\r\n第二句"
            assertEquals("srt", helper.detectFormat("17\n$first\n第一句"))
            assertEquals("srt", helper.detectFormat("18\n\uFEFF00:00:03,000-->00:00:05,000\n第二句"))
            assertEquals("第一句\n第二句", subtitlePreview(raw))
            val copy = helper.playbackSrt(raw)
            assertEquals(expected, copy)
            assertEquals(expected, helper.playbackSrt(copy))
            val timeline = PlatformSrt(copy.lineSequence())
            assertEquals("第一句", timeline.frameAt(2999).text)
            assertEquals("第二句", timeline.frameAt(3000).text)
            assertEquals(null, timeline.frameAt(5000).text)
        }
    }

    fun srtWhitespaceRepairPreservesDialogueAndRejectsSplitRanges() {
        val body = "你　-->　我\n　42　\n"
        val raw = "1\n00:00:01,000 --> 00:00:02,000\n$body" + "00:00:02,000-->00:00:03,000\n终点"
        val expected = "1\n00:00:01,000 --> 00:00:02,000\n$body\n2\n00:00:02,000 --> 00:00:03,000\n终点"
        assertEquals(expected, helper.playbackSrt(raw))
        assertEquals("你　-->　我\n42\n终点", subtitlePreview(raw))
        assertEquals("17\n00:00:01,000 --> 00:00:02,000\n台词",
            helper.playbackSrt("片名\n\n　17　\n\uFEFF00:00:01,000-->00:00:02,000\n台词"))
        for (range in listOf("00:00:01,000\n-->00:00:02,000", "00:00:01,000　-->　00:00:72,000",
            "00:00:01,000　-->　00:00:01,000", "09:00　-->　18:00")) {
            val sample = "1\n$range\n正文"
            assertEquals(null, helper.detectFormat(sample))
            assertEquals(sample, helper.playbackSrt(sample))
        }
    }

    fun srtFractionsKeepMillisecondBoundariesAcrossImportAndSeek() = runBlocking {
        val directory = Files.createTempDirectory("srt-fractions").toFile()
        try {
            for (fraction in listOf("5432", "54321", "543210")) {
                val raw = "标题\r\n\r\n17\r\n00:00:00,000000 --> 00:01:20.$fraction X1:10\r\n" +
                    "第一句 2.123456\r\n\r\n18\r\n01:20,$fraction-->00:03:40.9\r\n第二句\r\n"
                val original = raw.toByteArray()
                assertEquals("srt", helper.detectFormat(raw))
                assertEquals("第一句 2.123456\n第二句", subtitlePreview(raw))
                val copy = helper.convert(original.inputStream(), "test.srt", directory)
                val playback = copy.readText()
                assertEquals("17\r\n00:00:00,000 --> 00:01:20,543 X1:10\r\n第一句 2.123456\r\n\r\n" +
                    "18\r\n00:01:20,543 --> 00:03:40,900\r\n第二句\r\n", playback)
                assertEquals(playback, helper.playbackSrt(playback))
                val timeline = PlatformSrt(playback.lineSequence())
                assertEquals("第二句", timeline.frameAt(90_000).text)
                assertEquals("第一句 2.123456", timeline.frameAt(80_542).text)
                assertEquals("第二句", timeline.frameAt(80_543).text)
                assertEquals(null, timeline.frameAt(220_900).text)
                check(original.contentEquals(raw.toByteArray()))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    fun srtAllowsUnpaddedFieldsWithoutAcceptingBrokenClocks() {
        val raw = "0:0:0.1 --> 0:1:2.000999\n开始\n\n0:1:2.000999 --> 0:1:5.9000\n下一句"
        assertEquals("srt", helper.detectFormat(raw))
        assertEquals("开始\n下一句", subtitlePreview(raw))
        assertEquals("1\n00:00:00,100 --> 00:01:02,000\n开始\n\n2\n00:01:02,000 --> 00:01:05,900\n下一句",
            helper.playbackSrt(raw))
        for (range in listOf("0:60:0 --> 0:61:0", "0:0:0 --> 0:0:60", "1:2 --> 2:3",
            "00:01.1234567 --> 00:02.5", "00:01.0001 --> 00:01.0009", "01:01.123456 --> 01:01.1234")) {
            val invalid = "1\n$range\n台词"
            assertEquals(null, helper.detectFormat(invalid))
            assertEquals(invalid, helper.playbackSrt(invalid))
        }
        assertEquals(null, helper.detectFormat("WEBVTT\n\n00:00.000000 --> 00:02.555555\n台词"))
        assertEquals(null, helper.detectFormat("00:00:00,000000 --> 00:00:05,123456\n"))
    }

    fun paddedBreaksBeforeSrtHeadersKeepNumbersAndRemoveInvisibleRows() {
        val first = "1\n00:00:01,000 --> 00:00:02,000\n"
        val next = "00:00:02,000 --> 00:00:03,000\n终点"
        for (pad in listOf(" ", "\t", "\u3000", "\u00A0", "\uFEFF", "\u200B", " \n\t\n\u3000")) {
            for ((body, index) in listOf("第一句" to "22.\n", "年份\n2026" to "", "2" to "")) {
                val raw = "$first$body\n$pad\n$index$next"
                val copy = helper.playbackSrt(raw)
                val expectedIndex = if (index.isEmpty()) "2" else "22"
                assertEquals("$first$body\n\n$expectedIndex\n$next", copy)
                assertEquals(copy, helper.playbackSrt(copy))
                assertEquals("$body\n终点", subtitlePreview(raw))
                for (text in listOf(raw, copy)) {
                    val timeline = PlatformSrt(text.lineSequence())
                    assertEquals(body, timeline.frameAt(1_999).text)
                    assertEquals("终点", timeline.frameAt(2_000).text)
                }
            }
            assertEquals(null, helper.detectFormat(first + pad))
        }
    }

    fun paddedBreaksPreserveDialogueSpacingAndHandleLongRuns() {
        val first = "1\r\n00:00:01,000 --> 00:00:02,000\r\n　第一句　\r\n"
        val second = "2\r\n00:00:02,000 --> 00:00:03,000\r\n下一句"
        val inside = "\u00A0\r\n  第二行　\r\n"
        val raw = first + inside + "\t\r\n".repeat(10_000) + second
        assertEquals(first + inside + "\r\n" + second, helper.playbackSrt(raw))
    }

    fun bilingualSrtRowsSurvivePlaybackCopyPreviewAndSeek() {
        val first = "1\n00:00:01,000 --> 00:00:02,000\n"
        val next = "\n\n2\n00:00:02,000 --> 00:00:03,000\n再见"
        for (pad in listOf(" ", "    ", "\t", "\u00A0", "\u3000", "\uFEFF", "\u200B", " \n\t")) {
            val raw = "${first}你好\n$pad\nHello$next"
            val copy = helper.playbackSrt(raw)
            check(!copy.contains("\n \n") && !copy.contains("\n    \n"))
            assertEquals(copy, helper.playbackSrt(copy))
            for (input in listOf(raw, copy)) {
                assertEquals("你好\nHello\n再见", subtitlePreview(input))
                val timeline = PlatformSrt(input.lineSequence())
                assertEquals("再见", timeline.frameAt(2_000).text)
                val gap = "\n\u00A0".repeat(pad.lines().size)
                assertEquals("你好$gap\nHello", timeline.frameAt(1_999).text)
            }
        }
    }

    fun srtPaddingDoesNotHideTheOnlyLineOrAttachUntimedNotes() {
        val time = "1\r\n00:00:01,000 --> 00:00:02,000\r\n"
        val next = "42.\r\n00:00:02,000 --> 00:00:03,000\r\n下一句"
        val cue = "$time \r\n第一句"
        assertEquals("srt", helper.detectFormat(cue))
        assertEquals(null, helper.detectFormat("$time \r\n\u200B\r\n"))
        assertEquals(null, helper.detectFormat("$time \r\n\r\n说明"))
        val raw = "$cue\r\n\r\n说明\r\n\r\n$next"
        val copy = helper.playbackSrt(raw)
        check(copy.contains("第一句\r\n \r\n\r\n说明"))
        assertEquals(copy, helper.playbackSrt(copy))
        for (input in listOf(raw, copy)) {
            assertEquals("第一句\n下一句", subtitlePreview(input))
            val timeline = PlatformSrt(input.lineSequence())
            assertEquals("第一句", timeline.frameAt(1_500).text?.trim())
            assertEquals("下一句", timeline.frameAt(2_000).text)
        }
    }

    fun packedDottedIndicesUseTheSameBoundariesInBothPlayersAndPreview() {
        for (eol in listOf("\n", "\r\n", "\r")) {
            val a = "00:00:01,000 --> 00:00:02,000"
            val b = "00:00:02,000 --> 00:00:03,000"
            val c = "00:00:03,000 --> 00:00:04,000"
            val raw = listOf("17.", a, "起点", "　018.\u200B", b, "中途", "\uFEFF19.", c, "终点").joinToString(eol)
            val expected = listOf("17", a, "起点", "", "018", b, "中途", "", "19", c, "终点").joinToString(eol)
            assertEquals("起点\n中途\n终点", subtitlePreview(raw))
            assertEquals(expected, helper.playbackSrt(raw))
            assertEquals(expected, helper.playbackSrt(expected))
            for (input in listOf(raw, expected)) {
                val timeline = PlatformSrt(input.lineSequence())
                assertEquals("中途", timeline.frameAt(2_000).text)
                assertEquals("终点", timeline.frameAt(3_000).text)
                assertEquals("起点", timeline.frameAt(1_999).text)
            }
        }
    }

    fun numericDialogueBeforeMissingIndicesIsNotConsumedByThePlayer() {
        val first = "1\n00:00:01,000 --> 00:00:02,000\n"
        val next = "00:00:02,000 --> 00:00:03,000\n下一句"
        for (text in listOf("2", "2.", "年份\n2026", "年份\n2026.")) {
            for (separator in listOf("\n", "\n\n")) {
                val input = first + text + separator + next
                val expected = first + text + "\n\n2\n" + next
                assertEquals(expected, helper.playbackSrt(input))
                assertEquals(expected, helper.playbackSrt(expected))
                assertEquals("$text\n下一句", subtitlePreview(input))
                assertEquals(text, PlatformSrt(expected.lineSequence()).frameAt(1_500).text)
            }
        }
        val repeated = first + "2.\n2.\n" + next
        assertEquals(first + "2.\n\n2\n" + next, helper.playbackSrt(repeated))
        assertEquals("2.\n下一句", subtitlePreview(repeated))
    }

    fun dottedSrtIndicesStayOutOfDialogue() {
        val raw = "17.\n00:00:01,000 --> 00:00:02,000\n年份\n2026.\n\n" +
            "18.\n00:00:02,000 --> 00:00:03,000\n2."
        val expected = raw.replace("17.\n", "17\n").replace("18.\n", "18\n")
        assertEquals(expected, helper.playbackSrt(raw))
        assertEquals("年份\n2026.\n2.", subtitlePreview(raw))
        val timeline = PlatformSrt(expected.lineSequence())
        assertEquals("年份\n2026.", timeline.frameAt(1_999).text)
        assertEquals("2.", timeline.frameAt(2_000).text)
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

    fun webVttRepairsHeaderAndTimestampsOnlyInPlaybackCopy() = runBlocking {
        val text = " \r\twebvtt - Chinese\r00:00:00 --> 00:00:08,5 line:80%\r你好\r\r" +
            "part 2\r00:08,50 --> 00:13.125 align:start\r再见\r"
        val bytes = text.toByteArray(charset("GBK"))
        val dir = Files.createTempDirectory("bt-vtt-playback").toFile()
        try {
            assertEquals("vtt", helper.detectFormat(text))
            assertEquals("你好\n再见", subtitlePreview(text))
            val output = helper.convert(bytes.inputStream(), "test.VTT", dir, charset("GBK"))
            val expected = "WEBVTT - Chinese\n\n00:00:00.000 --> 00:00:08.500 line:80%\n你好\n\n" +
                "part 2\n00:08.500 --> 00:13.125 align:start\n再见\n"
            assertEquals(expected, output.readText())
            assertEquals(expected, playbackWebVtt(expected))
            assertEquals(text, helper.decode(bytes, charset("GBK")))
        } finally {
            dir.deleteRecursively()
        }
    }

    fun webVttSeparatesPaddedBlocksAndKeepsCueIds() {
        val start = "WEBVTT\n\nNOTE editor\ncredit\n \t\n00:00.000 --> 00:01.000\n甲\n"
        val next = "00:01,5-->00:03,0 line:80%\n乙"
        for (gap in listOf(" ", "\t", "\u3000", " \t\u3000\n\u3000", " \t \n  ", "  \n \t\n\t \n   ", " \t\n")) {
            for (id in listOf("", "part two\n")) {
                val text = "$start$gap\n$id$next".replace("\n", "\r\n")
                assertEquals("vtt", helper.detectFormat(text))
                assertEquals("甲\n乙", subtitlePreview(text))
                val output = playbackWebVtt(text)
                val header = "WEBVTT\n\nNOTE editor\ncredit\n\n00:00.000 --> 00:01.000\n甲\n\n"
                assertEquals("$header${id}00:01.500 --> 00:03.000 line:80%\n乙", output)
                assertEquals(output, playbackWebVtt(output))
            }
        }
    }

    fun webVttRepairsIdeographicSpacingOnlyAtCueBoundaries() {
        val header = "WEBVTT\n\nNOTE editor\n示例\n"
        val body = "00:00.000\u3000-->\u300000:01.000\u3000line:80% align:start\n中\u3000文\n\u3000\n第二行"
        val source = "$header\u3000\n$body\n \t\u3000\npart\u30002\n00:01.000 --> 00:02.000\n乙"
        val expected = "$header\n00:00.000 --> 00:01.000 line:80% align:start\n中\u3000文\n\u3000\n第二行\n\n" +
            "part\u30002\n00:01.000 --> 00:02.000\n乙"
        assertEquals("vtt", helper.detectFormat("$header\u3000\n$body"))
        assertEquals("中\u3000文\n第二行\n乙", subtitlePreview(source))
        assertEquals(expected, playbackWebVtt(source))
        assertEquals(expected, playbackWebVtt(expected))
    }

    fun webVttRepairsMissingSeparatorsAndKeepsNumericCueIds() {
        val header = "WEBVTT\n\n"
        val start = "00:00.000 --> 00:02.000\n第一行\n第二行\n"
        val next = "00:02.000 --> 00:03.500 line:80%\n第三行"
        for ((id, following) in listOf("" to "", "1\n" to "2\n", "041\n" to "042\n")) {
            val packed = header + id + start + following + "00:02,0-->00:03,5 line:80%\n第三行"
            val expected = header + id + start + "\n" + following + next
            assertEquals("vtt", helper.detectFormat(packed))
            assertEquals("第一行\n第二行\n第三行", subtitlePreview(packed))
            assertEquals(expected, playbackWebVtt(packed.replace("\n", "\r\n")))
            assertEquals(expected, playbackWebVtt(expected))
        }
        val third = "\n00:04.000 --> 00:06.000\n尾句"
        assertEquals(header + start + "\n" + next + "\n" + third, playbackWebVtt(header + start + next + third))
    }

    fun webVttKeepsNumericDialogueAndIgnoresRangesInsideMetadata() {
        val start = "00:00.000 --> 00:02.000\n"
        val second = "00:02.000 --> 00:04.000"
        for (kind in listOf("NOTE editor", "STYLE", "REGION")) {
            val metadata = "WEBVTT\n\n$kind\n" + start + "注释\n$second\n示例\n"
            assertEquals(metadata, playbackWebVtt(metadata))
            assertEquals(null, helper.detectFormat(metadata))
            assertEquals("", subtitlePreview(metadata))
        }
        val prefix = "WEBVTT\n\n1\n$start"
        for (body in listOf("2", "价格\n99", "向左 --> 向右", "甲\n2\n乙")) {
            val first = prefix + body + "\n"
            assertEquals(first + "\n$second\n末句", playbackWebVtt(first + "$second\n末句"))
            assertEquals("$body\n末句".lines().take(3).joinToString("\n"), subtitlePreview(first + "$second\n末句"))
        }
        val first = prefix + "台词\n"
        for (rest in listOf("$second\n", "00:02.000 --> 00:01.000\n倒序", "00:01.000 --> 00:03.000\n重叠")) {
            assertEquals(first + rest, playbackWebVtt(first + rest))
        }
    }

    fun webVttIgnoresInvisiblePaddingAroundTimingAndBlockBoundaries() {
        for (pad in listOf("\uFEFF", "\u200B", " \t\uFEFF\u3000\u200B")) {
            val first = "${pad}00:00,0$pad-->${pad}00:02,0${pad}align:start"
            val next = "${pad}00:02.000 --> 00:04.000$pad"
            val header = "WEBVTT\n\nNOTE author\ncredits\n"
            val source = " $pad$header$pad\n$first\n甲\n$pad\ncue-2\n$next\n乙"
            val expected = header + "\n00:00.000 --> 00:02.000 align:start\n甲\n\ncue-2\n00:02.000 --> 00:04.000\n乙"
            assertEquals("vtt", helper.detectFormat(source))
            assertEquals("甲\n乙", subtitlePreview(source))
            assertEquals(expected, playbackWebVtt(source.replace("\n", "\r\n")))
            assertEquals(expected, playbackWebVtt(expected))
            assertEquals(expected.replace("cue-2\n", ""), playbackWebVtt(source.replace("$pad\ncue-2\n", "")))
        }
    }

    fun webVttPreservesInvisibleCharactersInTextButRequiresRealDialogue() {
        for (pad in listOf("\uFEFF", "\u200B")) {
            val cue = "WEBVTT\n\n00:00.000 --> 00:02.000\n"
            assertEquals(null, helper.detectFormat(cue + pad))
            assertEquals("", subtitlePreview(cue + pad))
            val dialogue = cue + "甲${pad}乙\n$pad\n丙"
            assertEquals(dialogue, playbackWebVtt(dialogue))
            assertEquals("甲${pad}乙\n丙", subtitlePreview(dialogue))
            val note = "WEBVTT\n\nNOTE example\n" + pad + "00:00.000 --> 00:02.000\n注释"
            assertEquals(null, helper.detectFormat(note))
            assertEquals("", subtitlePreview(note))
            assertEquals(note, playbackWebVtt(note))
        }
    }

    fun webVttKeepsDialogueAfterVisualSpacing() {
        val timing = "00:01.000 --> 00:02.000"
        for (spacing in listOf("\u00a0", "\u202f", " \t ", "\t \n   ")) {
            val text = "WEBVTT\n\n$timing\n甲\n$spacing\n乙\n"
            assertEquals(text, playbackWebVtt(text))
            assertEquals("甲\n乙", subtitlePreview(text))
            assertEquals("vtt", helper.detectFormat(text.replace("甲", spacing)))
        }
        val note = "WEBVTT\n\nNOTE editor\n\u00a0\n$timing\n示例"
        assertEquals(null, helper.detectFormat(note))
        assertEquals("", subtitlePreview(note))
        assertEquals(note, playbackWebVtt(note))
    }

    fun webVttPlaybackPreservesMetadataAndCueText() {
        val range = "00:00:01 --> 00:00:02"
        val notes = "WEBVTT\nKind: captions\nLanguage: zh\n\nNOTE editor\n$range\n\n" +
            "STYLE\n::cue { color: lime; }\n\nREGION\nid:bottom\n\n"
        val body = "intro\n00:01.100 --> 00:03.900 position:50%\n<v 主持人>向左 --> 向右\n\u00a0\n保留第二句\n$range\n"
        val canonical = notes + body
        assertEquals(canonical, playbackWebVtt(canonical.replace("\n", "\r\n")))
        assertEquals("", playbackWebVtt(""))
        assertEquals(range, playbackWebVtt(range))
        assertEquals("WEBVTT2\n$range", playbackWebVtt("WEBVTT2\n$range"))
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

    fun lateDialogueAfterLongMetadataIsStillDetected() {
        val notes = "Production note\n".repeat(9_000)
        val vtt = "WEBVTT\n\nNOTE\n" + notes + "00:01.000 --> 00:03.000\n注释\n"
        assertEquals(null, helper.detectFormat(vtt))
        assertEquals("vtt", helper.detectFormat(vtt + "\n00:01.000 --> 00:03.000\n对白"))
        val ass = "[Script Info]\n[Events]\n" +
            "Comment: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,note\n".repeat(3_000)
        assertEquals(null, helper.detectFormat(ass))
        assertEquals("ass", helper.detectFormat(ass + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,对白"))
    }

    fun bomlessUtf16WithLongChineseTextUsesCueByteOrder() = runBlocking {
        val notes = "音乐歌词翻译测试".repeat(420)
        val time = "00:00:01,000 --> 00:00:03,000"
        val samples = mapOf(
            "ass" to "[Script Info]\n;$notes\n[Events]\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,早上好",
            "vtt" to "WEBVTT\n\nNOTE\n$notes\n\n00:01.000 --> 00:03.000\n早上好",
            "srt" to "1\n$time\n$notes\n\n2\n00:00:04,000 --> 00:00:05,000\n早上好",
        )
        for (cs in listOf(Charsets.UTF_16BE, Charsets.UTF_16LE)) {
            for ((format, text) in samples) {
                val bytes = text.toByteArray(cs)
                val source = helper.readSource(bytes.inputStream(), "test.$format", false)
                val draft = SubtitleDraft(SubtitleSession(), Uri.EMPTY, source, null, helper)
                val decoded = draft.decode(SubtitleEncoding.AUTO)
                assertEquals(cs, decoded.charset)
                assertEquals(text, decoded.text)
                assertEquals(format, helper.detectFormat(decoded.text))
                if (format != "srt") assertEquals("早上好", subtitlePreview(decoded.text))
                check(source.bytes.contentEquals(bytes))
            }
            val misleading = samples.getValue("vtt").replace(notes, "一".repeat(3000))
            assertEquals(misleading, helper.decode(misleading.toByteArray(cs)))
        }
    }

    fun utf16ClockAloneDoesNotValidateDamagedOrUntimedText() {
        val notes = "音乐歌词翻译测试".repeat(420)
        for (cs in listOf(Charsets.UTF_16BE, Charsets.UTF_16LE)) {
            val text = "WEBVTT\n\nNOTE\n$notes\n00:01.000 --> 00:03.000\n注释\n"
            assertThrows<IOException> { helper.decode(text.toByteArray(cs)) }
            val valid = text + "\n00:01.000 --> 00:03.000\n早上好"
            val bytes = valid.toByteArray(cs)
            assertThrows<IOException> { helper.decode(bytes.copyOf(bytes.size - 1)) }
            assertThrows<IOException> { helper.decode(bytes, Charsets.UTF_8) }
            assertThrows<IOException> { helper.decode((valid + "\u0000").toByteArray(cs)) }
        }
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
            val sample = cue(if (encoding == SubtitleEncoding.WINDOWS_1252) "ça va ?" else "你好")
            assertEquals(sample, helper.decode(sample.toByteArray(cs), cs))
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

    fun assPreviewSkipsDrawingsWithoutLosingTheNextDialogue() {
        val header = "[Events]\nFormat: Start, End, Text\n"
        val event = "Dialogue: 0:00:01.00,0:00:02.00,"
        val artwork = event + "{\\an7\\pos(30,40)\\p2}m 0 0 l 10 0{\\c&HFF&} 10 20 0 20\n"
        assertEquals("", subtitlePreview(header + artwork))
        val line = event + "{\\pos(1,2)\\pbo5}站台\\hA\\N请上车\n"
        val text = header + artwork.repeat(4) + line + event + "第二行\n" + event + "第三行\n" + event + "第四行"
        assertEquals("站台 A 请上车\n第二行\n第三行", subtitlePreview(text))
    }

    fun assPreviewKeepsTextAroundLongInlineDrawings() {
        val drawing = "{\\p1}m 0 0 " + "l 10 20 ".repeat(500) + "{\\bord2\\p0}"
        val ssa = "Dialogue: Marked=0,0:00:01.00,0:00:03.00,Default,,0,0,0,,"
        val text = ssa + "请从" + drawing + "左侧{\\p3}m 1 2 l 3 4{\\p0\\b1}上车,谢谢"
        assertEquals("请从左侧上车,谢谢", subtitlePreview(text))
        assertEquals("请从左侧上车,谢谢", subtitlePreview(ssa + "{\\clip(" + "m 0 0 l 1 2 ".repeat(80) +
            ")}请从左侧上车,谢谢"))
        assertEquals("m 0 0 l 5 5", subtitlePreview(cue("m 0 0 l 5 5")))
        assertEquals("m 0 0 l 5 5", subtitlePreview(ssa + "m 0 0 l 5 5"))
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

    fun systemPlayerDistinguishesMissingSrtFromDamagedZip() {
        val text = cue("对白").toByteArray()
        val zip = archive("sub/a.ass" to text, "sub/b.vtt" to text)
        assertThrows<MissingSrtInZip> { helper.readSource(zip.inputStream(), "mix.zip", true) }
        assertThrows<IncompleteSubtitleZip> {
            helper.readSource(zip.copyOf(zip.size - 1).inputStream(), "mix.zip", true)
        }
        assertEquals("sub/a.ass", helper.readSource(zip.inputStream(), "mix.zip", false).name)
        val mixed = archive("sub/a.ass" to text, "sub/b.SRT" to text)
        assertEquals("sub/b.SRT", helper.readSource(mixed.inputStream(), "mix.zip", true).name)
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

    fun localZipRequiresTheEndRecordBeforeShowingOrExtractingEpisodes() = runBlocking {
        val output = ByteArrayOutputStream()
        val partial = ZipOutputStream(output).use { zip ->
            zip.setComment("PK\u0005\u0006".padEnd(65_535, 'x'))
            fun add(name: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(cue(name).encodeToByteArray())
                zip.closeEntry()
            }
            add("EP01.srt")
            val firstOnly = output.toByteArray()
            add("EP02.srt")
            firstOnly
        }
        val full = output.toByteArray()
        val wrongCount = full.copyOf().apply { this[size - 65_535 - ZipEntry.ENDHDR + ZipEntry.ENDTOT] = 1 }
        // The first deflated entry ends with a 16-byte descriptor (signature, CRC, sizes).
        val cutInCue = partial.copyOf(partial.size - 22)
        val badCrc = full.copyOf().apply {
            val crc = partial.size - 12
            this[crc] = (this[crc].toInt() xor 1).toByte()
        }
        for (bytes in listOf(cutInCue, partial, badCrc, full.copyOf(full.size - 1), wrongCount)) {
            assertThrows<IncompleteSubtitleZip> { helper.readSource(bytes.inputStream(), "show.zip", false) }
            assertThrows<IncompleteSubtitleZip> { helper.readSource(bytes.inputStream(), "show.srt", true, "EP01.srt") }
        }
        // The comment fills the entire permitted window and starts with another end signature.
        val stream = object : java.io.FilterInputStream(full.inputStream()) {
            override fun markSupported() = false
            override fun read(bytes: ByteArray, off: Int, len: Int) = super.read(bytes, off, minOf(len, 17))
        }
        val second = helper.readSource(stream, "show.zip", true, "EP02.srt")
        assertEquals(listOf("EP01.srt", "EP02.srt"), second.archiveEntries)
        assertEquals("EP02.srt", second.name)
        val dir = Files.createTempDirectory("partial-zip").toFile()
        try {
            val failed = runCatching { helper.extractZip(partial.inputStream(), dir) }
            check(failed.exceptionOrNull() is IncompleteSubtitleZip)
            check(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun appleDoubleEntriesDoNotHideSubtitlesOrGetExtracted() = runBlocking {
        val metadata = byteArrayOf(0, 5, 22, 7, 0, 2, 0, 0)
        val sidecar = "__MACOSX/字幕/._电影.srt"
        val real = "字幕/电影.srt"
        val bytes = cue("片尾").toByteArray(charset("GBK"))
        val zip = archive(sidecar to metadata, real to bytes, "._notes.ass" to metadata)
        for (srtOnly in listOf(false, true)) {
            val selected = helper.readSource(zip.inputStream(), "movie.zip", srtOnly)
            assertEquals(real, selected.name)
            check(bytes.contentEquals(selected.bytes))
            assertThrows<IOException> { helper.readSource(zip.inputStream(), "movie.zip", srtOnly, sidecar) }
        }
        val dir = Files.createTempDirectory("appledouble").toFile()
        try {
            val file = helper.extractZip(zip.inputStream(), dir, charset("GBK")).single()
            assertEquals("电影.srt", file.name)
            assertEquals(cue("片尾"), file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun appleDoubleFilteringKeepsRealDotFilesAndArchiveChecks() {
        val text = cue("你好").encodeToByteArray()
        val metadata = byteArrayOf(0, 5, 22, 7, 0, 2, 0, 0)
        val name = "__MACOSX/._真实字幕.srt"
        val real = archive(name to text)
        assertEquals(name, helper.readSource(real.inputStream(), "real.zip", false).name)
        val only = archive(name to metadata)
        assertThrows<IOException> { helper.readSource(only.inputStream(), "only.zip", false) }
        val unsafe = archive("ok.srt" to text, "../._bad.srt" to metadata)
        assertThrows<IOException> { helper.readSource(unsafe.inputStream(), "bad.zip", false) }
        val many = archive("ok.srt" to text, *Array(128) { "._$it.srt" to metadata })
        assertThrows<IOException> { helper.readSource(many.inputStream(), "many.zip", false) }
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

    fun mislabeledSubtitlesUseTheDetectedPlaybackFormat() {
        val dir = Files.createTempDirectory("bt-subtitle-format").toFile()
        try {
            val srt = "[offset:0]\n\n17.\n  00:00:01,5-->00:00:03,5\n第一句"
            val vtt = "  webvtt\n00:00:01 --> 00:00:03,5\n第二句"
            val ass = "[Events]\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,第三句"
            for (suffix in listOf("SRT", "ass", "ssa", "VTT")) {
                val file = helper.writeConverted("test.$suffix", dir, srt)
                assertEquals("srt", file.extension)
                assertEquals("17\n00:00:01,500 --> 00:00:03,500\n第一句", file.readText())
                val web = helper.writeConverted("test.$suffix", dir, vtt)
                assertEquals("vtt", web.extension)
                assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:03.500\n第二句", web.readText())
                val styled = helper.writeConverted("test.$suffix", dir, ass)
                assertEquals(if (suffix == "ssa") "ssa" else "ass", styled.extension)
                assertEquals(ass, styled.readText())
            }
            // Content probing must neither admit new file types nor block manual correction.
            assertThrows<IllegalArgumentException> { helper.writeConverted("test.txt", dir, srt) }
            val unknown = helper.writeConverted("test.ssa", dir, "未识别")
            assertEquals("ssa", unknown.extension)
            assertEquals("未识别", unknown.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun mislabeledZipEntryKeepsItsOriginalBytesNameAndEncoding() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("bt-subtitle-zip-format").toFile()
        try {
            val path = "字幕/第一集.ass"
            val bytes = "WEBVTT\n00:00:01 --> 00:00:03,5\n你好".toByteArray(charset("GBK"))
            val zip = archive(path to bytes, "字幕/第二集.srt" to cue("再见").encodeToByteArray())
            val session = SubtitleSession()
            val uri = Uri.parse("content://docs/season.zip")
            fun pick() = SubtitleDraft(session, uri,
                helper.readSource(zip.inputStream(), "season.zip", false, path), null, helper)
            val draft = pick()
            val decoded = draft.decode(SubtitleEncoding.GBK)
            val file = session.install(draft, SubtitleEncoding.GBK, decoded, dir, helper) {}
            assertEquals("vtt", file.extension)
            assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:03.500\n你好", file.readText())
            val again = pick()
            check(again.replacing === session.tracks.single())
            assertEquals(path, session.tracks.single().entryName)
            assertEquals(SubtitleEncoding.GBK, again.initialEncoding)
            check(draft.source.bytes.contentEquals(bytes) && again.source.bytes.contentEquals(bytes))
            assertThrows<MissingSrtInZip> {
                helper.readSource(archive(path to bytes).inputStream(), "season.zip", true)
            }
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

    fun zipNamesPreferUtf8AndSupportLegacyChineseWithoutChangingContents() {
        val name = "sub/中文字幕/第01集.srt"
        val payload = cue("等等").toByteArray(charset("Big5"))
        val gbk = charset("GBK")
        val zip = archive("first.srt" to cue("English").toByteArray(), name to payload, names = gbk)
        val selected = helper.readSource(zip.inputStream(), "test.zip", true, name)
        assertEquals(name, selected.name)
        check(payload.contentEquals(selected.bytes))
        assertEquals(cue("等等"), helper.decode(selected.bytes, charset("Big5")))

        val utf8 = archive(name to payload)
        assertEquals(name, helper.readSource(utf8.inputStream(), "test.zip", false).name)
        // Clear the UTF-8 bit in the local header, as some older writers do.
        utf8[7] = (utf8[7].toInt() and 0xF7).toByte()
        assertEquals(name, helper.readSource(utf8.inputStream(), "test.zip", false).name)
    }

    fun zipNamesRejectInvalidUtf8FlagsAndUnsafeTrailingEntries() {
        val data = cue("字幕").toByteArray()
        val gbk = charset("GBK")
        val flagged = archive("中文字幕.srt" to data, names = gbk)
        flagged[7] = (flagged[7].toInt() or 0x08).toByte()
        assertThrows<IOException> { helper.readSource(flagged.inputStream(), "test.zip", false) }
        val unsafe = archive("字幕.srt" to data, "中文/../越界.srt" to data, names = gbk)
        assertThrows<IOException> { helper.readSource(unsafe.inputStream(), "test.zip", false) }
    }

    private fun archive(vararg entries: Pair<String, ByteArray>, names: Charset = Charsets.UTF_8) =
        ByteArrayOutputStream().apply {
            ZipOutputStream(this, names).use { zip ->
                for ((name, bytes) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
}
