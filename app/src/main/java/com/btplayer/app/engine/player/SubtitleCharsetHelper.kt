package com.btplayer.app.engine.player

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class SubtitleEncoding(val label: String) {
    AUTO("自动识别"), UTF8("UTF-8"), GB18030("GB18030"), GBK("GBK"), BIG5("Big5"),
    UTF16LE("UTF-16LE"), UTF16BE("UTF-16BE");

    fun charsetOrNull(): Charset? = if (this == AUTO) null else Charset.forName(label)
}

internal class SubtitleSource(val name: String, val bytes: ByteArray)
internal class DecodedSubtitle(val text: String, val charset: Charset)

// Accept the short mm:ss.fraction form used by some downloads, but not bare clock ranges in dialogue.
private const val SRT_TIME = """(\d{1,3}:[0-5]\d:[0-5]\d|[0-5]\d:[0-5]\d(?=[,.]))(?:[,.](\d{1,3}))?"""
private val srtTimingLine = Regex("""(?m)^[ \t]*$SRT_TIME[ \t]*-->[ \t]*$SRT_TIME([ \t]+.*)?$""")

// libmpv treats ,90 as 90 milliseconds. A decimal fraction of .90 means 900 ms.
private fun normalizeSrtTimes(text: String): String {
    var copied = 0
    var output: StringBuilder? = null
    for (cue in srtTimingLine.findAll(text)) {
        val (start, from, end, to, settings) = cue.destructured
        if (start.length > 5 && end.length > 5 && from.length == 3 && to.length == 3) continue
        val result = output ?: StringBuilder(text.length).also { output = it }
        result.append(text, copied, cue.range.first)
            .append(if (start.length == 5) "00:$start" else start).append(',').append(from.padEnd(3, '0'))
            .append(" --> ")
            .append(if (end.length == 5) "00:$end" else end).append(',').append(to.padEnd(3, '0'))
            .append(settings)
        copied = cue.range.last + 1
    }
    return output?.append(text, copied, text.length)?.toString() ?: text
}

class SubtitleCharsetHelper {
    suspend fun convert(
        input: InputStream,
        fileName: String,
        directory: File,
        charset: Charset? = null,
    ): File = withContext(Dispatchers.IO) {
        writeConverted(fileName, directory, decode(readBounded(input, MAX_FILE), charset))
    }

    internal fun writeConverted(fileName: String, directory: File, text: String): File {
        val ext = extension(fileName)
        require(ext in extensions) { "Unsupported subtitle type" }
        val output = Files.createTempFile(prepareDirectory(directory).toPath(), "subtitle-", ".$ext").toFile()
        try {
            output.writeText(if (ext == "srt") playbackSrt(text) else text, Charsets.UTF_8)
            return output
        } catch (failure: Exception) {
            Files.deleteIfExists(output.toPath())
            throw failure
        }
    }

    // Some online SRTs start with an empty, whole-second cue. It breaks libmpv's format probe.
    internal fun playbackSrt(text: String): String {
        val body = text.replaceFirst(emptyLeadingCue, "")
        val seconds = wholeSeconds.replace(body) { it.groupValues[1] + ",000 --> " + it.groupValues[2] + ",000" }
        val normalized = normalizeSrtTimes(seconds)
        // libmpv may reject an SRT starting directly with a timestamp. Only repair that
        // form, leaving numbered files, markup and the original source bytes untouched.
        val lines = normalized.lineSequence().dropWhile { it.isBlank() }
        val first = lines.firstOrNull() ?: return normalized
        if (!srtTimingLine.matches(first.trim())) return normalized
        return buildString(normalized.length) {
            var number = 0
            var afterBlank = true
            var afterIndex = false
            for (line in lines) {
                if (isNotEmpty()) append('\n')
                if ("-->" in line && srtTimingLine.matches(line.trim())) {
                    number++
                    if (!afterIndex) {
                        if (!afterBlank) append('\n')
                        append(number).append('\n')
                    }
                    append(line.trim())
                } else {
                    append(line)
                }
                // A number in the dialogue, even just before a timestamp, is still text.
                afterIndex = afterBlank && line.trim().toIntOrNull() != null
                afterBlank = line.isBlank()
            }
        }
    }

