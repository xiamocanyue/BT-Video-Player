package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.PieceWaitReport
import com.btplayer.app.core.model.PieceWaitResult
import android.util.Log
import com.btplayer.app.core.diagnostics.DiagnosticLog
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull

enum class PieceUse { PLAYBACK, PROBE, PREVIEW, VERIFIED_ONLY }

enum class PieceFailure { UNAVAILABLE, BUDGET, DEADLINE, CANCELLED }

open class PieceUnavailable(message: String, val reason: PieceFailure = PieceFailure.UNAVAILABLE) : IOException(message)

internal fun isReadCancellation(error: Throwable, closing: Boolean = false): Boolean =
    closing || (error is CancellationException && error !is TimeoutCancellationException) ||
        (error is PieceUnavailable && error.reason == PieceFailure.CANCELLED)

internal class PieceReadWait(
    private val fileIndex: Int,
    private val use: PieceUse,
    private val publish: (PieceWaitReport) -> Unit,
    private val log: (Int, String) -> Unit,
    private val nowNs: () -> Long = System::nanoTime,
) {
    private val startedNs = nowNs()
    private var piece: Int? = null

    fun waiting(index: Int) {
        piece = index
        publish(PieceWaitReport(fileIndex, index, elapsedMs(), PieceWaitResult.WAITING))
    }

    fun ready() { piece?.let { finish(it, PieceWaitResult.READY, Log.DEBUG) } }

    suspend fun <T : Any> await(
        timeoutMs: Long, affectedPiece: () -> Int?, closing: () -> Boolean,
        onProbeTimeout: suspend () -> T? = { null },
        read: suspend () -> T,
    ): T {
        try {
            val result = withTimeoutOrNull(timeoutMs) { read() }
                ?: (if (use == PieceUse.PROBE && piece != null && !closing()) onProbeTimeout() else null)
                ?: throw PieceUnavailable("Piece wait timed out", PieceFailure.DEADLINE)
            ready()
            return result
        } catch (error: Exception) {
            failed(affectedPiece(), error, closing())
            throw error
        }
    }

    fun failed(index: Int?, error: Throwable, closing: Boolean) {
        val affected = piece ?: index ?: return
        val (result, level) = when {
            isReadCancellation(error, closing) -> PieceWaitResult.CANCELLED to Log.DEBUG
            error is TimeoutCancellationException ||
                (error is PieceUnavailable && error.reason == PieceFailure.DEADLINE) -> PieceWaitResult.TIMEOUT to Log.WARN
            error is PieceUnavailable && error.reason == PieceFailure.BUDGET -> PieceWaitResult.BUDGET to Log.DEBUG
            else -> PieceWaitResult.MISSING to Log.WARN
        }
        finish(affected, result, level)
    }

    private fun finish(index: Int, result: PieceWaitResult, level: Int) {
        val report = PieceWaitReport(fileIndex, index, elapsedMs(), result)
        publish(report)
        if (result != PieceWaitResult.READY) {
            log(level, "Piece read use=$use piece=$index waitedMs=${report.waitedMs} result=$result")
        }
    }

    private fun elapsedMs() = (nowNs() - startedNs) / 1_000_000
}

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
    private val fileOffset: Long = 0,
    private val pieceLength: Int = 0,
    private val release: (Long) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    internal var indexProbe: Job? = null
    internal fun pieceAt(offset: Long): Int? =
        if (pieceLength > 0) PieceLocation.map(fileOffset, offset, pieceLength).index else null
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            lifetime.cancel()
            release(id)
        }
    }
}

