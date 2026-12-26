package com.btplayer.app.engine.player

import com.btplayer.app.core.model.MAX_TEXT_SUBTITLE_BYTES
import com.btplayer.app.core.model.textSubtitleExtensions
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CharsetEncoder
import java.nio.charset.CoderResult
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class MissingSrtInZip : IOException("No SRT subtitles in archive")

internal class UnsupportedSubtitleArchive : IOException(MESSAGE) {
    companion object {
        const val MESSAGE = "不支持 RAR 或 7z，请先解压或改用 ZIP"
    }
}

internal enum class SubtitleEncoding(val label: String) {
    AUTO("自动识别"), UTF8("UTF-8"), GB18030("GB18030"), GBK("GBK"), BIG5("Big5"),
    UTF16LE("UTF-16LE"), UTF16BE("UTF-16BE"), WINDOWS_1252("Windows-1252");

    fun charsetOrNull(): Charset? = if (this == AUTO) null else Charset.forName(label)
}

internal class SubtitleSource(val name: String, val bytes: ByteArray, val archiveEntries: List<String> = emptyList())
internal class DecodedSubtitle(val text: String, val charset: Charset)

// Accept the short mm:ss.fraction form used by some downloads, but not bare clock ranges in dialogue.
private const val SRT_TIME = """(\d{1,3}:[0-5]?\d:[0-5]?\d|[0-5]\d:[0-5]\d(?=[,.]))(?:[,.](\d{1,6}))?"""
private val paddedSrtClock = Regex("""\d{1,3}:\d\d:\d\d""")
// A few editors insert a BOM between concatenated cues. Never match a line break as padding.
internal const val SRT_SPACE = """[\t\p{Zs}\uFEFF\u200B]"""
private const val SRT_EOL = """(?:\r\n?|\n)"""
private const val SRT_INDEX = """$SRT_SPACE*([0-9]+)\.?$SRT_SPACE*($SRT_EOL)"""
private const val SRT_TIMING = """$SRT_SPACE*$SRT_TIME($SRT_SPACE*-->$SRT_SPACE*)$SRT_TIME($SRT_SPACE+.*)?"""
internal val srtTimingLine = Regex("""(?m)^$SRT_TIMING$""")

// Capture an optional index-shaped line. Group 1 is present only at a real
// block boundary, and group 4 preserves any extra line breaks before the clock.
private val srtHeader = Regex(
    """(?m)^(?:(\A|$SRT_SPACE*$SRT_EOL)?$SRT_INDEX([\r\n]*))?$SRT_TIMING$""",
)

private val firstSrtIndex = Regex("""(?m)^$SRT_INDEX$SRT_SPACE*\z""")

// libmpv ends dialogue at a row of ASCII spaces, but can join text across
// a truly empty line. Keep layout inside a cue and fence off untimed notes.
private val srtBreak = Regex("""(?m)^$SRT_SPACE*+($SRT_EOL)(?:$SRT_SPACE*+$SRT_EOL)*+""")
private val emptySrtLine = Regex("""(?m)^$SRT_EOL""")
private val asciiSpaceRow = Regex("""(?m)^ ++$""")

private fun normalizeSrtBreaks(text: String): String = srtBreak.replace(text) { block ->
    val end = block.range.last + 1
    val eol = block.groupValues[1]
    when {
        end == text.length -> block.value
        srtHeader.matchAt(text, end) != null -> eol
        emptySrtLine.containsMatchIn(block.value) -> " $eol$eol"
        else -> asciiSpaceRow.replace(block.value, "\u00A0")
    }
}

private fun isSrtSpace(ch: Char) = ch.isWhitespace() || ch == '\uFEFF' || ch == '\u200B'

internal fun String.isSrtBlank() = all(::isSrtSpace)

private fun srtIndexDigits(line: String): String? =
    line.trim(::isSrtSpace).removeSuffix(".")
        .takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }

// Delay whitespace-only rows until a real separator or the next cue is
// known. One line of lookahead covers numbered cues without buffering a file.
internal fun Sequence<String>.srtLines(keepSpacing: Boolean): Sequence<String> = sequence {
    val lines = this@srtLines.iterator()
    fun readLine() = if (lines.hasNext()) lines.next() else null
    var line = readLine() ?: return@sequence
    var padding = 0
    while (true) {
        val next = readLine()
        if (line.isNotEmpty() && line.isSrtBlank()) {
            padding++
        } else {
            if (padding > 0 && line.isNotEmpty()) {
                if (srtTimingLine.matches(line) ||
                    (next != null && srtIndexDigits(line) != null && srtTimingLine.matches(next))
                ) {
                    yield("")
                } else if (keepSpacing) {
                    repeat(padding) { yield("\u00A0") }
                }
            }
            padding = 0
            yield(line)
        }
        line = next ?: break
    }
}

