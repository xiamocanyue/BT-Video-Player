package com.btplayer.app.core.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import java.time.Instant

/** App-private, bounded diagnostics. Never pass raw URLs, headers, file names or ticket IDs. */
object DiagnosticLog {
    private const val MAX_BYTES = 64 * 1024
    private const val MAX_EVENTS = 160
    private val events = ArrayDeque<String>()
    private val url = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://|magnet:|www\.)\S+""")
    private val credentials = Regex("""(?i)\b(?:authorization|cookie|set-cookie|bearer|token|password|passkey|api[_-]?key)\b.*""")
    private val opaqueId = Regex("""(?i)\b[0-9a-f]{32,}\b""")
    private val path = Regex("""(?:[a-zA-Z]:\\|/)[^\s"'<>]+""")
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
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                val frames = failure.stackTrace.take(8).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                e("BtCrash", "Uncaught ${errorSummary(failure)} · $frames")
            } finally {
                previous?.uncaughtException(thread, failure)
            }
        }
        i("BtApp", "Process started sdk=${Build.VERSION.SDK_INT}")
    }

    fun i(tag: String, message: String) = record(Log.INFO, tag, message)
    fun w(tag: String, message: String) = record(Log.WARN, tag, message)
    fun e(tag: String, message: String) = record(Log.ERROR, tag, message)

    fun errorSummary(error: Throwable): String {
        val detail = error.message?.let { sanitize(it, 160) }.orEmpty()
        return if (detail.isBlank()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $detail"
    }

    fun report(context: Context): String {
        val exitHistory = historicalExits(context)
        val recent = synchronized(this) { events.toList() }
        val source = recent.filter { "[BtSource]" in it }.joinToString("\n")
        val general = recent.filterNot { "[BtSource]" in it }.joinToString("\n")
        return "近期应用日志\n${general.ifBlank { "暂无记录" }}\n\n源请求\n${source.ifBlank { "暂无记录" }}\n\n系统进程退出记录\n$exitHistory"
    }

    @Synchronized
    private fun record(priority: Int, tag: String, message: String) {
        val safe = sanitize(message, 640)
        Log.println(priority, tag, safe)
        add("${Instant.now()} [${if (priority == Log.ERROR) "E" else if (priority == Log.WARN) "W" else "I"}][$tag] $safe")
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
        if (events.size == MAX_EVENTS) events.removeFirst()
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
