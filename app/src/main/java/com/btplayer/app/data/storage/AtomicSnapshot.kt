package com.btplayer.app.data.storage

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** Blocking I/O. Use the app's shared instance from an I/O dispatcher. */
class AtomicSnapshot {
    @Synchronized
    fun write(target: File, bytes: ByteArray, maxBytes: Int, isValid: (ByteArray) -> Boolean) {
        require(maxBytes > 0 && bytes.size <= maxBytes && isValid(bytes))
        val backup = checkedBackup(target)
        val previous = readValid(target, maxBytes, isValid)
        if (previous != null) replace(backup, previous)
        replace(target, bytes)
    }

    @Synchronized
    fun read(target: File, maxBytes: Int, isValid: (ByteArray) -> Boolean): ByteArray? {
        require(maxBytes > 0)
        return readValid(target, maxBytes, isValid) ?: readValid(backupFile(target), maxBytes, isValid)
    }

    internal fun backupFile(target: File) = File(target.parentFile, "${target.name}.bak")

    /** Synchronize both copies before the caller removes files referenced by an older snapshot. */
    @Synchronized
    internal fun checkpoint(target: File, maxBytes: Int, isValid: (ByteArray) -> Boolean): ByteArray? {
        require(maxBytes > 0)
        val backup = checkedBackup(target)
        val current = readValid(target, maxBytes, isValid)
        val previous = readValid(backup, maxBytes, isValid)
        val keep = current ?: previous ?: return null
        if (current == null) replace(target, keep)
        else if (!current.contentEquals(previous)) replace(backup, keep)
        return keep
    }

    private fun checkedBackup(target: File): File {
        val backup = backupFile(target)
        if (Files.isSymbolicLink(target.toPath()) || Files.isSymbolicLink(backup.toPath())) {
            throw IOException("Symbolic link at snapshot path")
        }
        return backup
    }

    private fun readValid(file: File, maxBytes: Int, isValid: (ByteArray) -> Boolean): ByteArray? {
        val path = file.toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size > maxBytes) return@use null
            val bytes = ByteBuffer.allocate(size.toInt())
            while (bytes.hasRemaining()) {
                if (channel.read(bytes) < 0) return@use null
            }
            if (channel.size() == size && isValid(bytes.array())) bytes.array() else null
        }
    }

    private fun replace(target: File, bytes: ByteArray) {
        val path = target.absoluteFile.toPath()
        val temp = Files.createTempFile(path.parent, ".snapshot-", ".tmp")
        try {
            FileChannel.open(temp, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
