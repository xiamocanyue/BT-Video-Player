package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileRef
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

enum class PieceUse { PLAYBACK, PROBE, PREVIEW }

enum class PieceFailure { UNAVAILABLE, BUDGET, DEADLINE }

class PieceUnavailable(message: String, val reason: PieceFailure = PieceFailure.UNAVAILABLE) : IOException(message)

data class PieceLocation(val index: Int, val offset: Int) {
    companion object {
        fun map(fileOffset: Long, localOffset: Long, pieceLength: Int): PieceLocation {
            require(fileOffset >= 0 && localOffset >= 0 && pieceLength > 0)
            val absolute = Math.addExact(fileOffset, localOffset)
            return PieceLocation(Math.toIntExact(absolute / pieceLength), (absolute % pieceLength).toInt())
        }
    }

    fun readLength(requestRemaining: Long, fileRemaining: Long, actualPieceSize: Int): Int {
        val remaining = actualPieceSize - offset
        if (remaining <= 0) throw PieceUnavailable("Piece does not cover requested file offset")
        return minOf(requestRemaining, fileRemaining, remaining.toLong()).toInt()
    }
}

class TorrentReadRef internal constructor(
    val file: TorrentFileRef,
    val sizeBytes: Long,
    internal val id: Long,
    internal val generation: Long,
    internal val lifetime: Job,
    internal val probeBudgetId: Long = id,
    internal val previewDeadlineNs: Long? = null,
    private val release: (Long) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            lifetime.cancel()
            release(id)
        }
    }
}

internal data class PieceKey(val torrentId: String, val generation: Long, val index: Int)
internal data class NativeReadKey(val handleId: Long, val index: Int)

/** A slice is borrowed only for the duration of PieceReader.withPiece. */
class PieceSlice internal constructor(internal val bytes: ByteArray, val offset: Int, val length: Int) {
    fun copyInto(destination: ByteArray, destinationOffset: Int = 0) {
        bytes.copyInto(destination, destinationOffset, offset, offset + length)
    }
}

class PieceReader internal constructor(private val coordinator: TorrentCoordinator) {
    suspend fun acquirePreview(file: TorrentFileRef, onRevoke: () -> Unit = {}): TorrentReadRef =
        coordinator.acquirePreview(file, onRevoke = onRevoke)

    suspend fun previewChargedBytes(ref: TorrentReadRef): Long = coordinator.previewChargedBytes(ref)

    /**
     * Reads at most one verified Piece. A positive request at EOF returns zero.
     * The consumer may suspend while writing the data. Its slot remains reserved until it exits.
     */
    suspend fun withPiece(
        ref: TorrentReadRef,
        localOffset: Long,
        length: Long,
        use: PieceUse = PieceUse.PLAYBACK,
        seekGeneration: Long = 0,
        bitrateBitsPerSecond: Long? = null,
        consume: suspend (PieceSlice) -> Unit,
    ): Int {
        require(localOffset in 0..ref.sizeBytes && length > 0)
        if (localOffset == ref.sizeBytes) return 0
        val waiter = PieceWaiter(ref, use, seekGeneration, bitrateBitsPerSecond, localOffset, length)
        return try {
            val timeLeft = if (use == PieceUse.PREVIEW) {
                val deadline = ref.previewDeadlineNs ?: throw PieceUnavailable("Preview reference required")
                val leftMs = (deadline - System.nanoTime()) / 1_000_000
                if (leftMs <= 0) throw PieceUnavailable("Preview deadline reached", PieceFailure.DEADLINE)
                minOf(25_000, leftMs)
            } else if (use == PieceUse.PLAYBACK) 30_000L else 12_000L
            val slice = withTimeout(timeLeft) {
                coordinator.registerRead(waiter)
                waiter.result.await()
            }
            consume(slice)
            slice.length
        } finally {
            withContext(NonCancellable) { coordinator.releaseRead(waiter) }
        }
    }
}

internal class PieceWaiter(
    val ref: TorrentReadRef,
    val use: PieceUse,
    val seekGeneration: Long,
    val bitrate: Long?,
    val localOffset: Long,
    val length: Long,
) {
    val result = CompletableDeferred<PieceSlice>()
    lateinit var key: PieceKey
    lateinit var location: PieceLocation
}

/** Coordinator-owned reservations. The alert thread can only take a preallocated destination. */
internal class PiecePool {
    class Slot(val readKey: NativeReadKey, val bytes: ByteArray, val initialUse: PieceUse) {
        val consumers = mutableSetOf<PieceWaiter>()
        var actualSize: Int? = null
    }

    val slots = mutableMapOf<PieceKey, Slot>()
    private val alertTargets = ConcurrentHashMap<NativeReadKey, ByteArray>()

    fun reserve(key: PieceKey, native: NativeReadKey, size: Int, use: PieceUse): Slot? {
        if (slots.size == 2 || size > 32 * 1024 * 1024 - slots.values.sumOf { it.bytes.size }) return null
        if (use == PieceUse.PREVIEW && !canAttachPreview(key)) return null
        return Slot(native, ByteArray(size), use).also {
            slots[key] = it
            alertTargets[native] = it.bytes
        }
    }

    fun takeAlertTarget(key: NativeReadKey): ByteArray? = alertTargets.remove(key)

    fun canAttachPreview(key: PieceKey): Boolean = slots.none { (other, slot) ->
        other != key && (slot.consumers.any { it.use == PieceUse.PREVIEW } ||
            (slot.actualSize == null && slot.initialUse == PieceUse.PREVIEW))
    }

    fun release(key: PieceKey, slot: Slot) {
        slots.remove(key, slot)
        alertTargets.remove(slot.readKey, slot.bytes)
    }
}