    /** Keep only the selected entry for preview. Still validate the entire archive before returning it. */
    internal fun readSource(input: InputStream, name: String, srtOnly: Boolean, entryName: String? = null): SubtitleSource {
        fun supported(path: String) = if (srtOnly) extension(path) == "srt" else extension(path) in extensions
        if (!name.endsWith(".zip", true)) {
            require(supported(name)) { "Unsupported subtitle type" }
            return SubtitleSource(name, readBounded(input, MAX_FILE))
        }
        var selected: SubtitleSource? = null
        scanZip(input) { path, bytes ->
            if (selected == null && supported(path) && (entryName == null || entryName == path)) {
                selected = SubtitleSource(path, bytes)
            }
        }
        return selected ?: throw IOException("No supported subtitles in archive")
    }

    /** A successful import returns UTF-8 files in a new, private directory. */
    suspend fun extractZip(
        input: InputStream,
        directory: File,
        charset: Charset? = null,
    ): List<File> = withContext(Dispatchers.IO) {
        val staging = Files.createTempDirectory(prepareDirectory(directory).toPath(), "subtitles-")
        val files = mutableListOf<File>()
        try {
            scanZip(input) { name, bytes ->
                val target = staging.resolve(name).normalize()
                if (!target.startsWith(staging)) throw IOException("Unsafe subtitle archive path")
                Files.createDirectories(target.parent)
                Files.write(target, decode(bytes, charset).toByteArray(Charsets.UTF_8))
                files.add(target.toFile())
            }
            if (files.isEmpty()) throw IOException("No supported subtitles in archive")
            files.toList()
        } catch (failure: Exception) {
            staging.toFile().deleteRecursively()
            throw failure
        }
    }