internal data class PieceKey(
    val torrentId: String, val generation: Long, val index: Int, val boundaryFile: Int? = null,
)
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
     *
     * [onWaiting] (V7-37), when given, receives the pending result right after the waiter is created and before it is
     * registered with the coordinator. The caller may complete that result exceptionally to end the wait early: the
     * await then throws that exception exactly as it does for a failure reported by the coordinator or for a timeout
     * path, and the read is always released in the finally block. It is not called for a zero-length EOF read.
     */
    suspend fun withPiece(
        ref: TorrentReadRef,
        localOffset: Long,
        length: Long,
        use: PieceUse = PieceUse.PLAYBACK,
        seekGeneration: Long = 0,
        bitrateBitsPerSecond: Long? = null,
        onWaiting: ((CompletableDeferred<PieceSlice>) -> Unit)? = null,
        onWaitingForUnverifiedPiece: ((Int, CompletableDeferred<PieceSlice>) -> Unit)? = null,
        previewWaitTimeoutMs: Long? = null,
        committedMpvResponse: Boolean = false,
        consume: suspend (PieceSlice) -> Unit,
    ): Int {
        require(localOffset in 0..ref.sizeBytes && length > 0)
        if (localOffset == ref.sizeBytes) return 0
        val waiter = PieceWaiter(ref, use, seekGeneration, bitrateBitsPerSecond, localOffset, length, committedMpvResponse)
        val wait = PieceReadWait(ref.file.fileIndex, use, { report ->
            if (use != PieceUse.VERIFIED_ONLY) coordinator.recordPieceWait(waiter, report)
        }, { level, message ->
            if (use != PieceUse.VERIFIED_ONLY) {
                if (level == Log.WARN) DiagnosticLog.w("BtRange", message) else DiagnosticLog.d("BtRange", message)
            }
        })
        return try {
            val timeLeft = if (use == PieceUse.PREVIEW) {
                val deadline = ref.previewDeadlineNs ?: throw PieceUnavailable("Preview reference required")
                val leftMs = (deadline - System.nanoTime()) / 1_000_000
                if (leftMs <= 0) throw PieceUnavailable("Preview deadline reached", PieceFailure.DEADLINE)
                val cap = previewWaitTimeoutMs?.coerceIn(500L, 25_000L) ?: 25_000L
                minOf(cap, leftMs)
            } else if (use == PieceUse.PLAYBACK) 30_000L else 12_000L
            onWaiting?.invoke(waiter.result)
            val slice = wait.await(
                timeLeft, { ref.pieceAt(localOffset) ?: waiter.pieceIndex }, { !ref.lifetime.isActive },
                onProbeTimeout = { waiter.probeTail?.awaitIfRecent(waiter.result) },
            ) {
                val missingPiece = coordinator.registerRead(waiter)
                if (missingPiece != null && !waiter.result.isCompleted) {
                    wait.waiting(missingPiece)
                    onWaitingForUnverifiedPiece?.invoke(missingPiece, waiter.result)
                }
                waiter.result.await()
            }
            consume(slice)
            slice.length
        } finally {
            withContext(NonCancellable) { coordinator.releaseRead(waiter) }
        }
    }
}

/** One probe only. A slow peer may still hold the last 16 KiB block when the 12 s probe expires. */
internal class ProbeTailProgress {
    private companion object {
        const val MIN_BLOCKS = 512 // 8 MiB at 16 KiB per block
        const val PROGRESS_WINDOW_NS = 4_000_000_000L
        const val MAX_EXTRA_WAIT_MS = 4_000L
    }

    private var previous: Int? = null
    private var reachedTailNs: Long? = null
    @Volatile private var eligibleSinceNs: Long? = null

    // Written by the coordinator from its existing once-per-second partial piece sample.
    fun sample(blocks: Pair<Int, Int>?, availablePeers: Int?, nowNs: Long) {
        val received = blocks?.first
        val total = blocks?.second ?: 0
        val before = previous
        previous = received
        if (received == null || total < MIN_BLOCKS || received != total - 1) {
            reachedTailNs = null
        } else if (before != null && received > before) {
            reachedTailNs = nowNs
        }
        // A repeated 511/512 sample must never refresh the progress timestamp.
        eligibleSinceNs = reachedTailNs?.takeIf { (availablePeers ?: 0) >= 2 }
    }

    fun canExtend(nowNs: Long): Boolean {
        val reached = eligibleSinceNs ?: return false
        return nowNs - reached in 0L..PROGRESS_WINDOW_NS
    }

