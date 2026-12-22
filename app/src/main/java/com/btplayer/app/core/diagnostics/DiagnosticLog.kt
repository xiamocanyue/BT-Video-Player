package com.btplayer.app.core.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** App-private, bounded diagnostics. Never pass raw URLs, headers, file names or ticket IDs. */
object DiagnosticLog {
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_EVENTS = 2000
    private val exportNameFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
    private val events = ArrayDeque<String>()
    private val url = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://|magnet:|www\.)\S+""")
    private val credentials = Regex("""(?i)\b(?:authorization|cookie|set-cookie|bearer|token|password|passkey|api[_-]?key)\b.*""")
    private val opaqueId = Regex("""(?i)\b[0-9a-f]{32,}\b""")
    private val path = Regex("""(?:[a-zA-Z]:\\|(?<![0-9])/)[^\s"'<>]+""")
    private var disk: AtomicFile? = null

    @Synchronized
    fun install(context: Context) {
        if (disk != null) return
        val file = AtomicFile(File(context.noBackupFilesDir, "logs/diag.log"))
        disk = file
        try {
            file.openRead().bufferedReader().use { reader ->
                reader.lineSequence().forEach { add(sanitize(it, MAX_BYTES)) }
            }
        } catch (_: IOException) {
            // A fresh installation has no persisted log yet.
        }
        i("BtApp", "Process started sdk=${Build.VERSION.SDK_INT}")
    }

    internal fun recordCrash(failure: Throwable) {
        val frames = failure.stackTrace.take(8).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
        e("BtCrash", "Uncaught ${failure.javaClass.name} · $frames")
    }

    fun d(tag: String, message: String) = record(Log.DEBUG, tag, message)
    fun i(tag: String, message: String) = record(Log.INFO, tag, message)
    fun w(tag: String, message: String) = record(Log.WARN, tag, message)
    fun e(tag: String, message: String) = record(Log.ERROR, tag, message)

    fun errorSummary(error: Throwable): String {
        val detail = error.message?.let { sanitize(it, 160) }.orEmpty()
        return if (detail.isBlank()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $detail"
    }

    @Synchronized
    internal fun recentEvents(): List<String> = events.toList()

    fun report(context: Context, maxPerSection: Int = MAX_EVENTS): String {
        val exitHistory = historicalExits(context)
        val recent = recentEvents()
        val subtitles = recent.filter { "[BtSubtitle]" in it }.takeLast(maxPerSection).joinToString("\n")
        val browser = recent.filter { "[BtBrowser]" in it }.takeLast(maxPerSection).joinToString("\n")
        val source = recent.filter { "[BtSource]" in it }.takeLast(maxPerSection).joinToString("\n")
        val general = recent.filterNot { "[BtSource]" in it || "[BtSubtitle]" in it || "[BtBrowser]" in it }
            .takeLast(maxPerSection).joinToString("\n")
        val total = recent.size
        return buildString {
            appendLine("日志留痕：共 $total / $MAX_EVENTS 条（上限 ${MAX_BYTES / 1024} KiB）")
            appendLine()
            appendLine("近期应用日志（BT / 播放 / 预览 / 诊断）")
            appendLine(general.ifBlank { "暂无记录" })
            appendLine()
            appendLine("字幕与字体日志（BtSubtitle）")
            appendLine(subtitles.ifBlank { "暂无记录" })
            appendLine()
            appendLine("内置浏览器日志（BtBrowser）")
            appendLine(browser.ifBlank { "暂无记录" })
            appendLine()
            appendLine("源请求与搜索日志（BtSource）")
            appendLine(source.ifBlank { "暂无记录" })
            appendLine()
            appendLine("系统进程退出记录")
            append(exitHistory)
        }
    }

    fun exportToDownloads(context: Context, fullReport: String): Result<String> = runCatching {
        val fileName = "btplayer-diag-${exportNameFormatter.format(Instant.now())}.txt"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BTPlayer")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建下载目录日志文件")
        try {
            resolver.openOutputStream(uri)?.use { it.write(fullReport.toByteArray(Charsets.UTF_8)) }
                ?: throw IOException("无法写入日志文件")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            }
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
        "Download/BTPlayer/$fileName"
    }

    @Synchronized
    private fun record(priority: Int, tag: String, message: String) {
        val safe = sanitize(message, 640)
        try {
            Log.println(priority, tag, safe)
        } catch (_: RuntimeException) {
            // The Android SDK stub throws on a standalone JVM.
        } catch (_: UnsatisfiedLinkError) {
            // android-all exposes Log.println without its native implementation.
        }
        val level = when (priority) {
            Log.ERROR -> "E"
            Log.WARN -> "W"
            Log.DEBUG -> "D"
            else -> "I"
        }
        add("${Instant.now()} [$level][$tag] $safe")
        val file = disk ?: return
        val last = events.last().plus("\n").toByteArray()
        try {
            if (file.baseFile.exists() && file.baseFile.length() + last.size <= MAX_BYTES) {
                file.baseFile.appendBytes(last)
                return
            }
            val output = file.startWrite()
            try {
                output.write(boundedLog())
                file.finishWrite(output)
            } catch (failure: IOException) {
                file.failWrite(output)
                throw failure
            }
        } catch (_: IOException) {
            // Diagnostics must never interrupt playback or crash handling.
        }
    }

    private fun boundedLog(): ByteArray {
        val newest = events.asReversed().map { "$it\n".toByteArray() }
        var size = 0
        val retained = newest.takeWhile {
            size += it.size
            size <= MAX_BYTES
        }
        val output = java.io.ByteArrayOutputStream()
        retained.asReversed().forEach { output.write(it) }
        return output.toByteArray()
    }

    private fun add(line: String) {
        while (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast(line)
    }

    private fun sanitize(text: String, limit: Int): String = text.lineSequence().take(4).joinToString(" ") {
        path.replace(opaqueId.replace(credentials.replace(url.replace(it, "<URL>"), "<credential>"), "<id>"), "<path>")
    }.take(limit)

    private fun historicalExits(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "系统版本低于 Android 11"
        val manager = context.getSystemService(ActivityManager::class.java) ?: return "系统记录不可用"
        return try {
            manager.getHistoricalProcessExitReasons(context.packageName, 0, 12).joinToString("\n") {
                val reason = when (it.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
                    ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
                    ApplicationExitInfo.REASON_ANR -> "ANR"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "低内存"
                    ApplicationExitInfo.REASON_SIGNALED -> "进程信号"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "用户停止"
                    else -> "原因 ${it.reason}"
                }
                "${Instant.ofEpochMilli(it.timestamp)} · $reason · PID ${it.pid} · 状态 ${it.status}"
            }.ifBlank { "暂无记录" }
        } catch (failure: RuntimeException) {
            "读取系统记录失败（${errorSummary(failure)}）"
        }
    }
}