    private fun scanZip(input: InputStream, consume: (String, ByteArray) -> Unit) {
        val paths = mutableSetOf<java.nio.file.Path>()
        var total = 0
        ZipInputStream(CompressedLimit(input)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (paths.size >= MAX_ENTRIES) throw IOException("Too many subtitle archive entries")
                val name = entry.name.removeSuffix("/")
                if (name.isEmpty() || name.length > 512 || name.any { it in "\\:\u0000" } ||
                    name.split('/').any { it.isEmpty() || it == "." || it == ".." }
                ) throw IOException("Unsafe subtitle archive path")
                val path = java.nio.file.Paths.get(name).normalize()
                if (path.isAbsolute || !paths.add(path)) throw IOException("Duplicate or unsafe archive path")
                if (entry.size > MAX_FILE) throw IOException("Subtitle archive entry is too large")
                val bytes = readBounded(zip, minOf(MAX_FILE, MAX_EXPANDED - total))
                total += bytes.size
                if (!entry.isDirectory && extension(name) in extensions) consume(name, bytes)
                zip.closeEntry()
            }
        }
    }

    fun decode(bytes: ByteArray, charset: Charset? = null): String = decodeWithCharset(bytes, charset).text

    internal fun decodeWithCharset(bytes: ByteArray, charset: Charset? = null): DecodedSubtitle {
        require(bytes.size <= MAX_FILE) { "Subtitle is too large" }
        val bom = when {
            bytes.startsWith(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
            bytes.startsWith(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
            bytes.startsWith(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
            else -> null
        }
        if (charset != null || bom != null) {
            val chosen = charset ?: requireNotNull(bom).first
            val skip = if (bom?.first == chosen) bom.second else 0
            return DecodedSubtitle(strict(bytes, chosen, skip).also(::checkText), chosen)
        }
        utf16WithoutBom(bytes)?.let { return DecodedSubtitle(strict(bytes, it).also(::checkText), it) }
        val utf8 = decodeOrNull(bytes, Charsets.UTF_8)?.let { DecodedSubtitle(it, Charsets.UTF_8) }
        if (utf8 != null && !looksLikeMixedScripts(utf8.text)) return utf8

        // GB18030 covers GBK. Prefer the first candidate on a tie, and keep valid UTF-8 unless
        // a legacy decoding produces convincing Chinese text. Short cues can genuinely be ambiguous.
        var best = utf8
        var bestScore = if (utf8 != null) 3 else Int.MIN_VALUE
        for (name in listOf("GB18030", "Big5")) {
            if (!Charset.isSupported(name)) continue
            val encoding = Charset.forName(name)
            val text = decodeOrNull(bytes, encoding) ?: continue
            val score = score(text)
            if (score > bestScore) {
                bestScore = score
                best = DecodedSubtitle(text, encoding)
            }
        }
        if (best != null) return best
        val gbk = Charset.forName("GBK")
        return DecodedSubtitle(strict(bytes, gbk).also(::checkText), gbk)
    }

    // GBK pairs can form legal two-byte UTF-8. Reconsider UTF-8 only if adjacent letters
    // switch scripts and there is no longer, coherent non-ASCII run or 3/4-byte character.
    private fun looksLikeMixedScripts(text: String): Boolean {
        var previous: Character.UnicodeScript? = null
        var mixed = false
        for (char in text) {
            if (char.code >= 0x800) return false
            if (char.code < 128 || !char.isLetter()) {
                previous = null
                continue
            }
            val script = Character.UnicodeScript.of(char.code)
            if (previous == script) return false
            if (previous != null) mixed = true
            previous = script
        }
        return mixed
    }

    private fun strict(bytes: ByteArray, charset: Charset, skip: Int = 0): String =
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, skip, bytes.size - skip)).toString()

    private fun decodeOrNull(bytes: ByteArray, charset: Charset): String? = try {
        strict(bytes, charset).also(::checkText)
    } catch (_: CharacterCodingException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun checkText(text: String) {
        if (text.any { it == '\u0000' || (it.isISOControl() && it !in "\r\n\t\u000C") }) {
            throw IOException("Invalid subtitle text")
        }
    }

    private fun utf16WithoutBom(bytes: ByteArray): Charset? {
        if (bytes.size < 8 || bytes.size % 2 != 0) return null
        val length = minOf(bytes.size, 4096)
        var even = 0
        var odd = 0
        for (index in 0 until length step 2) {
            if (bytes[index] == 0.toByte()) even++
            if (bytes[index + 1] == 0.toByte()) odd++
        }
        return when {
            even > length / 10 && even > odd * 4 -> Charsets.UTF_16BE
            odd > length / 10 && odd > even * 4 -> Charsets.UTF_16LE
            else -> null
        }
    }

    private fun score(value: String): Int {
        var result = 0
        for (char in value) {
            if (char.code < 128) continue
            result += when {
                char in commonChinese -> 4
                char in "，。！？：、；「」『』（）…" -> 2
                char in '\u4e00'..'\u9fff' -> 1
                char in '\ue000'..'\uf8ff' -> -4
                else -> 0
            }
        }
        return result
    }

    private fun ByteArray.startsWith(vararg expected: Int): Boolean =
        size >= expected.size && expected.indices.all { (this[it].toInt() and 255) == expected[it] }

    private fun prepareDirectory(directory: File): File {
        Files.createDirectories(directory.toPath())
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid subtitle directory")
        return directory.canonicalFile
    }

    private fun readBounded(input: InputStream, max: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return output.toByteArray()
            if (read > max - output.size()) throw IOException("Subtitle data exceeds size limit")
            output.write(buffer, 0, read)
        }
    }

    private class CompressedLimit(input: InputStream) : FilterInputStream(input) {
        private var remaining = MAX_EXPANDED

        override fun read(): Int {
            val result = super.read()
            if (result >= 0 && --remaining < 0) throw IOException("Subtitle archive exceeds size limit")
            return result
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val result = super.read(bytes, offset, minOf(length, remaining + 1))
            if (result > 0) {
                remaining -= result
                if (remaining < 0) throw IOException("Subtitle archive exceeds size limit")
            }
            return result
        }
    }

    private companion object {
        val emptyLeadingCue = Regex("""\A\s*\d+\s*\r?\n\d{1,2}:\d\d:\d\d[ \t]+-->[ \t]+\d{1,2}:\d\d:\d\d[ \t]*\r?\n(?:[ \t]*\r?\n)+(?=\d+[ \t]*\r?\n)""")
        val wholeSeconds = Regex("""(?m)^(\d{1,2}:\d\d:\d\d)[ \t]+-->[ \t]+(\d{1,2}:\d\d:\d\d)(?=[ \t]*$)""")
        const val MAX_FILE = 4 * 1024 * 1024
        const val MAX_EXPANDED = 16 * 1024 * 1024
        const val MAX_ENTRIES = 128
        val extensions = setOf("srt", "ass", "ssa", "vtt")
        val commonChinese = (
            "的了一是我不人在有他這这個个她我們们來来時时會会說说沒没嗎吗什麼么看好想要知道對对謝谢你為为上與与能還还" +
                "都可以就也那到和很只又得把讓让給给過过再等從从去做走回聽听見见叫用找出發发問问要別别怎樣样哪裡里誰谁" +
                "多太真快愛爱家爸妈媽娘母親亲朋友孩子先生小大事心手頭头話话聲声高今明天年日早晚前後后邊边開始开结結束" +
                "啊哦嘿喂哈嗯啦吧呢呀了請请坐站拿找拜託托忙走跟進进些點点希望歡欢迎回安見见帶带當当該该得難难為为着著" +
                "中英文字幕第集影片音樂乐電电视視導导演員员製制作翻譯译時間间下兩两三四五六七八九十百千萬万"
            ).toSet()
        fun extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }
}
