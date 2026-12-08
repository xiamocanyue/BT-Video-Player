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

class SubtitleCharsetHelper {
    suspend fun convert(
        input: InputStream,
        fileName: String,
        directory: File,
        charset: Charset? = null,
    ): File = withContext(Dispatchers.IO) {
        val ext = extension(fileName)
        require(ext in extensions) { "Unsupported subtitle type" }
        val text = decode(readBounded(input, MAX_FILE), charset)
        val folder = prepareDirectory(directory)
        val output = Files.createTempFile(folder.toPath(), "subtitle-", ".$ext").toFile()
        try {
            output.writeText(text, Charsets.UTF_8)
            output
        } catch (failure: Exception) {
            Files.deleteIfExists(output.toPath())
            throw failure
        }
    }

    /** A successful import returns UTF-8 files in a new, private directory. */
    suspend fun extractZip(
        input: InputStream,
        directory: File,
        charset: Charset? = null,
    ): List<File> = withContext(Dispatchers.IO) {
        val folder = prepareDirectory(directory)
        val staging = Files.createTempDirectory(folder.toPath(), "subtitles-")
        val files = mutableListOf<File>()
        val paths = mutableSetOf<java.nio.file.Path>()
        var total = 0
        try {
            ZipInputStream(CompressedLimit(input)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (paths.size >= MAX_ENTRIES) throw IOException("Too many subtitle archive entries")
                    val name = entry.name.removeSuffix("/")
                    if (name.isEmpty() || name.length > 512 || name.any { it in "\\:\u0000" } ||
                        name.split('/').any { it.isEmpty() || it == "." || it == ".." }
                    ) throw IOException("Unsafe subtitle archive path")
                    val target = staging.resolve(name).normalize()
                    if (!target.startsWith(staging) || !paths.add(target)) throw IOException("Duplicate or unsafe archive path")
                    if (entry.size > MAX_FILE) throw IOException("Subtitle archive entry is too large")
                    val bytes = readBounded(zip, minOf(MAX_FILE, MAX_EXPANDED - total))
                    total += bytes.size
                    if (!entry.isDirectory && extension(name) in extensions) {
                        Files.createDirectories(target.parent)
                        Files.write(target, decode(bytes, charset).toByteArray(Charsets.UTF_8))
                        files.add(target.toFile())
                    }
                    zip.closeEntry()
                }
            }
            if (files.isEmpty()) throw IOException("No supported subtitles in archive")
            files.toList()
        } catch (failure: Exception) {
            staging.toFile().deleteRecursively()
            throw failure
        }
    }

    fun decode(bytes: ByteArray, charset: Charset? = null): String {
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
            return strict(bytes, chosen, skip).also(::checkText)
        }
        utf16WithoutBom(bytes)?.let { return strict(bytes, it).also(::checkText) }
        decodeOrNull(bytes, Charsets.UTF_8)?.let { return it }
        return listOf("GB18030", "GBK", "Big5").mapNotNull { name ->
            decodeOrNull(bytes, Charset.forName(name))
        }.maxByOrNull(::score) ?: throw IOException("Unable to detect subtitle character encoding")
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

    private fun score(value: String): Int = value.sumOf { char ->
        when {
            char in commonChinese -> 4
            char in '\u4e00'..'\u9fff' -> 1
            char in '\ue000'..'\uf8ff' -> -4
            else -> 0
        } as Int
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
        const val MAX_FILE = 4 * 1024 * 1024
        const val MAX_EXPANDED = 16 * 1024 * 1024
        const val MAX_ENTRIES = 128
        val extensions = setOf("srt", "ass", "ssa", "vtt")
        const val commonChinese = "的了一是我不人在有他這这個个她我們们來来時时會会說说沒没嗎吗什麼么看好想要知道對对謝谢你為为上與与能還还"
        fun extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }
}
