package com.btplayer.app.engine.source

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.domain.DownloadedSubtitle
import com.btplayer.app.domain.SubtitleCandidate
import com.btplayer.app.engine.player.SubtitleCharsetHelper
import com.btplayer.app.engine.player.UnsupportedSubtitleArchive
import com.btplayer.app.engine.player.hasZipEnd
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX_SUBTITLE_DOWNLOAD_BYTES = 8 * 1024 * 1024

// Archives have a separate download limit. Single files must also fit the player's decoder.
internal val DownloadedSubtitle.hasSupportedSize: Boolean
    get() {
        val limit = if (file.extension == "zip") MAX_SUBTITLE_DOWNLOAD_BYTES else SubtitleCharsetHelper.MAX_FILE
        return sizeBytes in 1L..limit.toLong()
    }

/** Keep the original encoding for offline replay and manual re-decoding. The player writes its own UTF-8 track. */
internal class SubtitleDownloads(private val helper: SubtitleCharsetHelper) {
    private val saved = Regex("[0-9a-f]{24}-.+\\.(srt|vtt|ass|ssa|zip)")
    private val invalidName = Regex("""[^\p{L}\p{N} ._()\[\]-]+""")

    fun list(directory: File): List<DownloadedSubtitle> {
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return emptyList()
        val folder = File(directory, "online")
        if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return folder.listFiles().orEmpty().mapNotNull { file ->
            if (!saved.matches(file.name) || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return@mapNotNull null
            // Keep damaged downloads visible so the user can remove them.
            DownloadedSubtitle(file, file.length(), file.lastModified())
        }.sortedByDescending { it.modifiedMs }
    }

    // Resolve the file from this video's current downloads, never delete a caller-supplied path.
    fun remove(directory: File, item: DownloadedSubtitle): Boolean {
        val current = list(directory).firstOrNull { it == item } ?: return false
        return Files.deleteIfExists(current.file.toPath())
    }

    // Caller holds the download write lock. Recheck the entire confirmed set before deleting anything.
    fun removeAll(directory: File, confirmed: List<DownloadedSubtitle>): Boolean {
        val current = list(directory)
        if (current.isEmpty() || current.size != confirmed.size || current.toSet() != confirmed.toSet()) return false
        return current.all { Files.deleteIfExists(it.file.toPath()) }
    }

    // Only inspect matching files on an explicit download. Listing and deleting stay metadata-only.
    fun reusable(directory: File, candidate: SubtitleCandidate): File? {
        val prefix = prefix(candidate)
        return list(directory).firstOrNull { it.file.name.startsWith(prefix) && isUsable(it) }?.file
    }

    private fun isUsable(item: DownloadedSubtitle): Boolean {
        if (!item.hasSupportedSize) return false
        return try {
            val bytes = ByteArray(item.sizeBytes.toInt())
            DataInputStream(Files.newInputStream(item.file.toPath(), NOFOLLOW_LINKS)).use {
                it.readFully(bytes)
                if (it.read() != -1) return false
            }
            validate(bytes, item.file.name, null) == item.file.extension
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun prefix(candidate: SubtitleCandidate): String =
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
                val savedFile = Files.move(temp, folder.resolve(name), ATOMIC_MOVE).toFile()
                DiagnosticLog.i("BtSubtitle", "Saved online subtitle format=${name.substringAfterLast('.', "")} bytes=${bytes.size}")
                return savedFile
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    private fun validate(bytes: ByteArray, fileName: String, hint: String?): String {
        fun magic(vararg signature: Int) = bytes.size >= signature.size &&
            signature.indices.all { (bytes[it].toInt() and 255) == signature[it] }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (helper.unsupportedArchiveName(fileName) || helper.unsupportedArchiveHeader(bytes)) {
            DiagnosticLog.w("BtSubtitle", "Rejected subtitle archive ext=$ext bytes=${bytes.size}")
            throw SubtitleProblem(UnsupportedSubtitleArchive.MESSAGE)
        }
        val zipped = magic(80, 75, 3, 4)
        if (zipped && !hasZipEnd(bytes)) throw SubtitleProblem("字幕 ZIP 不完整，请重新下载")
        val source = helper.readSource(bytes.inputStream(), if (zipped) "source.zip" else "source.srt", false)
        val actual = helper.detectFormat(helper.decode(source.bytes))
            ?: run {
                DiagnosticLog.w("BtSubtitle", "Rejected subtitle without valid timing zipped=$zipped bytes=${bytes.size}")
                throw SubtitleProblem("文件中没有可识别的字幕时间轴，请尝试其他结果")
            }
        if (zipped) return "zip"
        return if (actual == "ass" && (ext == "ssa" || hint == "ssa")) "ssa" else actual
    }
}
