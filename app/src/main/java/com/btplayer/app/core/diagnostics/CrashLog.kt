package com.btplayer.app.core.diagnostics

import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap

internal object CrashLog {
    private const val MAX_BYTES = 64 * 1024
    private const val FILE_NAME = "crash.log"

    @Synchronized
    fun append(filesDir: File, failure: Throwable) {
        val file = File(filesDir, FILE_NAME)
        val entry = "${Instant.now()}\n${diagnosticStackTrace(failure)}\n".encodeToByteArray()
        val tail = if (entry.size >= MAX_BYTES) entry else readTail(file) + entry
        var start = (tail.size - MAX_BYTES).coerceAtLeast(0)
        while (start < tail.size && (tail[start].toInt() and 0xc0) == 0x80) start++
        file.writeBytes(tail.copyOfRange(start, tail.size))
    }

    @Synchronized
    fun recentLines(filesDir: File): String = readTail(File(filesDir, FILE_NAME))
        .decodeToString().trimEnd().lines().takeLast(200).joinToString("\n")

    private fun readTail(file: File): ByteArray = try {
        RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            val count = minOf(size, MAX_BYTES.toLong()).toInt()
            input.seek(size - count)
            ByteArray(count).also { input.readFully(it) }
        }
    } catch (failure: FileNotFoundException) {
        if (file.exists()) throw failure
        ByteArray(0)
    }
}

/** Throwable messages can contain request data, including unlabeled credentials. */
internal fun diagnosticStackTrace(failure: Throwable): String = buildString {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    fun appendFailure(error: Throwable, indent: String, label: String) {
        appendLine("$indent$label${error.javaClass.name}")
        if (!seen.add(error)) return
        error.stackTrace.forEach { appendLine("$indent\tat $it") }
        error.suppressed.forEach { appendFailure(it, "$indent\t", "Suppressed: ") }
        error.cause?.let { appendFailure(it, indent, "Caused by: ") }
    }
    appendFailure(failure, "", "")
}
