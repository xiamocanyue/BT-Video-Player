package com.btplayer.app.engine.preview

import android.graphics.Bitmap
import android.net.Uri
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.PreviewEndReason
import com.btplayer.app.core.model.PreviewFrameItem
import com.btplayer.app.core.model.PreviewJobState
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.data.settings.AppSettingsStore
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.PreviewEngineApi
import com.btplayer.app.domain.PreviewState
import com.btplayer.app.engine.bt.PREVIEW_TIMEOUT_MS
import com.btplayer.app.engine.bt.PieceUnavailable
import com.btplayer.app.engine.bt.PreviewBufferState
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.TorrentReadRef
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.stream.PreviewTicket
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

class FramePreviewEngine(
    private val scope: CoroutineScope,
    private val streams: LocalRangeServer,
    private val coordinator: TorrentCoordinator,
    private val storage: StorageManager,
    private val settings: AppSettingsStore,
    private val backendFactory: () -> PreviewBackend = ::PlatformPreviewBackend,
) : PreviewEngineApi {
    private val commands = Mutex()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
    private val mutableState = MutableStateFlow<PreviewState>(PreviewState.Idle)
    override val state = mutableState.asStateFlow()
    private var active: Active? = null

    override suspend fun start(file: TorrentFileRef, relaxBudget: Boolean) = commands.withLock {
        stopActive()
        val work = Active()
        mutableState.value = PreviewState.Running(PreviewJobState(file, unlimitedBudget = relaxBudget))
        work.job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run(file, relaxBudget, work) }
        active = work
        work.job.start()
        Unit
    }

    override suspend fun cancel() = commands.withLock { stopActive() }

    private suspend fun stopActive() {
        val work = active ?: return
        work.job.cancel()
        work.cancelReads()
        work.playbackSessionId?.let(streams::revokeTicket)
        work.job.join()
        // A job cancelled before its body started never reaches run()'s finally, so settle the state here.
        if (!work.started.get()) mutableState.update {
            if (it is PreviewState.Running) PreviewState.Finished(it.job.copy(endReason = PreviewEndReason.CANCELLED)) else it
        }
        active = null
    }

    private suspend fun run(file: TorrentFileRef, relaxBudget: Boolean, work: Active) {
        work.started.set(true)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PREVIEW_TIMEOUT_MS)
        var ticket: PreviewTicket? = null
        var localRef: TorrentReadRef? = null
        var source: RangePreviewDataSource? = null
        var backend: PreviewBackend? = null
        var watchdog: Job? = null
        var reason = PreviewEndReason.PIECE_UNAVAILABLE
        var failure: EngineError? = null
        var stage = "准备"
        var frameError: Exception? = null
        var cacheDirectory: File? = null
        var cacheHit = false
        var extension = ""
        try {
            val unlimited = relaxBudget || coordinator.isPinnedTask(file.torrentId)
            val limit = settings.settings.first().previewBudgetMb.coerceAtLeast(1) * 1024L * 1024
            updateState { it.copy(unlimitedBudget = unlimited, budgetBytesLimit = limit) }
            val (cache, path) = coordinator.previewFileInfo(file)
            cacheDirectory = cache
            extension = path.substringAfterLast('.', "").lowercase()
            val saved = try {
                cacheDirectory?.let(PreviewFrameCache::read)
            } catch (error: IOException) {
                DiagnosticLog.w("BtPreview", "Frame cache read failed · ${DiagnosticLog.errorSummary(error)}")
                null
            }
            if (saved?.complete == true) {
                updateState { it.copy(frames = saved.frames) }
                reason = PreviewEndReason.COMPLETE
                cacheHit = true
                // Rebuild the poster if it was cleared while the frame cache survived.
                try {
                    coordinator.previewFramesSaved(file)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DiagnosticLog.w("BtPreview", "Cover rebuild after cache hit failed · ${DiagnosticLog.errorSummary(error)}")
                }
                return
            }
            val revoke = { work.cancelReads(); work.job.cancel() }
            val local = withTimeout(timeLeftMs(deadline)) {
                coordinator.acquireCompletedPayload(file, onRevoke = revoke)?.also {
                    localRef = it.ref
                    updateState { state -> state.copy(pieceLengthBytes = it.pieceLengthBytes) }
                } ?: run {
                    ticket = streams.openPreviewTicket(file, limit.takeUnless { unlimited }, timeLeftMs(deadline), revoke)
                        .also { work.playbackSessionId = it.ticket.playbackSessionId }
                    null
                }
            }
            val acquired = ticket
            if (acquired != null) {
                val buffer = coordinator.previewBufferState(acquired.ref)
                val input = RangePreviewDataSource(
                    client, acquired.ticket.url, acquired.ref.sizeBytes, deadline,
                    PreviewBlockCache(acquired.ref.sizeBytes, buffer.pieceLengthBytes, buffer.fileOffsetInPiece),
                    buffer.pieceLengthBytes, buffer.fileOffsetInPiece,
                )
                source = input
                work.input.set(input)
                currentCoroutineContext().ensureActive()
                stage = "缓冲头尾索引"
                updateState { it.copy(statusHint = "正在缓冲视频头尾索引分片…") }
                val expanded = coordinator.planPreview(acquired.ref, offsets = null)
                if (expanded != null) updateState { it.copy(expandedHeadTailBudgetBytes = expanded) }
            }
            watchdog = scope.launch { watchProgress(work, acquired?.ref, deadline) }
            if (acquired != null) {
                while (true) {
                    val buffer = coordinator.previewBufferState(acquired.ref)
                    publishBuffer(buffer)
                    if (buffer.headTailReady) break
                    if (buffer.budgetExhausted && !buffer.waitingForPlan) {
                        reason = PreviewEndReason.BYTE_BUDGET
                        updateState { it.copy(statusHint = "预览预算不足以缓冲头尾索引。可提高预算或继续下载后重试。") }
                        return
                    }
                    delay(POLL_MS)
                }
            }

            val directory = cacheDirectory ?: storage.previewDirectory(file)
            Files.createDirectories(directory.toPath())
            try {
                PreviewFrameCache.pruneOrphanFrames(directory)
            } catch (error: Exception) {
                DiagnosticLog.w("BtPreview", "Orphan frame cleanup failed · ${DiagnosticLog.errorSummary(error)}")
            }
            val decoder = backendFactory()
            backend = decoder
            stage = "打开解码器"
            updateState { it.copy(statusHint = "正在打开视频…") }
            DiagnosticLog.i("BtPreview", "Opening decoder source=${if (local != null) "verified-payload" else "BT-range"}")
            if (local != null) decoder.open(local.file) else decoder.open(requireNotNull(source))
            currentCoroutineContext().ensureActive()

            stage = "抽帧"
            updateState { it.copy(statusHint = "正在提取可用画面…") }
            val duration = decoder.durationUs
            val count = (mutableState.value as? PreviewState.Running)?.job?.targetCount ?: 10
            var allAttempted = false
            // Frames the decoder returned null for. A deduplicated frame is not a miss, so it is not counted here.
            var missedFrames = 0
            val timestamps = mutableSetOf<Long>()
            val signatures = mutableSetOf<Long>()

            suspend fun decode(index: Int) {
                currentCoroutineContext().ensureActive()
                val requestUs = duration?.let { samplePoint(it, index, count) } ?: index * 1_000_000L
                val plannedOffset = acquired?.let { samplePoint(it.ref.sizeBytes, index, count) }
                source?.beginFrameRead()
                val frame = try {
                    decoder.frameAt(requestUs)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    frameError = error
                    DiagnosticLog.w("BtPreview", "Frame index=$index failed · ${DiagnosticLog.errorSummary(error)}")
                    // An unsupported container or codec fails identically for every frame, so stop at the first one.
                    if (error is UnsupportedPreviewFormat && work.frameCount.get() == 0) throw error
                    null
                } finally {
                    if (plannedOffset != null) source?.logFrameRead(index, requestUs, plannedOffset)
                } ?: run { missedFrames++; return }
                try {
                    currentCoroutineContext().ensureActive()
                    if (timestamps.add(frame.presentationTimeUs) && signatures.add(signature(frame.bitmap))) {
                        val output = writeFrame(directory, frame.bitmap)
                        val item = PreviewFrameItem(frame.presentationTimeUs / 1000, Uri.fromFile(output))
                        updateState { it.copy(frames = (it.frames + item).sortedBy(PreviewFrameItem::timestampMs)) }
                        work.frameCount.incrementAndGet()
                    }
                } finally {
                    frame.bitmap.recycle()
                }
            }

            if (acquired == null || duration == null) {
                for (index in 0 until count) decode(index)
                allAttempted = true
            } else {
                val pending = (0 until count).associateWith { samplePoint(acquired.ref.sizeBytes, it, count) }.toMutableMap()
                suspend fun decodeReady(ready: Set<Long>) {
                    for ((index, offset) in pending.toList()) {
                        if (offset in ready) {
                            pending.remove(index)
                            decode(index)
                        }
                    }
                }

                coordinator.planPreview(acquired.ref, pending.values.toList())
                decodeReady(coordinator.previewBufferState(acquired.ref, pending.values).readyOffsets)
                while (pending.isNotEmpty()) {
                    val buffer = coordinator.previewBufferState(acquired.ref, pending.values)
                    publishBuffer(buffer)
                    if (buffer.readyOffsets.isNotEmpty()) {
                        updateState { it.copy(statusHint = "正在提取可用画面…") }
                        decodeReady(buffer.readyOffsets)
                    } else if (buffer.budgetExhausted && !buffer.waitingForPlan) {
                        reason = PreviewEndReason.BYTE_BUDGET
                        break
                    } else {
                        updateState { it.copy(statusHint = "正在缓冲剩余采样分片…") }
                        delay(POLL_MS)
                    }
                }
                allAttempted = pending.isEmpty()
            }
            if (work.frameCount.get() == count ||
                (allAttempted && work.frameCount.get() > 0 && frameError == null &&
                    missedFrames == 0 && source?.hadReadError != true)) reason = PreviewEndReason.COMPLETE
            if (work.frameCount.get() == 0 && reason != PreviewEndReason.BYTE_BUDGET) {
                frameError?.let { throw it }
                throw IOException("The system decoder returned no frames")
            }
        } catch (error: TimeoutCancellationException) {
            reason = PreviewEndReason.DEADLINE
            DiagnosticLog.w("BtPreview", "$stage timed out · ${DiagnosticLog.errorSummary(error)}")
            if (work.frameCount.get() == 0) failure = previewFailure(stage, error, source, extension)
        } catch (_: CancellationException) {
            reason = if (work.timeoutHint != null) PreviewEndReason.DEADLINE else PreviewEndReason.CANCELLED
        } catch (error: Exception) {
            if (!currentCoroutineContext().isActive || work.timeoutHint != null) {
                reason = if (work.timeoutHint != null) PreviewEndReason.DEADLINE else PreviewEndReason.CANCELLED
            } else {
                val detail = previewFailure(stage, error, source, extension)
                DiagnosticLog.w("BtPreview", requireNotNull(detail.message))
                if (work.frameCount.get() == 0) failure = detail
            }
        } finally {
            withContext(NonCancellable) {
                val snapshot = (mutableState.value as? PreviewState.Running)?.job
                val directoryToSave = cacheDirectory
                try {
                    try {
                        watchdog?.cancelAndJoin()
                        work.cancelReads()
                        ticket?.let { acquired ->
                            try {
                                val buffer = coordinator.previewBufferState(acquired.ref)
                                publishBuffer(buffer)
                                if (reason == PreviewEndReason.PIECE_UNAVAILABLE && buffer.budgetExhausted) {
                                    reason = PreviewEndReason.BYTE_BUDGET
                                    if (stage == "抽帧") failure = null
                                }
                            } catch (error: Exception) {
                                DiagnosticLog.i("BtPreview", "Final buffer state unavailable · ${DiagnosticLog.errorSummary(error)}")
                            }
                        }
                    } finally {
                        // Release in order: ticket, decoder, local payload. Each step runs even if an earlier one throws.
                        try {
                            ticket?.let { streams.revokeTicket(it.ticket.playbackSessionId) }
                        } catch (error: Exception) {
                            DiagnosticLog.w("BtPreview", "Ticket revoke failed · ${DiagnosticLog.errorSummary(error)}")
                        } finally {
                            try {
                                backend?.close()
                            } catch (error: Exception) {
                                DiagnosticLog.w("BtPreview", "Decoder close failed · ${DiagnosticLog.errorSummary(error)}")
                            } finally {
                                try {
                                    localRef?.close()
                                } catch (error: Exception) {
                                    DiagnosticLog.w("BtPreview", "Local payload release failed · ${DiagnosticLog.errorSummary(error)}")
                                }
                            }
                        }
                    }
                } finally {
                    // Resources are released first, then the cache is written, and the final state is set last.
                    val job = (mutableState.value as? PreviewState.Running)?.job ?: snapshot ?: PreviewJobState(file)
                    try {
                        if (!cacheHit && directoryToSave != null && job.frames.isNotEmpty()) {
                            PreviewFrameCache.write(directoryToSave, job.frames, reason == PreviewEndReason.COMPLETE)
                            coordinator.previewFramesSaved(file)
                        }
                    } catch (error: Exception) {
                        DiagnosticLog.w("BtPreview", "Frame cache write failed · ${DiagnosticLog.errorSummary(error)}")
                    } finally {
                        mutableState.value = failure?.let { PreviewState.Failed(file, it) }
                            ?: PreviewState.Finished(job.copy(endReason = reason, statusHint = work.timeoutHint ?: job.statusHint))
                    }
                }
            }
        }
    }

    private suspend fun watchProgress(work: Active, ref: TorrentReadRef?, deadline: Long) {
        var lastProgress = System.nanoTime()
        var frames = 0
        var downloaded: Long? = null
        var progressCheckFailed = false
        while (true) {
            delay(POLL_MS)
            val now = System.nanoTime()
            val buffer = try {
                ref?.let { coordinator.previewBufferState(it) }.also { progressCheckFailed = false }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: PieceUnavailable) {
                null
            } catch (error: Exception) {
                if (!progressCheckFailed) {
                    DiagnosticLog.w("BtPreview", "Progress check failed · ${DiagnosticLog.errorSummary(error)}")
                    progressCheckFailed = true
                }
                null
            }
            buffer?.let(::publishBuffer)
            val frameCount = work.frameCount.get()
            if (frameCount > frames || (downloaded != null && buffer != null && buffer.downloadedBytes > downloaded)) {
                lastProgress = now
            }
            frames = frameCount
            if (buffer != null) downloaded = buffer.downloadedBytes
            val hint = when {
                now - deadline >= 0 -> "预览达到 5 分钟安全时限。"
                ref != null && now - lastProgress >= STALL_NS -> "连续 25 秒没有收到新数据或画面。"
                else -> continue
            }
            DiagnosticLog.i("BtPreview", hint)
            work.timeoutHint = hint
            work.job.cancel()
            work.cancelReads()
            work.playbackSessionId?.let(streams::revokeTicket)
            return
        }
    }

    private fun publishBuffer(buffer: PreviewBufferState) = updateState {
        it.copy(
            pieceLengthBytes = buffer.pieceLengthBytes,
            downloadBytesPerSecond = buffer.bytesPerSecond,
            budgetBytesUsed = buffer.chargedBytes,
        )
    }

    private fun updateState(update: (PreviewJobState) -> PreviewJobState) {
        mutableState.update { state ->
            if (state is PreviewState.Running) PreviewState.Running(update(state.job)) else state
        }
    }

    private fun previewFailure(
        stage: String, error: Throwable, source: RangePreviewDataSource?, extension: String,
    ): EngineError {
        val summary = DiagnosticLog.errorSummary(error)
        val readFailure = source?.lastReadError?.takeUnless { it == summary }
        val detail = if (readFailure == null) summary else "$summary · $readFailure"
        if (source?.lastReadError == null && source?.hadReadError != true &&
            error !is TimeoutCancellationException &&
            (error is UnsupportedPreviewFormat ||
                ((stage == "打开解码器" || stage == "抽帧") && extension in PLATFORM_LIMITED_CONTAINERS))
        ) return EngineError("PREVIEW_UNSUPPORTED", "系统解码器无法预览此视频（$detail）。请尝试直接播放。")
        val hint = if (source == null) "检查视频格式或本地文件" else "等待下载更多分片后重试，或尝试直接播放"
        return EngineError("PREVIEW_DECODER", "$stage 失败（$detail）。$hint。")
    }

    private fun writeFrame(directory: File, bitmap: Bitmap): File {
        val file = Files.createTempFile(directory.toPath(), "frame-", ".jpg").toFile()
        try {
            file.outputStream().use {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 84, it)) throw IOException("Cannot save preview frame")
            }
            return file
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }

    private fun signature(bitmap: Bitmap): Long {
        var hash = 1L
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                hash = 31 * hash + bitmap.getPixel(x * bitmap.width / 16, y * bitmap.height / 16)
            }
        }
        return hash
    }

    private class Active {
        lateinit var job: Job
        val input = AtomicReference<RangePreviewDataSource?>()
        val frameCount = AtomicInteger()
        val started = AtomicBoolean()
        @Volatile var playbackSessionId: String? = null
        @Volatile var timeoutHint: String? = null
        fun cancelReads() { input.getAndSet(null)?.close() }
    }

    private companion object {
        const val POLL_MS = 250L
        val PLATFORM_LIMITED_CONTAINERS = setOf("avi", "flv", "rmvb", "wmv", "vob")
        const val STALL_NS = 25_000_000_000L
        fun timeLeftMs(deadline: Long) = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1)
        fun samplePoint(length: Long, index: Int, count: Int) =
            (length / count) * index + (length % count) * index / count
    }
}

