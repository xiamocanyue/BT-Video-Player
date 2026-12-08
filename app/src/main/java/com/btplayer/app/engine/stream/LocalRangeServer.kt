package com.btplayer.app.engine.stream

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.bt.PieceUnavailable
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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

/**
 * Ktor CIO sockets and HTTP parser. Own the accept loop so accepted sockets are bounded
 * before header parsing, and one request owns the socket until its read reference is released.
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

    /** Publish the generation before mpv seeks. Keep the old response until a replacement GET arrives. */
    fun updatePlaybackDemand(
        playbackSessionId: String,
        seekGeneration: Long,
        bitrateBitsPerSecond: Long? = null,
        probing: Boolean = false,
    ) {
        synchronized(ticketsLock) {
            val session = tickets.values.firstOrNull { it.id == playbackSessionId } ?: return
            val previous = session.demand
            require(seekGeneration >= previous.generation)
            session.demand = Demand(seekGeneration, bitrateBitsPerSecond, probing)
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

    private suspend fun serve(socket: Socket) = coroutineScope {
        val input = socket.openReadChannel()
        val request = withTimeout(4_000) { parseRequest(input) } ?: return@coroutineScope
        val parsed = try {
            // This endpoint supplies no representation validators, so If-Range cannot match.
            val range = if (request.headers["If-Range"] == null) request.headers["Range"]?.toString() else null
            Request(request.method, request.uri.toString(), range)
        } finally {
            request.release()
        }
        val output = ByteChannel(autoFlush = false)
        val writer = socket.attachForWriting(output).job
        if (parsed.method != HttpMethod.Get && parsed.method != HttpMethod.Head) {
            reply(output, 405, "Method Not Allowed", extras = "Allow: GET, HEAD\r\n")
            drain(output, writer)
            return@coroutineScope
        }
        val job = currentCoroutineContext().job
        val ticket = parsed.target.takeIf { it.startsWith("/bt/") }?.removePrefix("/bt/")
        val attached = synchronized(ticketsLock) {
            val session = tickets[ticket]
            session?.let { it.demand.also { demand -> it.active[job] = demand } to it }
        }
        if (attached == null) {
            reply(output, 404, "Not Found")
            drain(output, writer)
            return@coroutineScope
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
                drain(output, writer)
                return@coroutineScope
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
                if (use == PieceUse.PLAYBACK && parsed.method == HttpMethod.Get) {
                    coordinator.advanceSeek(ref, demand.generation)
                }
                stream(output, ref, parsed, demand, use)
                drain(output, writer)
            } finally {
                try {
                    socket.close()
                    withContext(NonCancellable) { writer.join() }
                } finally {
                    ref?.close()
                }
            }
        } finally {
            if (admitted) responseSlots.release()
            session.active.remove(job)
        }
    }

    private fun cancelPreviousResponses(session: Session, generation: Long): Boolean {
        val stale = session.active.filterValues { it.generation < generation && !it.probing }.keys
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
        demand: Demand,
        use: PieceUse,
    ) {
        val size = ref.sizeBytes
        // RFC 9110 Range modifies GET; HEAD reports the complete representation's headers.
        val range = ByteRange.parse(if (request.method == HttpMethod.Get) request.range else null, size)
        if (range is ByteRange.Unsatisfiable) {
            reply(output, 416, "Range Not Satisfiable", extras = "Content-Range: bytes */$size\r\n")
            return
        }
        if (use == PieceUse.PREVIEW && request.method == HttpMethod.Get && range !is ByteRange.Partial) {
            reply(output, 400, "Byte Range Required")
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
                reply(output, code, reason, length, extra)
                return
            }
            while (remaining > 0) {
                val count = coordinator.pieceReader.withPiece(
                    ref, offset, remaining, use,
                    demand.generation, demand.bitrate,
                ) { slice ->
                    if (!committed) {
                        committed = true
                        if (use == PieceUse.PREVIEW) {
                            val last = offset + slice.length - 1
                            reply(output, 206, "Partial Content", slice.length.toLong(),
                                "Content-Range: bytes $offset-$last/$size\r\n")
                        } else {
                            reply(output, code, reason, length, extra)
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
            if (!committed && (error is PieceUnavailable || error is TimeoutCancellationException)) {
                DiagnosticLog.w("BtRange", "Range read unavailable use=$use · ${DiagnosticLog.errorSummary(error)}")
                val previewHeader = when {
                    use != PieceUse.PREVIEW -> ""
                    (error as? PieceUnavailable)?.reason == PieceFailure.BUDGET -> "X-Bt-Preview-Result: budget\r\n"
                    error is TimeoutCancellationException -> "X-Bt-Preview-Result: wait\r\n"
                    else -> ""
                }
                reply(output, 503, "Service Unavailable", extras = "Retry-After: 1\r\n$previewHeader")
            } else if (!committed && error !is CancellationException) {
                logServeFailure(error)
                reply(output, 500, "Internal Server Error")
            } else throw error
        }
    }

    private suspend fun writeSlice(output: ByteWriteChannel, slice: PieceSlice) {
        var written = 0
        while (written < slice.length) {
            val chunk = minOf(64 * 1024, slice.length - written)
            val start = slice.offset + written
            withTimeout(12_000L) {
                output.writeFully(slice.bytes, startIndex = start, endIndex = start + chunk)
                output.flush()
            }
            written += chunk
        }
    }

    private fun logServeFailure(error: Throwable) {
        val reset = generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
            .take(8).any {
                it.message?.contains("Broken pipe", ignoreCase = true) == true ||
                    it.message?.contains("Connection reset by peer", ignoreCase = true) == true
            }
        if (reset) DiagnosticLog.i("BtRange", "Client disconnected")
        else DiagnosticLog.w("BtRange", "Serve failed - " + DiagnosticLog.errorSummary(error))
    }

    private suspend fun reply(output: ByteWriteChannel, status: Int, reason: String, length: Long = 0, extras: String = "") {
        withTimeout(5_000) {
            output.writeStringUtf8(
                "HTTP/1.1 $status $reason\r\nConnection: close\r\nAccept-Ranges: bytes\r\n" +
                    "Date: ${HTTP_DATE.format(LocalDateTime.now(ZoneOffset.UTC))}\r\n" +
                    "Cache-Control: no-store\r\nContent-Type: application/octet-stream\r\n" +
                    "Content-Length: $length\r\n$extras\r\n",
            )
            output.flush()
        }
    }

    private data class Request(val method: HttpMethod, val target: String, val range: String?)
    private data class Demand(val generation: Long = 0, val bitrate: Long? = null, val probing: Boolean = true)
    private class Session(val id: String, val secret: String, val ref: TorrentReadRef, val preview: Boolean) {
        val active = ConcurrentHashMap<Job, Demand>()
        var demand = Demand()
        fun close() {
            active.keys.forEach { it.cancel() }
            ref.close()
        }
    }

    private companion object {
        val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
    }
}
