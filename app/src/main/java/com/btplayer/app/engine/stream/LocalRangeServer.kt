package com.btplayer.app.engine.stream

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.bt.PieceUnavailable
import com.btplayer.app.engine.bt.isReadCancellation
import com.btplayer.app.engine.bt.PieceFailure
import com.btplayer.app.engine.bt.PieceSlice
import com.btplayer.app.engine.bt.PieceUse
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.TorrentReadRef
import io.ktor.http.HttpMethod
import io.ktor.http.cio.parseRequest
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

class PlaybackTicket internal constructor(
    val playbackSessionId: String,
    val url: String,
) {
    override fun toString(): String = "PlaybackTicket"
}

internal class PreviewTicket(val ticket: PlaybackTicket, val ref: TorrentReadRef)

internal const val STALE_BLOCKED_READ_GRACE_NS = 1_000_000_000L

/**
 * V7-37: should the wait of an older seek generation's response be ended (it then answers 503, the same path as a
 * piece wait timeout) because it is blocked on an unverified piece before sending its header? [waitingSinceNs] is when
 * that wait began, or null when there is nothing to end (the response already sent its header, or is writing cached
 * data to the socket). The wait only counts from the later of its start and [newGenerationPublishedNs], so a stale
 * response always gets [graceNs] after the new generation appears. Responses that already sent their header are left
 * to the replacement GET (cancelPreviousResponses): closing them mid-body makes ffmpeg reconnect at the old offset.
 */
internal fun shouldCancelStaleBlockedRead(
    responseGeneration: Long,
    waitingSinceNs: Long?,
    newGeneration: Long,
    newGenerationPublishedNs: Long,
    nowNs: Long,
    graceNs: Long = STALE_BLOCKED_READ_GRACE_NS,
): Boolean {
    if (responseGeneration >= newGeneration || waitingSinceNs == null) return false
    return nowNs - maxOf(waitingSinceNs, newGenerationPublishedNs) >= graceNs
}

/**
 * Ktor CIO sockets and HTTP parser. Own the accept loop so accepted sockets are bounded
 * before header parsing. Each request borrows a reference until its response is written.
 */
