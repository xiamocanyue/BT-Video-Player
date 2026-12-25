package com.btplayer.app.engine.stream

import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.network.NetworkStack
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
import io.ktor.utils.io.ByteReadChannel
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
import kotlinx.coroutines.joinAll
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
    private val responseSlots = Semaphore(MAX_RESPONSES)
    private val ticketsLock = Any()
    private val tickets = mutableMapOf<String, Session>()
    private var server: ServerSocket? = null
    private val online = ConcurrentHashMap<String, OnlineHls>()
    private val onlineSlots = Semaphore(2)

    @OptIn(ExperimentalStdlibApi::class)
    internal suspend fun issueOnlineTicket(
        network: NetworkStack, sourceId: String, url: String, allowedHosts: Set<String>,
    ): OnlineHlsTicket {
        val port = start()
        val session = OnlineHls.open(network, sourceId, url, allowedHosts)
        val token = ByteArray(32).also(random::nextBytes).toHexString()
        online[token] = session
        return OnlineHlsTicket("http://127.0.0.1:$port/hls/$token/index.m3u8") {
            online.remove(token)?.close()
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    suspend fun issueSessionTicket(torrentId: String, fileIndex: Int, playbackSessionId: String): PlaybackTicket {
        val file = TorrentFileRef(torrentId, fileIndex)
        return issue(file, playbackSessionId, previewLimit = null).ticket
    }

    suspend fun acquireStreamTicket(file: TorrentFileRef, playbackSessionId: String = UUID.randomUUID().toString()): PlaybackTicket =
        issueSessionTicket(file.torrentId, file.fileIndex, playbackSessionId)

    internal suspend fun issueMpvTicket(file: TorrentFileRef): PlaybackTicket =
        issue(file, UUID.randomUUID().toString(), previewLimit = null, mpv = true).ticket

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
        mpv: Boolean = false,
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
                tickets[secret] = Session(playbackSessionId, secret, ref, previewLimit != null, mpv)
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

    /** Invalidate old reconnects atomically with detaching their jobs. Keep the torrent reference alive. */
    internal suspend fun nextPlaybackUrl(ticket: PlaybackTicket): String {
        val (epoch, jobs) = synchronized(ticketsLock) {
            val session = tickets.values.firstOrNull { it.id == ticket.playbackSessionId && !it.preview }
                ?: throw IOException("Playback ticket closed")
            session.demand = session.demand.copy(epoch = session.demand.epoch + 1)
            session.staleReconnect = null
            session.lastFailureNs = null
            session.demand.epoch to session.active.keys.toList()
        }
        jobs.forEach { it.cancel() }
        val drained = withTimeoutOrNull(800L) { jobs.joinAll() } != null
        DiagnosticLog.i("BtRange", "Playback epoch=$epoch retired=${jobs.size} drained=$drained")
        return "${ticket.url}/$epoch"
    }

    internal fun recentReadFailure(id: String): Boolean = synchronized(ticketsLock) {
        val session = tickets.values.firstOrNull { it.id == id } ?: return false
        session.lastFailureNs?.let { System.nanoTime() - it <= 15_000_000_000L } == true
    }

    internal fun waitingForPiece(id: String): Boolean = synchronized(ticketsLock) {
        val session = tickets.values.firstOrNull { it.id == id } ?: return false
        session.blockedReads.values.any { it.waiting } ||
            session.committedReads.values.any { !it.result.isCompleted }
    }

    internal data class ActiveBlockedPiece(val piece: Int, val waitedMs: Long)

    internal fun activeBlockedPiece(id: String): ActiveBlockedPiece? = synchronized(ticketsLock) {
        val session = tickets.values.firstOrNull { it.id == id } ?: return null
        val now = System.nanoTime()
        val committed = session.committedReads.values.firstOrNull { !it.result.isCompleted }
        if (committed != null) {
            return ActiveBlockedPiece(committed.piece, ((now - committed.sinceNs) / 1_000_000L).coerceAtLeast(0L))
        }
        val preHeader = session.blockedReads.values.firstOrNull { it.waiting }
        if (preHeader != null) {
            return ActiveBlockedPiece(preHeader.piece, ((now - preHeader.sinceNs) / 1_000_000L).coerceAtLeast(0L))
        }
        null
    }

    private fun recordFailure(session: Session, demand: Demand, reason: String, offset: Long?, slotFull: Boolean = false) {
        synchronized(ticketsLock) {
            val latest = session.demand
            // A timeout on a retained waiter can occur before the first slice in the new generation.
            // Report it to the player's stream retry path just like a timeout on a replacement GET.
            if (!session.preview && ((demand.epoch == latest.epoch && demand.generation == latest.generation) ||
                canContinueSeek(
                    session.seekPiece, session.ref.seekPiece(offset), null, latest.generation,
                    session.latestGetGeneration, sameEpoch = demand.epoch == latest.epoch,
                ))
            ) session.lastFailureNs = System.nanoTime()
        }
        coordinator.recordRangeEvent(session.ref.file.torrentId, readFailure = true, slotFull = slotFull)
        DiagnosticLog.w("BtRange", "$reason epoch=${demand.epoch} generation=${demand.generation} " +
            "offset=$offset preview=${session.preview} busy=${MAX_RESPONSES - responseSlots.availablePermits}")
    }

    /**
     * Publish the generation before mpv seeks. Keep the old response until a replacement GET arrives, except (V7-37)
     * a response that has not sent its header and is still blocked on an unverified piece one second later: mpv's
     * stream thread is stuck waiting for that header and cannot send the replacement GET, so the wait is ended and the
     * response answers 503 (the same path as a piece wait timeout), letting mpv reconnect at the new position.
     * A short seek into the piece already being fetched can reuse that response without issuing another GET.
     */
    @JvmOverloads
    fun updatePlaybackDemand(
        playbackSessionId: String,
        seekGeneration: Long,
        bitrateBitsPerSecond: Long? = null,
        probing: Boolean = false,
        seekOffset: Long? = null,
    ) {
        publishPlaybackDemand(playbackSessionId, seekGeneration, bitrateBitsPerSecond, probing, seekOffset)
    }

    /** Return the missing byte to prioritize if mpv can seek inside an already delivered range. */
    internal fun publishPlaybackDemand(
        playbackSessionId: String, seekGeneration: Long, bitrateBitsPerSecond: Long?, probing: Boolean, seekOffset: Long?,
    ): Long? {
        var retainedOffset: Long? = null
        val watched = synchronized(ticketsLock) {
            val session = tickets.values.firstOrNull { it.id == playbackSessionId } ?: return null
            val previous = session.demand
            require(seekGeneration >= previous.generation)
            session.demand = Demand(seekGeneration, bitrateBitsPerSecond, probing, previous.epoch)
            if (seekGeneration > previous.generation) {
                session.lastFailureNs = null
                session.generationPublishedNs = System.nanoTime()
                session.seekOffset = seekOffset
                // A keyframe can precede the hole even when decoding the requested frame needs
                // the next piece. Cutting the GET in that case turns the hole into a false EOF.
                if (session.mpv && seekOffset != null) {
                    retainedOffset = session.committedReads.entries.firstOrNull { (job, read) ->
                        job.isActive && session.active[job]?.epoch == previous.epoch && !read.result.isCompleted &&
                            deliveredSeekTarget(seekOffset, read.start, read.offset)
                    }?.value?.offset
                }
                session.seekPiece = session.ref.seekPiece(retainedOffset ?: seekOffset)
            }
            session.takeIf { CANCEL_STALE_BLOCKED_READS && !it.preview && seekGeneration > previous.generation }
        }
        if (watched != null) watchStaleBlockedReads(watched, seekGeneration, System.nanoTime())
        return retainedOffset
    }

    internal fun latestGetGeneration(playbackSessionId: String): Long = synchronized(ticketsLock) {
        tickets.values.firstOrNull { it.id == playbackSessionId }?.latestGetGeneration ?: -1L
    }

    internal fun interruptedSeek(id: String, generation: Long): Boolean = synchronized(ticketsLock) {
        val session = tickets.values.firstOrNull { it.id == id && it.mpv } ?: return false
        session.demand.generation == generation &&
            session.staleReconnect?.interruptedSeek(generation, session.latestGetGeneration) == true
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
                session.staleReconnect = StaleReconnect(blocked.offset, generation, System.nanoTime())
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
                    if (!shouldCancelStaleBlockedRead(demand.generation, blocked.sinceNs, generation, publishedNs, now)) continue
                    if (!blocked.stillMissing { coordinator.isReadPieceUnverified(session.ref, it) }) continue
                    // The coordinator lookup suspends. A replacement GET or a newer seek can win that race.
                    val cut = synchronized(ticketsLock) {
                        tickets[session.secret] === session && session.demand.generation == generation &&
                            session.latestGetGeneration < generation && session.seekPiece != blocked.piece &&
                            session.blockedReads[job] === blocked &&
                            blocked.result.completeExceptionally(StaleBlockedReadCut())
                    }
                    if (cut) {
                        coordinator.recordRangeEvent(session.ref.file.torrentId, seekCancelled = true)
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
                    val previewWaitMs = request.headers["X-Bt-Preview-Wait-Ms"]?.toString()?.trim()?.toLongOrNull()
                    Request(request.method, request.uri.toString(), range, keepAlive, hasBody, previewWaitMs)
                } finally {
                    request.release()
                }
                if (!serveRequest(socket, input, output, parsed, writer)) break
            }
            drain(output, writer)
        } finally {
            socket.close()
            output.cancel(null)
            withContext(NonCancellable) { writer.join() }
        }
    }

    private suspend fun serveRequest(
        socket: Socket, input: ByteReadChannel, output: ByteWriteChannel, parsed: Request, writer: Job,
    ): Boolean = coroutineScope {
        if (parsed.hasBody) {
            reply(output, 400, "Request Body Not Supported")
            return@coroutineScope false
        }
        if (parsed.method != HttpMethod.Get && parsed.method != HttpMethod.Head) {
            reply(output, 405, "Method Not Allowed", extras = "Allow: GET, HEAD\r\n")
            return@coroutineScope false
        }
        if (parsed.target.startsWith("/hls/")) {
            serveOnline(parsed, output)
            return@coroutineScope false
        }
        val job = currentCoroutineContext().job
        val path = parsed.target.takeIf { it.startsWith("/bt/") }?.removePrefix("/bt/")
        val ticket = path?.substringBefore('/')
        var rejectedOffset: Long? = null
        val attached = synchronized(ticketsLock) {
            val session = tickets[ticket]
            session?.let {
                val demand = it.demand
                if (!matchesPlaybackPath(path, it.secret, demand.epoch)) return@synchronized null
                if (parsed.method == HttpMethod.Get && !it.preview) {
                    val stale = it.staleReconnect
                    if (stale != null) {
                        val start = (ByteRange.parse(parsed.range, it.ref.sizeBytes) as? ByteRange.Partial)?.first
                        if (stale.rejectIfStale(start, demand.generation, System.nanoTime())) {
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
        // An asynchronous socket write can fail while the next piece is pending. A read-side FIN alone
        // isn't a disconnect: clients can still consume the response after half-closing their request.
        val writerFailure = writer.invokeOnCompletion { cause -> if (cause != null) job.cancel() }
        // Our libmpv client closes abandoned GETs (it never half-closes). Don't keep a 30s
        // piece reservation just because no further data is available for the writer to try.
        // Leave preview and public stream tickets, including half-closed sockets, untouched.
        val disconnect = if (session.mpv && parsed.method == HttpMethod.Get) launch {
            try {
                if (!input.awaitContent(1)) job.cancel()
            } catch (_: IOException) {
                job.cancel()
            }
        } else null
        var admitted = false
        try {
            val reclaimed = parsed.method == HttpMethod.Get && !session.preview && !demand.probing &&
                cancelPreviousResponses(session, demand.generation)
            admitted = responseSlots.tryAcquire()
            if (!admitted && (reclaimed || !session.preview)) {
                withTimeoutOrNull(1_000L) {
                    responseSlots.acquire()
                    admitted = true
                }
            }
            if (!admitted) {
                recordFailure(
                    session, demand, "503 slots",
                    (ByteRange.parse(parsed.range, session.ref.sizeBytes) as? ByteRange.Partial)?.first,
                    slotFull = true,
                )
                reply(output, 503, "Service Unavailable", extras = "Retry-After: 1\r\n")
                return@coroutineScope false
            }
            var ref: TorrentReadRef? = null
            try {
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
            disconnect?.cancel()
            writerFailure.dispose()
            if (admitted) responseSlots.release()
            session.active.remove(job)
            session.blockedReads.remove(job)
            session.endCommittedRead(job)
        }
    }

    private fun cancelPreviousResponses(session: Session, generation: Long): Boolean {
        val stale = session.active.filterValues { it.generation < generation }.keys
        if (stale.isNotEmpty()) coordinator.recordRangeEvent(session.ref.file.torrentId, seekCancelled = true)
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
        val responseStart = offset
        var committed = false
        var readDemand = demand
        var deliveredPiece: Int? = null
        try {
            if (request.method == HttpMethod.Head || remaining == 0L) {
                reply(output, code, reason, length, extra, keepAlive)
                return
            }
            if (use != PieceUse.PREVIEW) coordinator.advanceSeek(ref, demand.generation, offset, use, demand.bitrate)
            val job = currentCoroutineContext().job
            while (remaining > 0) {
                val readingPiece = ref.pieceAt(offset)
                val liveDemand = synchronized(ticketsLock) {
                    val latest = session.demand
                    when {
                        latest.generation == readDemand.generation && latest.epoch == demand.epoch -> latest
                        !session.preview && canContinueSeek(session.seekPiece, readingPiece, deliveredPiece,
                            latest.generation, session.latestGetGeneration, sameEpoch = latest.epoch == demand.epoch,
                            targetDelivered = session.mpv && deliveredSeekTarget(session.seekOffset, responseStart, offset),
                        ) -> latest
                        else -> readDemand
                    }
                }
                val readUse = if (use == PieceUse.PROBE && !liveDemand.probing) PieceUse.PLAYBACK else use
                if (liveDemand.generation > readDemand.generation) {
                    // Rebind only at a slice boundary, after the previous waiter has been released.
                    // Keep the original GET generation in session.active so a replacement can still cancel us.
                    coordinator.advanceSeek(ref, liveDemand.generation, offset, readUse, liveDemand.bitrate)
                    DiagnosticLog.i("BtSeek", "Continued range generation=${liveDemand.generation} offset=$offset")
                }
                readDemand = liveDemand
                val count = coordinator.pieceReader.withPiece(
                    ref, offset, remaining, readUse,
                    liveDemand.generation, liveDemand.bitrate,
                    onWaitingForUnverifiedPiece = { piece, result ->
                        coordinator.recordRangeEvent(session.ref.file.torrentId, localWait = true)
                        if (committed) {
                            session.committedReads[job] = CommittedRead(
                                piece, responseStart, offset, liveDemand.generation, System.nanoTime(), result,
                            )
                            DiagnosticLog.i("BtRange", "Blocked committed read piece=$piece generation=${liveDemand.generation} epoch=${demand.epoch} offset=$offset")
                        } else {
                            session.blockedReads[job] = BlockedRead(piece, result)
                        }
                    },
                    previewWaitTimeoutMs = if (use == PieceUse.PREVIEW) request.previewWaitMs else null,
                    committedMpvResponse = session.mpv && committed,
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
                deliveredPiece = readingPiece
                remaining -= count
                offset += count
            }
        } catch (error: Exception) {
            val closing = !ref.lifetime.isActive || !session.ref.lifetime.isActive || !currentCoroutineContext().job.isActive
            if (error !is StaleBlockedReadCut && isReadCancellation(error, closing)) {
                throw CancellationException("Range response cancelled", error)
            }
            if (!committed && error is PieceUnavailable) {
                recordFailure(session, readDemand, "503 piece=${error.reason}", offset)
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
                recordFailure(session, readDemand, "Partial read closed reason=${error.reason}", offset)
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

    private suspend fun serveOnline(request: Request, output: ByteWriteChannel) {
        val path = request.target.removePrefix("/hls/")
        val session = online[path.substringBefore('/')] ?: return reply(output, 404, "Not Found")
        val name = path.substringAfter('/', "")
        if (!onlineSlots.tryAcquire()) return reply(output, 503, "Busy")
        try {
            val bytes = try {
                session.read(name)
            } catch (_: IOException) {
                return reply(output, 502, "Bad Gateway")
            } ?: return reply(output, 404, "Not Found")
            val size = bytes.size.toLong()
            val get = request.method == HttpMethod.Get
            val range = ByteRange.parse(if (get) request.range else null, size)
            val type = if (name == "index.m3u8") "application/vnd.apple.mpegurl" else "video/mp2t"
            when (range) {
                ByteRange.Unsatisfiable -> return reply(output, 416, "Range Not Satisfiable",
                    extras = "Content-Range: bytes */$size\r\n")
                ByteRange.Full -> reply(output, 200, "OK", size, type = type)
                is ByteRange.Partial -> reply(output, 206, "Partial Content", range.length,
                    extras = "Content-Range: bytes ${range.first}-${range.last}/$size\r\n", type = type)
            }
            if (get) withTimeout(15_000) {
                val part = range as? ByteRange.Partial
                output.writeFully(bytes, startIndex = part?.first?.toInt() ?: 0,
                    endIndex = part?.let { it.last.toInt() + 1 } ?: bytes.size)
            }
        } finally {
            onlineSlots.release()
        }
    }

    private suspend fun reply(
        output: ByteWriteChannel, status: Int, reason: String, length: Long = 0, extras: String = "",
        keepAlive: Boolean = false, flush: Boolean = true, type: String = "application/octet-stream",
    ) {
        withTimeout(5_000) {
            output.writeStringUtf8(
                "HTTP/1.1 $status $reason\r\nConnection: ${if (keepAlive) "keep-alive" else "close"}\r\nAccept-Ranges: bytes\r\n" +
                    "Date: ${HTTP_DATE.format(LocalDateTime.now(ZoneOffset.UTC))}\r\n" +
                    "Cache-Control: no-store\r\nContent-Type: $type\r\n" +
                    "Content-Length: $length\r\n$extras\r\n",
            )
            if (flush) output.flush()
        }
    }

    private data class Request(
        val method: HttpMethod, val target: String, val range: String?, val keepAlive: Boolean, val hasBody: Boolean,
        val previewWaitMs: Long? = null,
    )
    private data class Demand(val generation: Long = 0, val bitrate: Long? = null, val probing: Boolean = true, val epoch: Long = 0)
    private class RangeReadFailed(cause: PieceUnavailable) : IOException(cause)
    private class StaleBlockedReadCut : PieceUnavailable("Superseded blocked range read", PieceFailure.CANCELLED)
    private class StaleCommittedReadCut : PieceUnavailable("Superseded committed range read", PieceFailure.CANCELLED)
    private class CommittedRead(
        val piece: Int, val start: Long, val offset: Long, val generation: Long, val sinceNs: Long,
        val result: CompletableDeferred<PieceSlice>,
    )
    /** V7-37: a response that has not sent its header and waits for a piece; [result] is that wait's pending result. */
    internal class BlockedRead(val piece: Int, val result: CompletableDeferred<PieceSlice>) {
        val sinceNs = System.nanoTime()
        @Volatile private var verified = false
        val waiting: Boolean get() = !verified && !result.isCompleted

        // A verified piece can still be waiting for a free read buffer or a disk read.
        suspend fun stillMissing(isUnverified: suspend (Int) -> Boolean): Boolean {
            if (!waiting) return false
            if (!isUnverified(piece)) verified = true
            return waiting
        }
    }

    private class Session(val id: String, val secret: String, val ref: TorrentReadRef, val preview: Boolean, val mpv: Boolean) {
        val active = ConcurrentHashMap<Job, Demand>()
        /**
         * V7-37: responses that have not sent their header yet and are waiting for a piece (see stream()); ending the
         * wait answers 503 like a timeout. Absent once the header is sent or the piece has arrived.
         */
        val blockedReads = ConcurrentHashMap<Job, BlockedRead>()
        val committedReads = ConcurrentHashMap<Job, CommittedRead>()
        val recovery = OncePerSeekGeneration()
        var generationPublishedNs = 0L
        var seekOffset: Long? = null
        var seekPiece: Int? = null
        var latestGetGeneration = -1L
        var staleReconnect: StaleReconnect? = null
        var demand = Demand()
        var lastFailureNs: Long? = null

        fun shouldRecover(generation: Long, blocked: CommittedRead, ready: Boolean): Boolean =
            demand.generation == generation && shouldRecoverCommittedRead(
                generation, blocked.generation, latestGetGeneration, ready, System.nanoTime() - generationPublishedNs,
                seekPiece, blocked.piece,
                // The waiter may have registered just after demand publication.
                targetDelivered = mpv && deliveredSeekTarget(seekOffset, blocked.start, blocked.offset),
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
        const val MAX_RESPONSES = 4
        // V7-37 [pending device verification]: single switch to restore waiting for the replacement GET only.
        const val CANCEL_STALE_BLOCKED_READS = true
        const val STALE_POLL_MS = 250L
        // Playback piece waits time out after 30 s (PieceReader), so there is nothing left to watch after that.
        const val STALE_WATCH_NS = 35_000_000_000L
        val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
    }
}

internal fun matchesPlaybackPath(path: String?, secret: String, epoch: Long): Boolean =
    path == if (epoch == 0L) secret else "$secret/$epoch"