    suspend fun awaitIfRecent(result: CompletableDeferred<PieceSlice>): PieceSlice? {
        if (!canExtend(System.nanoTime())) return null
        // Keep the same registration, deadline and cancellation signal. Only a verified read can complete it.
        return withTimeoutOrNull(MAX_EXTRA_WAIT_MS) { result.await() }
    }
}

internal class PieceWaiter(
    val ref: TorrentReadRef,
    val use: PieceUse,
    val seekGeneration: Long,
    val bitrate: Long?,
    val localOffset: Long,
    val length: Long,
    val committedMpvResponse: Boolean = false,
) {
    val result = CompletableDeferred<PieceSlice>()
    val probeTail = if (use == PieceUse.PROBE) ProbeTailProgress() else null
    lateinit var key: PieceKey
    lateinit var location: PieceLocation
    val pieceIndex: Int? get() = if (::key.isInitialized) key.index else null
}

/** Coordinator-owned reservations. The alert thread can only take a preallocated destination. */
internal class PiecePool {
    class Slot(val readKey: NativeReadKey, val bytes: ByteArray, val initialUse: PieceUse) {
        val consumers = mutableSetOf<PieceWaiter>()
        var actualSize: Int? = null
        var idleSinceNs = 0L
    }

    // Idle slots are ordered by last release. In-flight and borrowed buffers cannot be evicted.
    private val retained = linkedMapOf<PieceKey, Slot>()
    val slots: Map<PieceKey, Slot> get() = retained
    private val alertTargets = ConcurrentHashMap<NativeReadKey, ByteArray>()

    fun reserve(key: PieceKey, native: NativeReadKey, size: Int, use: PieceUse): Slot? {
        require(key !in retained && size > 0)
        if (size > MAX_BYTES) return null
        if (use == PieceUse.PREVIEW && !canAttachPreview(key)) return null
        val busy = retained.values.filter { it.actualSize == null || it.consumers.isNotEmpty() }
        if (busy.size >= 2 || size > MAX_BYTES - busy.sumOf { it.bytes.size }) return null
        var recycled: ByteArray? = null
        while (retained.size >= 2 || size > MAX_BYTES - retained.values.sumOf { it.bytes.size }) {
            val oldest = retained.entries.first { it.value.actualSize != null && it.value.consumers.isEmpty() }
            // The alert completed and the last borrower has left withPiece. Only expose the next alert's actual size.
            if (oldest.value.bytes.size == size) recycled = oldest.value.bytes
            release(oldest.key, oldest.value)
        }
        val bytes = try {
            recycled ?: ByteArray(size)
        } catch (_: OutOfMemoryError) {
            throw PieceUnavailable("Unable to allocate BT piece buffer ($size bytes)")
        }
        return Slot(native, bytes, use).also {
            retained[key] = it
            // A partial file read must never receive (or replace) an in-flight native buffer.
            if (key.boundaryFile == null) alertTargets[native] = it.bytes
        }
    }

    fun takeAlertTarget(key: NativeReadKey): ByteArray? = alertTargets.remove(key)

    fun canAttachPreview(key: PieceKey): Boolean = slots.none { (other, slot) ->
        other != key && (slot.consumers.any { it.use == PieceUse.PREVIEW } ||
            (slot.actualSize == null && slot.initialUse == PieceUse.PREVIEW))
    }

    fun retainIdle(key: PieceKey, slot: Slot, nowNs: Long = System.nanoTime()) {
        if (slot.consumers.isNotEmpty() || slots[key] !== slot) return
        val size = slot.actualSize ?: return
        release(key, slot)
        if (size > 0) {
            slot.idleSinceNs = nowNs
            retained[key] = slot
        }
    }

    fun trimIdle(backgrounded: Boolean = false, nowNs: Long = System.nanoTime()) {
        for ((key, slot) in retained.toMap()) {
            if (slot.actualSize != null && slot.consumers.isEmpty() &&
                (backgrounded || nowNs - slot.idleSinceNs >= 60_000_000_000L)
            ) release(key, slot)
        }
    }

    fun release(key: PieceKey, slot: Slot) {
        retained.remove(key, slot)
        alertTargets.remove(slot.readKey, slot.bytes)
    }

    private companion object { const val MAX_BYTES = 32 * 1024 * 1024 }
}