class LocalRangeServer internal constructor(
    private val scope: CoroutineScope,
    private val coordinator: TorrentCoordinator,
) {
    private val random = SecureRandom()
    private val startup = Mutex()
    private val connectionSlots = Semaphore(16)
    private val responseSlots = Semaphore(4)
    private val ticketsLock = Any()
    private val tickets = mutableMapOf<String, Session>()
    private var server: ServerSocket? = null

    @OptIn(ExperimentalStdlibApi::class)
    suspend fun issueSessionTicket(torrentId: String, fileIndex: Int, playbackSessionId: String): PlaybackTicket {
        val file = TorrentFileRef(torrentId, fileIndex)
        return issue(file, playbackSessionId, previewLimit = null).ticket
    }

    suspend fun acquireStreamTicket(file: TorrentFileRef, playbackSessionId: String = UUID.randomUUID().toString()): PlaybackTicket =
        issueSessionTicket(file.torrentId, file.fileIndex, playbackSessionId)

    internal suspend fun openPreviewTicket(
        file: TorrentFileRef,
        limitBytes: Long?,
        timeoutMs: Long,
        cancelled: () -> Unit,
    ): PreviewTicket = issue(file, UUID.randomUUID().toString(), limitBytes to timeoutMs, cancelled)

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun issue(
        file: TorrentFileRef,
        playbackSessionId: String,
        previewLimit: Pair<Long?, Long>?,
        onRevoke: () -> Unit = {},
    ): PreviewTicket {
        require(playbackSessionId.isNotBlank())
        val port = start()
        val secret = ByteArray(32).also(random::nextBytes).toHexString()
        val revoke = { revokeSecret(secret); onRevoke() }
        val ref = if (previewLimit == null) coordinator.openPlaybackSession(file, revoke)
        else coordinator.openPreviewSession(file, previewLimit.first, previewLimit.second, revoke)
        try {
            val old = synchronized(ticketsLock) {
                check(ref.lifetime.isActive) { "Torrent is closing" }
                val previous = tickets.values.firstOrNull { it.id == playbackSessionId }
                check(tickets.size < 16 || previous != null) { "Too many playback sessions" }
                if (previous != null) tickets.remove(previous.secret)
                tickets[secret] = Session(playbackSessionId, secret, ref, previewLimit != null)
                previous
            }
            old?.close()
            DiagnosticLog.i("BtRange", "Opened ${if (previewLimit == null) "playback" else "preview"} ticket")
            return PreviewTicket(PlaybackTicket(playbackSessionId, "http://127.0.0.1:$port/bt/$secret"), ref)
        } catch (error: Throwable) {
            ref.close()
            throw error
        }
    }

    fun revokeTicket(playbackSessionId: String) {
        val previous = synchronized(ticketsLock) {
            tickets.values.firstOrNull { it.id == playbackSessionId }?.let { tickets.remove(it.secret) }
        }
        previous?.close()
        if (previous != null) DiagnosticLog.i("BtRange", "Closed ${if (previous.preview) "preview" else "playback"} ticket")
    }

    /**
     * Publish the generation before mpv seeks. Keep the old response until a replacement GET arrives, except (V7-37)
     * a response that has not sent its header and is still blocked on an unverified piece one second later: mpv's
     * stream thread is stuck waiting for that header and cannot send the replacement GET, so the wait is ended and the
     * response answers 503 (the same path as a piece wait timeout), letting mpv reconnect at the new position.
     */
    fun updatePlaybackDemand(
        playbackSessionId: String,
        seekGeneration: Long,
        bitrateBitsPerSecond: Long? = null,
        probing: Boolean = false,
    ) {
        val watched = synchronized(ticketsLock) {
            val session = tickets.values.firstOrNull { it.id == playbackSessionId } ?: return
            val previous = session.demand
            require(seekGeneration >= previous.generation)
            session.demand = Demand(seekGeneration, bitrateBitsPerSecond, probing)
            if (seekGeneration > previous.generation) session.generationPublishedNs = System.nanoTime()
            session.takeIf { CANCEL_STALE_BLOCKED_READS && !it.preview && seekGeneration > previous.generation }
        }
        if (watched != null) watchStaleBlockedReads(watched, seekGeneration, System.nanoTime())
    }

    internal fun latestGetGeneration(playbackSessionId: String): Long = synchronized(ticketsLock) {
        tickets.values.firstOrNull { it.id == playbackSessionId }?.latestGetGeneration ?: -1L
    }

    internal suspend fun recoverCommittedSeek(
        playbackSessionId: String, generation: Long, playbackReady: Boolean, mode: StaleCommittedReadMode,
    ): Boolean {
        if (mode == StaleCommittedReadMode.OFF || playbackReady) return false
        val session = synchronized(ticketsLock) {
            tickets.values.firstOrNull { it.id == playbackSessionId && !it.preview }
        } ?: return false
        val blocked = synchronized(ticketsLock) {
            session.committedReads.values.firstOrNull {
                !it.result.isCompleted && session.shouldRecover(generation, it, playbackReady)
            }
        } ?: return false
        if (!coordinator.isReadPieceUnverified(session.ref, blocked.piece)) return false
        return synchronized(ticketsLock) {
            if (tickets[session.secret] !== session || blocked.result.isCompleted ||
                !session.shouldRecover(generation, blocked, playbackReady) ||
                !session.recovery.claim(generation)
            ) return@synchronized false
            if (mode == StaleCommittedReadMode.CUT) {
                if (!blocked.result.completeExceptionally(StaleCommittedReadCut())) return@synchronized false
                session.staleReconnect = StaleReconnect(blocked.offset, System.nanoTime())
            }
            DiagnosticLog.i("BtSeek", "No new request after 1s generation=$generation")
            true
        }
    }

    /** V7-37: polls outside ticketsLock; stops once a replacement GET, a newer generation or the wait timeout arrives. */
    private fun watchStaleBlockedReads(session: Session, generation: Long, publishedNs: Long) {
        scope.launch(Dispatchers.IO) {
            while (System.nanoTime() - publishedNs < STALE_WATCH_NS) {
                delay(STALE_POLL_MS)
                if (synchronized(ticketsLock) {
                    session.demand.generation != generation || session.latestGetGeneration >= generation
                }) return@launch
                val active = session.active.toMap()
                if (active.values.any { it.generation >= generation }) return@launch
                val stale = active.filterValues { it.generation < generation }
                if (stale.isEmpty()) return@launch
                val now = System.nanoTime()
                for ((job, demand) in stale) {
                    val blocked = session.blockedReads[job] ?: continue
                    // completeExceptionally returns false when the piece already arrived (or the wait already ended):
                    // then the response is left alone, so a slice that is being written is never cut short.
                    if (shouldCancelStaleBlockedRead(demand.generation, blocked.sinceNs, generation, publishedNs, now) &&
                        blocked.result.completeExceptionally(StaleBlockedReadCut())
                    ) {
                        DiagnosticLog.i("BtRange", "Cancelled stale blocked response generation=${demand.generation} → $generation")
                    }
                }
            }
        }
    }

    private fun revokeSecret(secret: String) {
        synchronized(ticketsLock) { tickets.remove(secret) }?.close()
    }

    /** Starts the loopback listener if needed and returns its assigned port. */
    suspend fun start(): Int = startup.withLock {
        server?.let { return@withLock (it.localAddress as InetSocketAddress).port }
        val selector = SelectorManager(Dispatchers.IO)
        val socket = try {
            aSocket(selector).tcp().bind("127.0.0.1", 0)
        } catch (failure: Throwable) {
            selector.close()
            throw failure
        }
        server = socket
        DiagnosticLog.i("BtRange", "Loopback listener started")
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val connection = socket.accept()
                    if (!connectionSlots.tryAcquire()) {
                        connection.close()
                        continue
                    }
                    launch {
                        try {
                            serve(connection)
                        } catch (cancelled: CancellationException) {
                            if (cancelled is TimeoutCancellationException) logServeFailure(cancelled)
                            throw cancelled
                        } catch (error: Exception) {
                            logServeFailure(error)
                        } catch (error: LinkageError) {
                            logServeFailure(error)
                        } finally {
                            connection.close()
                            connectionSlots.release()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                DiagnosticLog.w("BtRange", "Listener stopped · ${DiagnosticLog.errorSummary(failure)}")
                // The next ticket request can restart the listener.
            } finally {
                socket.close()
                selector.close()
                withContext(NonCancellable) {
                    startup.withLock { if (server === socket) server = null }
                }
            }
        }
        (socket.localAddress as InetSocketAddress).port
    }

    private suspend fun serve(socket: Socket) {
        val input = socket.openReadChannel()
        val output = ByteChannel(autoFlush = false)
        val writer = socket.attachForWriting(output).job
        try {
            while (true) {
                val request = withTimeoutOrNull(4_000) { parseRequest(input) } ?: break
                val parsed = try {
                    // We don't consume request bodies or provide validators for If-Range.
                    val range = if (request.headers["If-Range"] == null) request.headers["Range"]?.toString() else null
                    val keepAlive = request.version.toString() == "HTTP/1.1" &&
                        request.headers.getAll("Connection").none { header ->
                            header.split(',').any { it.trim().equals("close", ignoreCase = true) }
                        }
                    val hasBody = request.headers["Transfer-Encoding"] != null ||
                        request.headers.getAll("Content-Length").any { it.toString().trim() != "0" }
                    Request(request.method, request.uri.toString(), range, keepAlive, hasBody)
                } finally {
                    request.release()
                }
                if (!serveRequest(socket, output, parsed)) break
            }
            drain(output, writer)
        } finally {
            socket.close()
            output.cancel(null)
            withContext(NonCancellable) { writer.join() }
        }
    }

    private suspend fun serveRequest(socket: Socket, output: ByteWriteChannel, parsed: Request): Boolean = coroutineScope {
        if (parsed.hasBody) {
            reply(output, 400, "Request Body Not Supported")
            return@coroutineScope false
        }
        if (parsed.method != HttpMethod.Get && parsed.method != HttpMethod.Head) {
            reply(output, 405, "Method Not Allowed", extras = "Allow: GET, HEAD\r\n")
            return@coroutineScope false
        }
        val job = currentCoroutineContext().job
        val ticket = parsed.target.takeIf { it.startsWith("/bt/") }?.removePrefix("/bt/")
        var rejectedOffset: Long? = null
        val attached = synchronized(ticketsLock) {
            val session = tickets[ticket]
            session?.let {
                val demand = it.demand
                if (parsed.method == HttpMethod.Get && !it.preview) {
                    val stale = it.staleReconnect
                    if (stale != null) {
                        val start = (ByteRange.parse(parsed.range, it.ref.sizeBytes) as? ByteRange.Partial)?.first
                        if (stale.matches(start, System.nanoTime())) {
                            rejectedOffset = start
                            return@synchronized null
                        }
                    }
                    it.latestGetGeneration = demand.generation
                }
                it.active[job] = demand
                demand to it
            }
        }
        rejectedOffset?.let {
            DiagnosticLog.i("BtRange", "Rejected stale reconnect offset=$it")
            reply(output, 410, "Gone")
            return@coroutineScope false
        }
        if (attached == null) {
            reply(output, 404, "Not Found")
            return@coroutineScope false
        }
        val (demand, session) = attached
        var admitted = false
        try {
            val reclaimed = parsed.method == HttpMethod.Get && !session.preview && !demand.probing &&
                cancelPreviousResponses(session, demand.generation)
            admitted = responseSlots.tryAcquire()
            if (!admitted && reclaimed) {
                withTimeoutOrNull(1_000L) {
                    responseSlots.acquire()
                    admitted = true
                }
            }
            if (!admitted) {
                reply(output, 503, "Service Unavailable", extras = "Retry-After: 1\r\n")
                return@coroutineScope false
            }
            var ref: TorrentReadRef? = null
            try {
                // A peer may close its sending half after the GET and still read the response.
                // Ticket revocation and bounded Piece/writer waits govern response cancellation.
                ref = coordinator.acquireResponseRef(session.ref) {
                    job.cancel()
                    socket.close()
                }
                val use = when {
                    session.preview -> PieceUse.PREVIEW
                    demand.probing -> PieceUse.PROBE
                    else -> PieceUse.PLAYBACK
                }
                val keepAlive = parsed.keepAlive && use != PieceUse.PLAYBACK
                stream(output, ref, parsed, session, demand, use, keepAlive)
                keepAlive
            } catch (error: Exception) {
                if (!isReadCancellation(error, !session.ref.lifetime.isActive || !job.isActive)) throw error
                DiagnosticLog.d("BtRange", "Range response cancelled")
                false
            } finally {
                ref?.close()
            }
        } finally {
            if (admitted) responseSlots.release()
            session.active.remove(job)
            session.blockedReads.remove(job)
            session.endCommittedRead(job)
        }
    }

    private fun cancelPreviousResponses(session: Session, generation: Long): Boolean {
        val stale = session.active.filterValues { it.generation < generation }.keys
        stale.forEach { it.cancel() }
        return stale.isNotEmpty()
    }

    private suspend fun drain(output: ByteChannel, writer: Job) = withTimeout(5_000) {
        output.flushAndClose()
        writer.join()
        output.closedCause?.let { throw it }
    }

    private suspend fun stream(
        output: ByteWriteChannel,
        ref: TorrentReadRef,
        request: Request,
        session: Session,
        demand: Demand,
        use: PieceUse,
        keepAlive: Boolean,
    ) {
        val size = ref.sizeBytes
        // RFC 9110 Range modifies GET; HEAD reports the complete representation's headers.
        val range = ByteRange.parse(if (request.method == HttpMethod.Get) request.range else null, size)
        if (range is ByteRange.Unsatisfiable) {
            reply(output, 416, "Range Not Satisfiable", extras = "Content-Range: bytes */$size\r\n", keepAlive = keepAlive)
            return
        }
        if (use == PieceUse.PREVIEW && request.method == HttpMethod.Get && range !is ByteRange.Partial) {
            reply(output, 400, "Byte Range Required", keepAlive = keepAlive)
            return
        }
        var offset = if (range is ByteRange.Partial) range.first else 0L
        var remaining = if (range is ByteRange.Partial) range.length else size
        val code = if (range is ByteRange.Partial) 206 else 200
        val reason = if (code == 206) "Partial Content" else "OK"
        val extra = if (range is ByteRange.Partial) "Content-Range: bytes ${range.first}-${range.last}/$size\r\n" else ""
        val length = remaining
        var committed = false
        try {
            if (request.method == HttpMethod.Head || remaining == 0L) {
                reply(output, code, reason, length, extra, keepAlive)
                return
            }
            if (use != PieceUse.PREVIEW) coordinator.advanceSeek(ref, demand.generation, offset, use, demand.bitrate)
            val job = currentCoroutineContext().job
            val registerBlocked = { result: CompletableDeferred<PieceSlice> ->
                session.blockedReads[job] = BlockedRead(System.nanoTime(), result)
            }
            while (remaining > 0) {
                val liveDemand = synchronized(ticketsLock) {
                    session.demand.takeIf { it.generation == demand.generation } ?: demand
                }
                val readUse = if (use == PieceUse.PROBE && !liveDemand.probing) PieceUse.PLAYBACK else use
                val onCommittedWait: ((Int, CompletableDeferred<PieceSlice>) -> Unit)? =
                    if (committed && !session.preview) { piece, result ->
                        session.committedReads[job] = CommittedRead(piece, offset, demand.generation, System.nanoTime(), result)
                        DiagnosticLog.i("BtRange", "Blocked committed read piece=$piece generation=${demand.generation}")
                    } else null
                val count = coordinator.pieceReader.withPiece(
                    ref, offset, remaining, readUse,
                    demand.generation, liveDemand.bitrate,
                    onWaiting = if (CANCEL_STALE_BLOCKED_READS && !committed) registerBlocked else null,
                    onWaitingForUnverifiedPiece = onCommittedWait,
                ) { slice ->
                    session.blockedReads.remove(job)
                    session.endCommittedRead(job)
                    if (!committed) {
                        committed = true
                        if (use == PieceUse.PREVIEW) {
                            val last = offset + slice.length - 1
                            reply(output, 206, "Partial Content", slice.length.toLong(),
                                "Content-Range: bytes $offset-$last/$size\r\n", keepAlive, flush = false)
                        } else {
                            reply(output, code, reason, length, extra, keepAlive, flush = false)
                        }
                    }
                    writeSlice(output, slice)
                }
                if (count <= 0) throw PieceUnavailable("Incomplete media response")
                if (use == PieceUse.PREVIEW) return
                remaining -= count
                offset += count
            }
        } catch (error: Exception) {
            val closing = !ref.lifetime.isActive || !session.ref.lifetime.isActive || !currentCoroutineContext().job.isActive
            if (error !is StaleBlockedReadCut && isReadCancellation(error, closing)) {
                throw CancellationException("Range response cancelled", error)
            }
            if (!committed && error is PieceUnavailable) {
                val previewHeader = when {
                    use != PieceUse.PREVIEW -> ""
                    error.reason == PieceFailure.BUDGET -> "X-Bt-Preview-Result: budget\r\n"
                    error.reason == PieceFailure.DEADLINE -> "X-Bt-Preview-Result: wait\r\n"
                    else -> ""
                }
                reply(output, 503, "Service Unavailable", extras = "Retry-After: 1\r\n$previewHeader", keepAlive = keepAlive)
            } else if (!committed && error !is CancellationException) {
                logServeFailure(error)
                reply(output, 500, "Internal Server Error", keepAlive = keepAlive)
            } else if (error is PieceUnavailable) {
                // PieceReader already recorded the piece and elapsed time. Close a partial response.
                throw RangeReadFailed(error)
            } else throw error
        }
    }

    private suspend fun writeSlice(output: ByteWriteChannel, slice: PieceSlice) {
        var written = 0
        while (written < slice.length) {
            val chunk = minOf(256 * 1024, slice.length - written)
            val start = slice.offset + written
            withTimeout(12_000L) {
                output.writeFully(slice.bytes, startIndex = start, endIndex = start + chunk)
            }
            written += chunk
        }
        withTimeout(12_000L) { output.flush() }
    }

    private fun logServeFailure(error: Throwable) {
        if (error is RangeReadFailed) return
        if (isReadCancellation(error)) {
            DiagnosticLog.d("BtRange", "Range response cancelled")
            return
        }
        val reset = generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
            .take(8).any {
                it.message?.contains("Broken pipe", ignoreCase = true) == true ||
                    it.message?.contains("Connection reset by peer", ignoreCase = true) == true
            }
        if (reset) DiagnosticLog.i("BtRange", "Client disconnected")
        else DiagnosticLog.w("BtRange", "Serve failed - " + DiagnosticLog.errorSummary(error))
    }

    private suspend fun reply(
        output: ByteWriteChannel, status: Int, reason: String, length: Long = 0, extras: String = "",
        keepAlive: Boolean = false, flush: Boolean = true,
    ) {
        withTimeout(5_000) {
            output.writeStringUtf8(
                "HTTP/1.1 $status $reason\r\nConnection: ${if (keepAlive) "keep-alive" else "close"}\r\nAccept-Ranges: bytes\r\n" +
                    "Date: ${HTTP_DATE.format(LocalDateTime.now(ZoneOffset.UTC))}\r\n" +
                    "Cache-Control: no-store\r\nContent-Type: application/octet-stream\r\n" +
                    "Content-Length: $length\r\n$extras\r\n",
            )
            if (flush) output.flush()
        }
    }

    private data class Request(
        val method: HttpMethod, val target: String, val range: String?, val keepAlive: Boolean, val hasBody: Boolean,
    )
    private data class Demand(val generation: Long = 0, val bitrate: Long? = null, val probing: Boolean = true)
    private class RangeReadFailed(cause: PieceUnavailable) : IOException(cause)
    private class StaleBlockedReadCut : PieceUnavailable("Superseded blocked range read", PieceFailure.CANCELLED)
    private class StaleCommittedReadCut : PieceUnavailable("Superseded committed range read", PieceFailure.CANCELLED)
    private class CommittedRead(
        val piece: Int, val offset: Long, val generation: Long, val sinceNs: Long,
        val result: CompletableDeferred<PieceSlice>,
    )
    /** V7-37: a response that has not sent its header and waits for a piece; [result] is that wait's pending result. */
    private class BlockedRead(val sinceNs: Long, val result: CompletableDeferred<PieceSlice>)
    private class Session(val id: String, val secret: String, val ref: TorrentReadRef, val preview: Boolean) {
        val active = ConcurrentHashMap<Job, Demand>()
        /**
         * V7-37: responses that have not sent their header yet and are waiting for a piece (see stream()); ending the
         * wait answers 503 like a timeout. Absent once the header is sent or the piece has arrived.
         */
        val blockedReads = ConcurrentHashMap<Job, BlockedRead>()
        val committedReads = ConcurrentHashMap<Job, CommittedRead>()
        val recovery = OncePerSeekGeneration()
        var generationPublishedNs = 0L
        var latestGetGeneration = -1L
        var staleReconnect: StaleReconnect? = null
        var demand = Demand()

        fun shouldRecover(generation: Long, blocked: CommittedRead, ready: Boolean): Boolean =
            demand.generation == generation && shouldRecoverCommittedRead(
                generation, blocked.generation, latestGetGeneration, ready, System.nanoTime() - generationPublishedNs,
            )

        fun endCommittedRead(job: Job) {
            val blocked = committedReads.remove(job) ?: return
            val waitedMs = (System.nanoTime() - blocked.sinceNs) / 1_000_000
            DiagnosticLog.i("BtRange", "Blocked committed read piece=${blocked.piece} generation=${blocked.generation} ended waitedMs=$waitedMs")
        }
        fun close() {
            active.keys.forEach { it.cancel() }
            ref.close()
        }
    }

    private companion object {
        // V7-37 [pending device verification]: single switch to restore waiting for the replacement GET only.
        const val CANCEL_STALE_BLOCKED_READS = true
        const val STALE_POLL_MS = 250L
        // Playback piece waits time out after 30 s (PieceReader), so there is nothing left to watch after that.
        const val STALE_WATCH_NS = 35_000_000_000L
        val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
    }
}