// Without a separator, a standalone number can be the entire dialogue. Only a
// consecutive number preceded by other text can start the next numbered cue.
internal fun srtSequenceNumber(line: String?, inCue: Boolean, hasText: Boolean, previous: Int?): Int? =
    line?.let(::srtIndexDigits)?.toIntOrNull()?.takeIf { !inCue || (hasText && previous == it - 1) }

// libmpv reads the digits as milliseconds. Normalize decimal fractions to the
// same millisecond boundary for detection, both players and adjacent cues.
private fun srtTimestamp(clock: String, fraction: String): String {
    val fields = clock.split(':')
    val hours = if (fields.size == 3) fields.first().padStart(2, '0') else "00"
    val minutes = fields[fields.lastIndex - 1].padStart(2, '0')
    val seconds = fields.last().padStart(2, '0')
    return "$hours:$minutes:$seconds," + fraction.take(3).padEnd(3, '0')
}

internal fun increasingSrt(line: String): Boolean {
    val (start, from, _, end, to) = srtTimingLine.matchEntire(line)?.destructured ?: return false
    return increasing(srtTimestamp(start, from), srtTimestamp(end, to))
}

private fun normalizeSrtTimes(text: String): String {
    var copied = 0
    var output: StringBuilder? = null
    var previous: Int? = null
    var bodyStart = 0
    var ordinal = 0
    for (cue in srtHeader.findAll(text)) {
        val (blank, index, newline, gap, start, from, arrow, end, to, settings) = cue.destructured
        val packed = index.isNotEmpty() && cue.groups[1] == null
        val hasText = packed && text.substring(bodyStart, cue.range.first).isNotBlank()
        val number = if (gap.isEmpty()) srtSequenceNumber(index, packed, hasText, previous) else null
        ordinal++
        val prefix = when {
            !packed -> blank + index + newline + gap
            number != null -> newline + index + newline
            else -> {
                // libmpv consumes numeric dialogue as a cue index even across a blank
                // line. Preserve the original line and number the following cue instead.
                val dialogue = text.substring(cue.range.first, requireNotNull(cue.groups[3]).range.first)
                dialogue + newline + gap.ifEmpty { newline } + ordinal + newline
            }
        }
        previous = number
        bodyStart = cue.range.last + 1
        // libmpv's SRT probe requires an unindented timestamp and spaces around the arrow.
        val suffix = if (settings.isEmpty() || settings.startsWith(' ')) settings else " " + settings.drop(1)
        if (cue.value.startsWith(prefix + start) && arrow == " --> " && suffix == settings &&
            from.length == 3 && to.length == 3 && paddedSrtClock.matches(start) && paddedSrtClock.matches(end)
        ) continue
        val begin = srtTimestamp(start, from)
        val finish = srtTimestamp(end, to)
        if (!increasing(begin, finish)) continue
        val result = output ?: StringBuilder(text.length).also { output = it }
        result.append(text, copied, cue.range.first)
            .append(prefix).append(begin).append(" --> ").append(finish).append(suffix)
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
        val declared = extension(fileName)
        require(declared in extensions) { "Unsupported subtitle type" }
        // A local file or ZIP entry can be mislabeled. Use the decoded cues for
        // both normalization and the temporary suffix, keeping the source identity.
        val ext = when (val detected = detectFormat(text)) {
            null -> declared
            "ass" -> if (declared == "ssa") "ssa" else "ass"
            else -> detected
        }
        val output = Files.createTempFile(prepareDirectory(directory).toPath(), "subtitle-", ".$ext").toFile()
        try {
            val playback = when (ext) {
                "srt" -> playbackSrt(text)
                "vtt" -> playbackWebVtt(text)
                else -> text
            }
            output.writeText(playback, Charsets.UTF_8)
            return output
        } catch (failure: Exception) {
            Files.deleteIfExists(output.toPath())
            throw failure
        }
    }

    // libmpv probes the start of the file. A title or a tag like [offset:0] before
    // the first cue can cause rejection or selection of a different subtitle format.
    private fun stripSrtPreamble(text: String): String {
        val start = srtTimingLine.find(text)?.groups?.get(1)?.range?.first ?: return text
        if (start == 0) return text
        val prefix = text.substring(0, start)
        val index = firstSrtIndex.find(prefix)?.let { it.groupValues[1] + it.groupValues[2] }.orEmpty()
        // Never discard a possible earlier cue or strip a mislabeled WebVTT/ASS header.
        if (prefix == index || "-->" in prefix || detectFormat(text) != "srt") return text
        return index + text.substring(start)
    }

    // Some online SRTs start with an empty, whole-second cue. It breaks libmpv's format probe.
    internal fun playbackSrt(text: String): String {
        // Leave incomplete ranges and files without any playable dialogue untouched.
        if (!hasTimedCue(text, webVtt = false)) return text
        val body = stripSrtPreamble(text).replaceFirst(emptyLeadingCue, "")
        val seconds = wholeSeconds.replace(body) { it.groupValues[1] + ",000 --> " + it.groupValues[2] + ",000" }
        val normalized = normalizeSrtTimes(normalizeSrtBreaks(seconds))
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

    /** Require subtitle cues before passing automatically discovered files to the player. */
    internal fun detectFormat(decoded: String): String? {
        // The input is already size-limited. A fixed prefix can end inside ASS comments
        // or WebVTT metadata, before the first playable line.
        val text = decoded.trimStart(::isSubtitlePadding)
        return when {
            text.startsWith("<") && !text.startsWith("<i>", true) -> null
            text.startsWith("WEBVTT", true) -> "vtt".takeIf { hasTimedCue(text, webVtt = true) }
            text.contains("[Events]", true) && hasAssDialogue(text) -> "ass"
            hasTimedCue(text, webVtt = false) -> "srt"
            else -> null
        }
    }

    /** Keep only the selected entry for preview. Still validate the entire archive before returning it. */
    internal fun readSource(input: InputStream, name: String, srtOnly: Boolean, entryName: String? = null): SubtitleSource {
        if (unsupportedArchiveName(name)) throw UnsupportedSubtitleArchive()
        // Document providers can return a renamed archive and a non-seekable stream.
        val stream = input.buffered()
        stream.mark(4)
        val header = ByteArray(4) { stream.read().toByte() }
        stream.reset()
        if (unsupportedArchiveHeader(header)) throw UnsupportedSubtitleArchive()
        val zipped = name.endsWith(".zip", true) || header.startsWith(0x50, 0x4b, 0x03, 0x04)
        return readSupportedSource(stream, name, srtOnly, entryName, zipped)
    }

    private fun readSupportedSource(
        input: InputStream, name: String, srtOnly: Boolean, entryName: String?, zipped: Boolean,
    ): SubtitleSource {
        fun supported(path: String) = if (srtOnly) extension(path) == "srt" else extension(path) in extensions
        if (!zipped) {
            require(supported(name)) { "Unsupported subtitle type" }
            return SubtitleSource(name, readBounded(input, MAX_FILE))
        }
        val entries = mutableListOf<String>()
        var first: SubtitleSource? = null
        var selected: SubtitleSource? = null
        scanZip(input) { path, bytes ->
            if (!supported(path)) return@scanZip
            entries += path
            if (selected != null) return@scanZip
            val candidate = SubtitleSource(path, bytes, entries)
            val initial = first
            // Only probe when there is a choice. Never substitute another file for an explicit path.
            when {
                entryName == path -> selected = candidate
                entryName != null -> return@scanZip
                initial == null -> first = candidate
                entries.size == 2 && hasCues(initial.bytes) -> selected = initial
                hasCues(bytes) -> selected = candidate
            }
        }
        // Only report a missing SRT after the whole archive passed validation.
        if (srtOnly && entries.isEmpty()) throw MissingSrtInZip()
        // Keep the first entry available for manual encoding selection if automatic detection failed.
        return selected ?: first ?: throw IOException("No supported subtitles in archive")
    }

    private fun hasCues(bytes: ByteArray): Boolean = try {
        detectFormat(decode(bytes)) != null
    } catch (_: IOException) {
        // This entry failed to decode. Archive-level errors from scanZip must still propagate.
        false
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

    private fun scanZip(input: InputStream, consume: (String, ByteArray) -> Unit) = try {
        val paths = mutableSetOf<java.nio.file.Path>()
        var total = 0
        val archive = SubtitleZipInput(input, MAX_EXPANDED)
        ZipInputStream(archive, ZipNameCharset).use { zip ->
            while (true) {
                val entry = try {
                    zip.nextEntry
                } catch (invalid: IllegalArgumentException) {
                    throw IOException("Invalid subtitle archive entry", invalid)
                } ?: break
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
                // AppleDouble sidecars share the subtitle extension. Count and validate them
                // like all other entries, but never offer their binary metadata as dialogue.
                if (!entry.isDirectory && extension(name) in extensions) {
                    val sidecar = name.substringAfterLast('/').startsWith("._") && bytes.startsWith(0x00, 0x05, 0x16, 0x07)
                    if (!sidecar) consume(name, bytes)
                }
                zip.closeEntry()
            }
            archive.checkEnd(paths.size)
        }
    } catch (failure: EOFException) {
        throw IncompleteSubtitleZip(failure)
    } catch (failure: ZipException) {
        throw IncompleteSubtitleZip(failure)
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
        decodeUtf16WithoutBom(bytes)?.let { return it }
        val utf8 = decodeOrNull(bytes, Charsets.UTF_8)?.let { DecodedSubtitle(it, Charsets.UTF_8) }
        if (utf8 != null && !looksLikeMixedScripts(utf8.text)) return utf8

        if (utf8 == null) decodeEnglishContractions(bytes)?.let { return it }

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
        return try {
            DecodedSubtitle(strict(bytes, gbk).also(::checkText), gbk)
        } catch (failure: CharacterCodingException) {
            // A single-byte charset accepts almost anything. Only fall back after all other
            // decoders fail and a Western letter or punctuation mark touches a Latin word.
            val western = Charset.forName("windows-1252")
            val text = decodeOrNull(bytes, western) ?: throw failure
            if (!hasWesternText(text)) throw failure
            DecodedSubtitle(text, western)
        }
    }

    // Windows-1252 encodes ’ as 0x92. GB18030 can consume the next letter as
    // a trail byte (e.g. Don’t -> Don抰), so the usual decoding fallback never runs.
    private fun decodeEnglishContractions(bytes: ByteArray): DecodedSubtitle? {
        var apostrophes = 0
        for (byte in bytes) {
            if (byte >= 0) continue
            if (byte != 0x92.toByte()) return null
            apostrophes++
        }
        if (apostrophes == 0) return null
        val western = Charset.forName("windows-1252")
        val text = decodeOrNull(bytes, western) ?: return null
        // Require every high byte to be explained by a complete contraction.
        val words = englishContraction.toPattern().matcher(text)
        while (words.find()) apostrophes--
        if (apostrophes != 0) return null
        return DecodedSubtitle(text, western)
    }

    private fun hasWesternText(text: String): Boolean {
        fun Char?.asciiLetter() = this != null && (this in 'a'..'z' || this in 'A'..'Z')
        val punctuation = "‘’“”–—…"
        // A truncated multibyte run after an ASCII word can look like "HelloÄãº".
        // Count isolated accents and smart punctuation, including an accent next to a quote.
        fun Char?.boundary() = this == null || code < 128 || this in punctuation
        return text.indices.any { i ->
            val c = text[i]
            if (c.code < 128 || !(c.isLetter() || c in punctuation)) return@any false
            val before = text.getOrNull(i - 1)
            val after = text.getOrNull(i + 1)
            (before.asciiLetter() && after.boundary()) || (after.asciiLetter() && before.boundary())
        }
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

    private fun decodeUtf16WithoutBom(bytes: ByteArray): DecodedSubtitle? {
        if (bytes.size < 8 || bytes.size % 2 != 0 || 0.toByte() !in bytes) return null
        val guess = utf16FromPrefix(bytes)
        // A Chinese comment or long cue can fill the prefix. Even the low bytes of
        // repeated characters like 一 can look like padding in the opposite order.
        // Look for aligned MM:SS in the bounded input before trusting byte counts.
        val timed = utf16ClockOrder(bytes)
        if (timed != null && timed != guess) {
            val text = decodeOrNull(bytes, timed)
            if (text != null && detectFormat(text) != null) return DecodedSubtitle(text, timed)
        }
        return guess?.let { DecodedSubtitle(strict(bytes, it).also(::checkText), it) }
    }

    private fun utf16ClockOrder(bytes: ByteArray): Charset? {
        fun digit(at: Int, high: Int) = bytes[at + high].toInt() == 0 && bytes[at].toInt() in '0'.code..'9'.code
        fun clock(colon: Int, high: Int) =
            digit(colon - 4, high) && digit(colon - 2, high) && digit(colon + 2, high) && digit(colon + 4, high)

        for (i in 4 until bytes.size - 4 step 2) {
            val a = bytes[i].toInt()
            val b = bytes[i + 1].toInt()
            if (a == ':'.code && b == 0 && clock(i, 1)) return Charsets.UTF_16LE
            if (b == ':'.code && a == 0 && clock(i + 1, -1)) return Charsets.UTF_16BE
        }
        return null
    }

    private fun utf16FromPrefix(bytes: ByteArray): Charset? {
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

    internal fun unsupportedArchiveName(name: String) = name.endsWith(".rar", true) || name.endsWith(".7z", true)

    internal fun unsupportedArchiveHeader(bytes: ByteArray) =
        bytes.startsWith(0x52, 0x61, 0x72, 0x21) || bytes.startsWith(0x37, 0x7a, 0xbc, 0xaf)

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

    // ZipInputStream handles entries flagged as UTF-8 itself. For unflagged names it passes
    // one complete name at a time, so we can retry just that name without reopening the stream.
    private object ZipNameCharset : Charset("x-btplayer-zip-name", emptyArray()) {
        override fun contains(cs: Charset) = cs == this || Charsets.UTF_8.contains(cs)
        override fun canEncode() = false
        override fun newEncoder(): CharsetEncoder = throw UnsupportedOperationException()

        override fun newDecoder(): CharsetDecoder = object : CharsetDecoder(this, 1f, 1f) {
            override fun decodeLoop(input: ByteBuffer, output: CharBuffer): CoderResult {
                val start = input.position()
                val written = output.position()
                val result = Charsets.UTF_8.newDecoder().decode(input, output, true)
                if (!result.isError || !Charset.isSupported("GBK")) return result
                input.position(start)
                output.position(written)
                return Charset.forName("GBK").newDecoder().decode(input, output, true)
            }
        }
    }

    internal companion object {
        private val emptyLeadingCue = Regex("""\A\s*\d+\s*\r?\n\d{1,2}:\d\d:\d\d[ \t]+-->[ \t]+\d{1,2}:\d\d:\d\d[ \t]*\r?\n(?:[ \t]*\r?\n)+(?=\d+[ \t]*\r?\n)""")
        private val wholeSeconds = Regex("""(?m)^(\d{1,2}:\d\d:\d\d)[ \t]+-->[ \t]+(\d{1,2}:\d\d:\d\d)(?=[ \t]*$)""")
        const val MAX_FILE = MAX_TEXT_SUBTITLE_BYTES
        private const val MAX_EXPANDED = 16 * 1024 * 1024
        private const val MAX_ENTRIES = 128
        val extensions = textSubtitleExtensions
        private val commonChinese = (
            "的了一是我不人在有他這这個个她我們们來来時时會会說说沒没嗎吗什麼么看好想要知道對对謝谢你為为上與与能還还" +
                "都可以就也那到和很只又得把讓让給给過过再等從从去做走回聽听見见叫用找出發发問问要別别怎樣样哪裡里誰谁" +
                "多太真快愛爱家爸妈媽娘母親亲朋友孩子先生小大事心手頭头話话聲声高今明天年日早晚前後后邊边開始开结結束" +
                "啊哦嘿喂哈嗯啦吧呢呀了請请坐站拿找拜託托忙走跟進进些點点希望歡欢迎回安見见帶带當当該该得難难為为着著" +
                "中英文字幕第集影片音樂乐電电视視導导演員员製制作翻譯译時間间下兩两三四五六七八九十百千萬万"
            ).toSet()
        private val englishContraction = Regex(
            """\b(?:I’m|(?:you|we|they)’re|(?:I|you|he|she|it|we|they|that|there|who|what)’(?:d|ll)|""" +
                """(?:it|he|she|that|there|here|who|what|where|when|why|how|let)’s|""" +
                """(?:I|you|we|they|could|should|would|might|must)’ve|""" +
                """(?:ai|are|ca|could|did|does|do|had|has|have|is|must|need|should|was|were|wo|would)n’t)\b""",
            RegexOption.IGNORE_CASE,
        )
        private fun extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }
}
