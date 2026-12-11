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
import com.btplayer.app.engine.bt.PieceFailure
import com.btplayer.app.engine.bt.CompletedPayload
import com.btplayer.app.engine.bt.PreviewBufferState
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.TorrentReadRef
import com.btplayer.app.engine.bt.isReadCancellation
import com.btplayer.app.engine.player.ContainerSeekIndex
import com.btplayer.app.engine.player.IndexedContainer
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.stream.PreviewTicket
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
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
        if (work.job.isActive) work.requestCancel()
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
        val run = PreviewRun(file, work)
        try {
            if (prepare(run, relaxBudget) && awaitDecoder(run)) {
                takeFrames(run)
            }
        } catch (error: Exception) {
            finishFailure(run, error)
        } finally {
            cleanUp(run)
        }
    }

    private suspend fun prepare(run: PreviewRun, relaxBudget: Boolean): Boolean {
        val file = run.file
        val work = run.work
        val unlimited = relaxBudget || coordinator.isPinnedTask(file.torrentId)
        val limit = settings.settings.first().previewBudgetMb.coerceAtLeast(1) * 1024L * 1024
        updateState { it.copy(unlimitedBudget = unlimited, budgetBytesLimit = limit) }
        val (cache, path) = coordinator.previewFileInfo(file)
        run.cacheDirectory = cache
        run.extension = path.substringAfterLast('.', "").lowercase()
        val saved = try {
            cache?.let(PreviewFrameCache::read)
        } catch (error: IOException) {
            DiagnosticLog.w("BtPreview", "Frame cache read failed · ${DiagnosticLog.errorSummary(error)}")
            null
        }
        if (saved?.complete == true) {
            updateState { it.copy(frames = saved.frames) }
            run.reason = PreviewEndReason.COMPLETE
            run.cacheHit = true
            // Rebuild the poster if it was cleared while the frame cache survived.
            try {
                coordinator.previewFramesSaved(file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.w("BtPreview", "Cover rebuild after cache hit failed · ${DiagnosticLog.errorSummary(error)}")
            }
            return false
        }

        val revoke = { work.requestCancel() }
        withTimeout(timeLeftMs(run.deadline)) {
            run.local = coordinator.acquireCompletedPayload(file, onRevoke = revoke)
            val local = run.local
            if (local != null) {
                updateState { it.copy(pieceLengthBytes = local.pieceLengthBytes) }
            } else {
                run.ticket = streams.openPreviewTicket(file, limit.takeUnless { unlimited }, timeLeftMs(run.deadline), revoke)
                    .also { work.playbackSessionId = it.ticket.playbackSessionId }
            }
        }
        val ticket = run.ticket
        if (ticket != null) {
            val buffer = coordinator.previewBufferState(ticket.ref)
            val input = RangePreviewDataSource(
                client, ticket.ticket.url, ticket.ref.sizeBytes, run.deadline,
                PreviewBlockCache(ticket.ref.sizeBytes, buffer.pieceLengthBytes, buffer.fileOffsetInPiece),
                buffer.pieceLengthBytes, buffer.fileOffsetInPiece,
            )
            run.source = input
            work.input.set(input)
            currentCoroutineContext().ensureActive()
            run.stage = "缓冲头尾索引"
            updateState { it.copy(statusHint = "正在缓冲视频索引分片…", waitingForData = true) }
            val expanded = coordinator.planPreview(ticket.ref, offsets = null)
            if (expanded != null) updateState { it.copy(expandedHeadTailBudgetBytes = expanded) }
        }
        run.watchdog = scope.launch { watchProgress(work, ticket?.ref, run.deadline) }
        return true
    }

    private suspend fun awaitDecoder(run: PreviewRun): Boolean {
        val ticket = run.ticket
        if (ticket != null) {
            while (true) {
                val buffer = coordinator.previewBufferState(ticket.ref)
                publishBuffer(buffer)
                if (buffer.headTailReady) break
                if (buffer.budgetExhausted && !buffer.waitingForPlan) {
                    run.reason = PreviewEndReason.BYTE_BUDGET
                    updateState { it.copy(statusHint = "预览预算不足以缓冲索引。可提高预算或继续下载后重试。") }
                    return false
                }
                delay(POLL_MS)
            }
        }

        val directory = run.cacheDirectory ?: storage.previewDirectory(run.file)
        run.frameDirectory = directory
        Files.createDirectories(directory.toPath())
        try {
            PreviewFrameCache.pruneOrphanFrames(directory)
        } catch (error: Exception) {
            DiagnosticLog.w("BtPreview", "Orphan frame cleanup failed · ${DiagnosticLog.errorSummary(error)}")
        }
        val decoder = backendFactory()
        run.backend = decoder
        run.stage = "打开解码器"
        updateState { it.copy(statusHint = "正在打开视频…", waitingForData = false) }
        val local = run.local
        if (local != null) logLocalIndex(local, run.extension)
        DiagnosticLog.i("BtPreview", "Opening decoder source=${if (local != null) "verified-payload" else "BT-range"}")
        if (local != null) decoder.open(local.file) else decoder.open(requireNotNull(run.source))
        currentCoroutineContext().ensureActive()
        return true
    }

    private suspend fun logLocalIndex(payload: CompletedPayload, extension: String) {
        try {
            RandomAccessFile(payload.file, "r").use { file ->
                val size = payload.ref.sizeBytes
                if (size < 8) return
                val header = ByteArray(8).also(file::readFully)
                val container = IndexedContainer.fromHeader(header) ?: IndexedContainer.fromExtension(extension)
                val index = container?.let {
                    ContainerSeekIndex(size) { offset, count ->
                        currentCoroutineContext().ensureActive()
                        file.seek(offset)
                        ByteArray(count).also(file::readFully)
                    }.locate(it)
                }
                val location = if (index == null) "unknown" else if (index.first < size / 2) "head" else "tail"
                DiagnosticLog.i("BtIndex", "Index use=PREVIEW source=verified-payload container=${container ?: "UNKNOWN"} location=$location")
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            DiagnosticLog.d("BtIndex", "Index unavailable use=PREVIEW source=verified-payload")
        }
    }

    private suspend fun takeFrames(run: PreviewRun) {
        run.stage = "抽帧"
        showDecoding()
        val decoder = requireNotNull(run.backend)
        val ref = run.ticket?.ref
        val count = (mutableState.value as? PreviewState.Running)?.job?.targetCount ?: 10
        val allAttempted = takePreviewSamples(
            count, ref?.sizeBytes, decoder.durationUs,
            plan = { coordinator.planPreview(requireNotNull(ref), it) },
            readBuffer = { offsets, publish ->
                val buffer = coordinator.previewBufferState(requireNotNull(ref), offsets)
                if (publish) publishBuffer(buffer)
                PreviewSampleBuffer(buffer.readyOffsets, buffer.budgetExhausted, buffer.waitingForPlan)
            },
            onReady = ::showDecoding,
            awaitMore = {
                updateState { it.copy(statusHint = "正在缓冲剩余采样分片…", waitingForData = true) }
                delay(POLL_MS)
            },
            decode = { index, requestUs, offset -> decodeFrame(run, decoder, index, requestUs, offset) },
        )
        if (!allAttempted) run.reason = PreviewEndReason.BYTE_BUDGET
        val frames = run.work.frameCount.get()
        if (previewSamplesComplete(frames, count, allAttempted, run.frameError != null, run.missedFrames,
                run.source?.hadReadError == true)
        ) run.reason = PreviewEndReason.COMPLETE
        if (frames == 0 && run.reason != PreviewEndReason.BYTE_BUDGET) {
            throw run.frameError ?: IOException("The system decoder returned no frames")
        }
    }

    private fun showDecoding() =
        updateState { it.copy(statusHint = "正在提取可用画面…", waitingForData = false) }

    private suspend fun decodeFrame(
        run: PreviewRun, decoder: PreviewBackend, index: Int, requestUs: Long, plannedOffset: Long?,
    ) {
        currentCoroutineContext().ensureActive()
        val source = run.source
        source?.beginFrameRead()
        val frame = try {
            decoder.frameAt(requestUs)
        } catch (error: Exception) {
            if (isReadCancellation(error, !currentCoroutineContext().isActive || source?.isClosed == true)) {
                throw CancellationException("Preview cancelled", error)
            }
            run.frameError = error
            val detail = source?.lastReadError ?: DiagnosticLog.errorSummary(error)
            DiagnosticLog.w("BtPreview", "Frame index=$index failed · $detail")
            // An unsupported container or codec fails identically for every frame, so stop at the first one.
            if (error is UnsupportedPreviewFormat && run.work.frameCount.get() == 0) throw error
            null
        } finally {
            if (plannedOffset != null) source?.logFrameRead(index, requestUs, plannedOffset)
        } ?: run {
            run.missedFrames++
            return
        }
        try {
            currentCoroutineContext().ensureActive()
            if (run.selection.accept(frame.presentationTimeUs) { signature(frame.bitmap) }) {
                val output = writeFrame(requireNotNull(run.frameDirectory), frame.bitmap)
                val item = PreviewFrameItem(frame.presentationTimeUs / 1000, Uri.fromFile(output))
                updateState { it.copy(frames = (it.frames + item).sortedBy(PreviewFrameItem::timestampMs)) }
                run.work.frameCount.incrementAndGet()
            }
        } finally {
            frame.bitmap.recycle()
        }
    }

    private suspend fun finishFailure(run: PreviewRun, error: Exception) {
        val work = run.work
        val closing = work.cancelRequested || run.source?.isClosed == true ||
            (!currentCoroutineContext().isActive && error !is TimeoutCancellationException)
        when {
            work.timeoutHint != null -> run.reason = PreviewEndReason.DEADLINE
            isReadCancellation(error, closing) -> {
                run.reason = PreviewEndReason.CANCELLED
                DiagnosticLog.d("BtPreview", "Preview cancelled stage=${run.stage}")
            }
            error is TimeoutCancellationException -> {
                run.reason = PreviewEndReason.DEADLINE
                DiagnosticLog.w("BtPreview", "Preview timed out stage=${run.stage} waitedMs=${run.elapsedMs()}")
                if (work.frameCount.get() == 0) run.failure = previewFailure(run.stage, error, run.source, run.extension)
            }
            else -> {
                val detail = previewFailure(run.stage, error, run.source, run.extension)
                DiagnosticLog.w("BtPreview", requireNotNull(detail.message))
                if (work.frameCount.get() == 0) run.failure = detail
            }
        }
    }

    private suspend fun cleanUp(run: PreviewRun) = withContext(NonCancellable) {
        val snapshot = (mutableState.value as? PreviewState.Running)?.job
        try {
            try {
                run.watchdog?.cancelAndJoin()
                run.work.cancelReads()
                finishBuffer(run)
            } finally {
                releaseResources(run)
            }
        } finally {
            val job = (mutableState.value as? PreviewState.Running)?.job ?: snapshot ?: PreviewJobState(run.file)
            if (run.work.cancelRequested) {
                run.reason = PreviewEndReason.CANCELLED
                run.failure = null
            }
            try {
                val directory = run.cacheDirectory
                if (!run.cacheHit && directory != null && job.frames.isNotEmpty()) {
                    PreviewFrameCache.write(directory, job.frames, run.reason == PreviewEndReason.COMPLETE)
                    if (run.reason != PreviewEndReason.CANCELLED && !run.work.cancelRequested) {
                        coordinator.previewFramesSaved(run.file)
                    }
                }
            } catch (error: Exception) {
                DiagnosticLog.w("BtPreview", "Frame cache write failed · ${DiagnosticLog.errorSummary(error)}")
            } finally {
                if (run.work.cancelRequested) {
                    run.reason = PreviewEndReason.CANCELLED
                    run.failure = null
                }
                mutableState.value = run.failure?.let { PreviewState.Failed(run.file, it) }
                    ?: PreviewState.Finished(job.copy(
                        endReason = run.reason, statusHint = run.work.timeoutHint ?: job.statusHint, waitingForData = false,
                    ))
            }
        }
    }

    private suspend fun finishBuffer(run: PreviewRun) {
        val ref = run.ticket?.ref ?: return
        try {
            val buffer = coordinator.previewBufferState(ref)
            publishBuffer(buffer)
            if (run.reason == PreviewEndReason.PIECE_UNAVAILABLE && buffer.budgetExhausted) {
                run.reason = PreviewEndReason.BYTE_BUDGET
                if (run.stage == "抽帧") run.failure = null
            }
        } catch (error: Exception) {
            if (isReadCancellation(error, run.work.cancelRequested)) {
                DiagnosticLog.d("BtPreview", "Final buffer released")
            } else DiagnosticLog.i("BtPreview", "Final buffer state unavailable · ${DiagnosticLog.errorSummary(error)}")
        }
    }

    private suspend fun releaseResources(run: PreviewRun) {
        fun release(resource: String, close: () -> Unit) {
            try {
                close()
            } catch (error: Exception) {
                if (isReadCancellation(error, run.work.cancelRequested)) {
                    DiagnosticLog.d("BtPreview", "$resource closed")
                } else DiagnosticLog.w("BtPreview", "$resource release failed · ${DiagnosticLog.errorSummary(error)}")
            }
        }
        // Ticket first, then decoder and local payload. The finally blocks also cover platform linkage errors.
        try {
            release("Ticket") { run.ticket?.let { streams.revokeTicket(it.ticket.playbackSessionId) } }
            run.ticket?.ref?.indexProbe?.cancelAndJoin()
        } finally {
            try {
                release("Decoder") { run.backend?.close() }
            } finally {
                release("Local payload") { run.local?.ref?.close() }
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
            if (work.cancelRequested) return
            val waitedMs = (now - lastProgress) / 1_000_000
            val missing = buffer?.missingPiece
            DiagnosticLog.w("BtPreview", "Preview wait timed out piece=${missing ?: "-"} waitedMs=$waitedMs")
            if (ref != null && missing != null) coordinator.recordPreviewTimeout(ref, missing, waitedMs)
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
            expandedHeadTailBudgetBytes = buffer.expandedStartupBytes,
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
        @Volatile var cancelRequested = false
            private set
        fun requestCancel() {
            cancelRequested = true
            job.cancel()
            cancelReads()
        }
        fun cancelReads() { input.getAndSet(null)?.close() }
    }

    private class PreviewRun(val file: TorrentFileRef, val work: Active) {
        private val startedNs = System.nanoTime()
        val deadline = startedNs + TimeUnit.MILLISECONDS.toNanos(PREVIEW_TIMEOUT_MS)
        fun elapsedMs() = (System.nanoTime() - startedNs) / 1_000_000
        var ticket: PreviewTicket? = null
        var local: CompletedPayload? = null
        var source: RangePreviewDataSource? = null
        var backend: PreviewBackend? = null
        var watchdog: Job? = null
        var reason = PreviewEndReason.PIECE_UNAVAILABLE
        var failure: EngineError? = null
        var stage = "准备"
        var frameError: Exception? = null
        var cacheDirectory: File? = null
        var frameDirectory: File? = null
        var cacheHit = false
        var extension = ""
        var missedFrames = 0
        val selection = PreviewFrameSelection()
    }

    private companion object {
        const val POLL_MS = 250L
        val PLATFORM_LIMITED_CONTAINERS = setOf("avi", "flv", "rmvb", "wmv", "vob")
        const val STALL_NS = 25_000_000_000L
        fun timeLeftMs(deadline: Long) = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1)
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
    val isClosed: Boolean get() = closed.get()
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
            throw PieceUnavailable("Preview source closed", PieceFailure.CANCELLED)
        }
        if (position in 0 until sizeBytes && size > 0) framePieces?.add(pieceAt(position))
        return cache.read(position, buffer, offset, size, ::load)
    }

    private fun load(position: Long, count: Int, buffer: ByteArray, offset: Int): Int {
        val startedNs = System.nanoTime()
        val last = position + count - 1
        val request = Request.Builder().url(url).header("Range", "bytes=$position-$last").build()
        while (!closed.get() && System.nanoTime() - readDeadline < 0) {
            // Retry a single-piece wait only while the job watchdog still sees progress.
            readRange(request, position, last, buffer, offset, startedNs)?.let { return it }
        }
        if (isClosed) throw PieceUnavailable("Preview source closed", PieceFailure.CANCELLED)
        lastReadError = readError(position, startedNs, "Preview read timed out")
        hadReadError = true
        throw IOException("Preview read timed out")
    }

    private fun readRange(
        request: Request, position: Long, last: Long, buffer: ByteArray, offset: Int, startedNs: Long,
    ): Int? {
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
            if (isClosed) {
                DiagnosticLog.d("BtPreview", "Preview range read cancelled relativePiece=${pieceAt(position)}")
                throw PieceUnavailable("Preview source closed", PieceFailure.CANCELLED)
            }
            lastReadError = readError(position, startedNs, DiagnosticLog.errorSummary(error))
            hadReadError = true
            throw error
        } finally {
            pending.compareAndSet(call, null)
        }
    }

    private fun readError(position: Long, startedNs: Long, detail: String): String =
        "Preview read relativePiece=${pieceAt(position)} waitedMs=${(System.nanoTime() - startedNs) / 1_000_000} · $detail"

    override fun close() {
        closed.set(true)
        pending.getAndSet(null)?.cancel()
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+)""")
    }
}
