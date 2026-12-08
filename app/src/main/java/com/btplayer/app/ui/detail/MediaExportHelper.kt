package com.btplayer.app.ui.detail

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException

data class BatchExportResult(
    val exportedCount: Int,
    val failedCount: Int,
    val targetRelativeDir: String,
)

object MediaExportHelper {
    private val unsafeChars = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

    fun sanitizeSegment(raw: String, fallback: String): String {
        val cleaned = raw.trim().replace(unsafeChars, "_").trim('.', ' ')
        return cleaned.take(64).ifBlank { fallback }
    }

    fun exportFileToDownloads(
        context: Context,
        sourceFile: File,
        taskFolderName: String,
        displayName: String = sourceFile.name,
    ): String {
        if (!sourceFile.isFile || !sourceFile.canRead()) {
            throw IOException("本地源文件不存在或不可读")
        }
        val safeFolder = sanitizeSegment(taskFolderName, "Task")
        val safeName = sanitizeSegment(displayName, "file.bin")
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/BTPlayer/$safeFolder/"
        val mime = guessMimeType(safeName)
        writeToMediaStore(
            context = context,
            collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            relativePath = relativePath,
            displayName = safeName,
            mimeType = mime,
            sourceFile = sourceFile,
        )
        return "$relativePath$safeName"
    }

    fun saveImageToGallery(
        context: Context,
        sourceFile: File,
        taskFolderName: String,
        displayName: String = sourceFile.name,
    ): String {
        if (!sourceFile.isFile || !sourceFile.canRead()) {
            throw IOException("图片源文件不存在或不可读")
        }
        val safeFolder = sanitizeSegment(taskFolderName, "Task")
        val safeName = sanitizeSegment(displayName, "image.jpg")
        val relativePath = "${Environment.DIRECTORY_PICTURES}/BTPlayer/$safeFolder/"
        val mime = guessMimeType(safeName).takeIf { it.startsWith("image/") } ?: "image/jpeg"
        writeToMediaStore(
            context = context,
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            relativePath = relativePath,
            displayName = safeName,
            mimeType = mime,
            sourceFile = sourceFile,
        )
        return "$relativePath$safeName"
    }

    fun exportBatchToDownloads(
        context: Context,
        taskFolderName: String,
        files: List<Pair<File, String>>,
    ): BatchExportResult {
        val safeFolder = sanitizeSegment(taskFolderName, "Task")
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/BTPlayer/$safeFolder/"
        var exported = 0
        var failed = 0
        for ((source, name) in files) {
            try {
                exportFileToDownloads(context, source, safeFolder, name)
                exported++
            } catch (_: Exception) {
                failed++
            }
        }
        return BatchExportResult(exported, failed, relativeDir)
    }

    private fun writeToMediaStore(
        context: Context,
        collection: Uri,
        relativePath: String,
        displayName: String,
        mimeType: String,
        sourceFile: File,
    ) {
        val resolver = context.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("系统存储拒绝创建导出文件")
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: throw IOException("无法打开导出文件写入流")
            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, publish, null, null)
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun guessMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts", "m2ts" -> "video/mp2t"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa", "txt", "nfo" -> "text/plain"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }
}