private class RangePreviewDataSource(
    private val client: OkHttpClient,
    private val url: String,
    private val sizeBytes: Long,
    private val deadline: Long,
    private val cache: PreviewBlockCache,
    private val pieceLength: Long,
    private val fileOffsetInPiece: Long,
) : PreviewDataSource() {
    private val closed = AtomicBoolean()
    private val pending = AtomicReference<Call?>()
    @Volatile var lastReadError: String? = null
        private set
    // Set on any failed read and never cleared; lastReadError is reset per frame, this one lives for the whole round.
    @Volatile var hadReadError = false
        private set
    @Volatile private var readDeadline = deadline
    private var framePieces: MutableSet<Long>? = null

    init {
        require(pieceLength > 0)
    }

    private fun pieceAt(position: Long) = position / pieceLength +
        (position % pieceLength + fileOffsetInPiece) / pieceLength

    @Synchronized
    fun beginFrameRead() {
        lastReadError = null
        framePieces = linkedSetOf()
    }

    @Synchronized
    fun logFrameRead(index: Int, positionUs: Long, plannedOffset: Long) {
        val actual = framePieces.orEmpty()
        val first = pieceAt(plannedOffset)
        val planned = first..minOf(first + 1, pieceAt(sizeBytes - 1))
        val hits = actual.intersect(planned).size
        DiagnosticLog.i("BtPreview", "Frame index=$index targetUs=$positionUs relativePieces=$actual planned=$planned hits=$hits")
        framePieces = null
    }

    override fun setReadDeadline(deadlineNs: Long) { readDeadline = minOf(deadline, deadlineNs) }

    override fun getSize(): Long = sizeBytes

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed.get()) {
            lastReadError = "IOException: Preview source closed"
            hadReadError = true
            throw IOException("Preview source closed")
        }
        if (position in 0 until sizeBytes && size > 0) framePieces?.add(pieceAt(position))
        return cache.read(position, buffer, offset, size, ::load)
    }

    private fun load(position: Long, count: Int, buffer: ByteArray, offset: Int): Int {
        val last = position + count - 1
        val request = Request.Builder().url(url).header("Range", "bytes=$position-$last").build()
        while (!closed.get() && System.nanoTime() - readDeadline < 0) {
            // Retry a single-piece wait only while the job watchdog still sees progress.
            readRange(request, position, last, buffer, offset)?.let { return it }
        }
        lastReadError = "IOException: Preview read timed out"
        hadReadError = true
        throw IOException("Preview read timed out")
    }

    private fun readRange(request: Request, position: Long, last: Long, buffer: ByteArray, offset: Int): Int? {
        val call = client.newCall(request)
        pending.set(call)
        if (closed.get()) call.cancel()
        call.timeout().deadlineNanoTime(readDeadline)
        try {
            return call.execute().use { response ->
                if (response.code == 503 && response.header("X-Bt-Preview-Result") == "wait") return@use null
                if (response.code != 206) throw IOException("Preview Range returned HTTP ${response.code}")
                val range = CONTENT_RANGE.matchEntire(response.header("Content-Range").orEmpty())
                val start = range?.groupValues?.get(1)?.toLongOrNull()
                val end = range?.groupValues?.get(2)?.toLongOrNull()
                val total = range?.groupValues?.get(3)?.toLongOrNull()
                if (start != position || end == null || end !in position..last || total != sizeBytes) {
                    throw IOException("Unexpected Content-Range for preview")
                }
                val received = (end - position + 1).toInt()
                val responseBody = response.body ?: throw IOException("Missing preview data")
                if (responseBody.contentLength() != received.toLong()) throw IOException("Invalid preview Content-Length")
                val body = responseBody.byteStream()
                var done = 0
                while (done < received) {
                    val read = body.read(buffer, offset + done, received - done)
                    if (read < 0) throw IOException("Incomplete preview Piece")
                    done += read
                }
                done
            }
        } catch (error: IOException) {
            lastReadError = DiagnosticLog.errorSummary(error)
            hadReadError = true
            throw error
        } finally {
            pending.compareAndSet(call, null)
        }
    }

    override fun close() {
        closed.set(true)
        pending.getAndSet(null)?.cancel()
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+)""")
    }
}
