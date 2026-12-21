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
