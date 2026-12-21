package com.btplayer.app.engine.source

import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Keep the original encoding for offline replay and manual re-decoding. The player writes its own UTF-8 track. */
internal class SubtitleDownloads(private val helper: SubtitleCharsetHelper) {
    private val saved = Regex("[0-9a-f]{24}-.+\\.(srt|vtt|ass|ssa|zip)")
    private val timing = Regex("""\d{1,2}:\d{2}(?::\d{2})?[,.]\d{1,3}\s*-->\s*\d{1,2}:\d{2}""")
    private val invalidName = Regex("""[^\p{L}\p{N} ._()\[\]-]+""")

    fun list(directory: File): List<File> {
        val folder = File(directory, "online")
        if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return folder.listFiles().orEmpty().filter {
            saved.matches(it.name) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && it.length() > 0
        }.sortedByDescending { it.lastModified() }
    }

    fun prefix(candidate: SubtitleCandidate): String =
        sha256Hex((candidate.sourceId + "\n" + candidate.candidateId).encodeToByteArray()).take(24) + "-"

    fun prepare(candidate: SubtitleCandidate, bytes: ByteArray, fileName: String): Pending {
        val format = validate(bytes, fileName, candidate.format)
        val language = candidate.languageCode?.take(12)?.takeUnless { candidate.title.endsWith("-" + it, true) }
        val label = listOfNotNull(candidate.title.take(48), language)
            .joinToString(" ").replace(invalidName, " ").trim(' ', '.').ifBlank { "字幕" }
        return Pending(prefix(candidate) + label + "." + format, bytes)
    }

    class Pending(private val name: String, private val bytes: ByteArray) {
        suspend fun save(directory: File): File {
            currentCoroutineContext().ensureActive()
            val folder = File(directory, "online").toPath()
            Files.createDirectories(folder)
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) throw IOException("Invalid download directory")
            val temp = Files.createTempFile(folder, ".subtitle-", ".part")
            try {
                Files.write(temp, bytes)
                currentCoroutineContext().ensureActive()
                return Files.move(temp, folder.resolve(name), ATOMIC_MOVE).toFile()
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    private fun validate(bytes: ByteArray, fileName: String, hint: String?): String {
        fun magic(vararg signature: Int) = bytes.size >= signature.size &&
            signature.indices.all { (bytes[it].toInt() and 255) == signature[it] }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (magic(82, 97, 114, 33) || magic(55, 122, 188, 175) || ext in setOf("rar", "7z")) {
            throw SubtitleProblem("不支持 RAR 或 7z，请选择单文件或 ZIP")
        }
        val zipped = magic(80, 75, 3, 4)
        val source = helper.readSource(bytes.inputStream(), if (zipped) "source.zip" else "source.srt", false)
        val text = helper.decode(source.bytes).trimStart().take(128 * 1024)
        val actual = when {
            text.startsWith("<") && !text.startsWith("<i>", true) -> null
            text.startsWith("WEBVTT", true) && timing.containsMatchIn(text) -> "vtt"
            text.contains("[Events]", true) && text.contains("Dialogue:", true) ->
                if (ext == "ssa" || hint == "ssa") "ssa" else "ass"
            timing.containsMatchIn(helper.playbackSrt(text)) -> "srt"
            else -> null
        } ?: throw SubtitleProblem("文件中没有可识别的字幕时间轴，请尝试其他结果")
        return if (zipped) "zip" else actual
    }
}
