package com.btplayer.app.engine.preview

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.PreviewEndReason
import com.btplayer.app.core.model.PreviewFrameItem
import com.btplayer.app.core.model.PreviewJobState
import com.btplayer.app.core.model.PreviewSlotState
import com.btplayer.app.core.model.PreviewSlotStatus
import com.btplayer.app.core.model.PreviewSlotTelemetry
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.storage.StorageManager
import com.btplayer.app.data.settings.AppSettingsStore
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.PreviewEngineApi
import com.btplayer.app.domain.PreviewState
import com.btplayer.app.engine.bt.CompletedPayload
import com.btplayer.app.engine.bt.PREVIEW_TIMEOUT_MS
import com.btplayer.app.engine.bt.PieceFailure
import com.btplayer.app.engine.bt.PreviewBlockedByPlayback
import com.btplayer.app.engine.bt.PieceUnavailable
import com.btplayer.app.engine.bt.PreviewBufferState
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.TorrentReadRef
import com.btplayer.app.engine.bt.isReadCancellation
import com.btplayer.app.engine.player.ContainerMediaIndex
import com.btplayer.app.engine.player.ContainerSeekIndex
import com.btplayer.app.engine.player.IndexedContainer
import com.btplayer.app.engine.stream.LocalRangeServer
import com.btplayer.app.engine.stream.PreviewTicket
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.Proxy
import java.net.SocketTimeoutException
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
    @Volatile private var active: Active? = null

    override suspend fun start(file: TorrentFileRef, relaxBudget: Boolean) = commands.withLock {
        stopActive()
        val work = Active()
        active = work
        mutableState.value = PreviewState.Running(PreviewJobState(file, unlimitedBudget = relaxBudget))
        work.job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run(file, relaxBudget, work) }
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
        if (!work.started.get() && active === work) mutableState.update {
            if (it is PreviewState.Running) PreviewState.Finished(it.job.copy(endReason = PreviewEndReason.CANCELLED)) else it
        }
        if (active === work) active = null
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
        updateState(work) { it.copy(unlimitedBudget = unlimited, budgetBytesLimit = limit) }
        val (cache, path) = coordinator.previewFileInfo(file)
        run.cacheDirectory = cache
        run.extension = path.substringAfterLast('.', "").lowercase()
        val saved = try {
            cache?.let(PreviewFrameCache::read)
        } catch (error: IOException) {
            DiagnosticLog.w("BtPreview", "Frame cache read failed · ${DiagnosticLog.errorSummary(error)}")
            null
        }
        if (saved != null) {
            val initialSlots = (0 until run.targetCount).map { idx ->
                val hit = saved.frames.any { it.sampleIndex == idx }
                PreviewSlotState(idx, if (hit) PreviewSlotStatus.SUCCEEDED else PreviewSlotStatus.PENDING_PIECES)
            }
            updateState(work) { it.copy(frames = saved.frames, slotStates = initialSlots) }
            work.frameCount.set(saved.frames.size)
            for (frame in saved.frames) {
                run.selection.restore(frame.timestampMs, frame.contentSignature)
                frame.sampleIndex?.let(run.cachedIndices::add)
            }
        }
        if (saved?.complete == true) {
            run.reason = PreviewEndReason.COMPLETE
            run.cacheHit = true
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
                updateState(work) { it.copy(pieceLengthBytes = local.pieceLengthBytes) }
            } else {
                run.ticket = streams.openPreviewTicket(file, limit.takeUnless { unlimited }, timeLeftMs(run.deadline), revoke)
                    .also { work.playbackSessionId = it.ticket.playbackSessionId }
            }
        }
        val ticket = run.ticket
        if (ticket != null) {
            val buffer = coordinator.previewBufferState(ticket.ref)
            run.fileOffsetBytes = buffer.fileOffsetBytes
            run.pieceLengthBytes = buffer.pieceLengthBytes
            val input = RangePreviewDataSource(
                client = client,
                url = ticket.ticket.url,
                sizeBytes = ticket.ref.sizeBytes,
                deadline = run.deadline,
                cache = PreviewBlockCache(ticket.ref.sizeBytes, buffer.pieceLengthBytes, buffer.fileOffsetInPiece),
                pieceLength = buffer.pieceLengthBytes,
                fileOffsetBytes = buffer.fileOffsetBytes,
            )
            run.source = input
            work.input.set(input)
            currentCoroutineContext().ensureActive()
            run.stage = "缓冲头尾索引"
            updateState(work) { it.copy(statusHint = "正在缓冲视频索引分片…", waitingForData = true) }
            val expanded = coordinator.planPreview(ticket.ref, offsets = null)
            if (expanded != null) updateState(work) { it.copy(expandedHeadTailBudgetBytes = expanded) }
        }
        run.watchdog = scope.launch { watchProgress(work, ticket?.ref, run.deadline) }
        return true
    }

    private suspend fun awaitDecoder(run: PreviewRun): Boolean {
        val ticket = run.ticket
        if (ticket != null) {
            var initialReady = 0
            var lastTotal = -1
            var started = System.nanoTime()
            while (true) {
                val buffer = coordinator.previewBufferState(ticket.ref)
                publishBuffer(run.work, buffer)
                if (buffer.headTailReady) break
                if (lastTotal != buffer.startupTotal) {
                    lastTotal = buffer.startupTotal
                    initialReady = buffer.startupReady
                    started = System.nanoTime()
                }
                val gained = buffer.startupReady - initialReady
                val left = buffer.startupTotal - buffer.startupReady
                val elapsed = (System.nanoTime() - started) / 1_000_000_000L
                val estimate = if (gained > 0 && left > 0 && elapsed >= 2)
                    " · 预计还需 ${(elapsed * left / gained).coerceAtLeast(1)} 秒" else ""
                updateState(run.work) { it.copy(statusHint = "索引分片 ${buffer.startupReady}/${buffer.startupTotal}$estimate") }
                if (buffer.budgetExhausted && !buffer.waitingForPlan) {
                    run.reason = PreviewEndReason.BYTE_BUDGET
                    updateState(run.work) { it.copy(statusHint = "预览预算不足以缓冲索引。可提高预算或继续下载后重试。") }
                    return false
                }
                delay(POLL_MS)
            }
            // Parse & cache container keyframe index off the coordinator mailbox and main thread.
            run.mediaIndex = try {
                coordinator.loadOrCachedMediaIndex(ticket.ref, run.extension)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.d("BtIndex", "Preview index parse fallback · ${DiagnosticLog.errorSummary(error)}")
                null
            }
            if (run.mediaIndex != null) {
                DiagnosticLog.i("BtIndex", "Preview keyframe index ready exact=${run.mediaIndex?.exact} " +
                    "syncs=${run.mediaIndex?.primaryVideo?.syncCount ?: 0}")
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
        updateState(run.work) { it.copy(statusHint = "正在打开视频…", waitingForData = false) }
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
        showDecoding(run.work)
        val count = run.targetCount
        val ref = run.ticket?.ref
        val durationUs = run.backend?.durationUs ?: run.mediaIndex?.durationMs?.takeIf { it > 0L }?.times(1_000L)

        // A verified local payload has no piece dependencies, but needs the same per-slot retries.
        val slotPlans = if (ref == null) {
            (0 until count).filterNot(run.cachedIndices::contains).map { index ->
                val time = durationUs?.let { previewSamplePoint(it, index, count) } ?: index * 1_000_000L
                PreviewSlotPlan(index, time, 0L, emptyList())
            }
        } else planPreviewSlots(
            count = count,
            fileOffset = run.fileOffsetBytes,
            fileSize = ref.sizeBytes,
            pieceLength = run.pieceLengthBytes.toInt().coerceAtLeast(1),
            durationUs = durationUs,
            mediaIndex = run.mediaIndex,
            cachedIndices = run.cachedIndices,
        )
        val startedAtMs = SystemClock.elapsedRealtime()
        for (plan in slotPlans) {
            run.telemetry[plan.slotIndex] = PreviewSlotTelemetry(
                slotIndex = plan.slotIndex,
                requestedAtMs = startedAtMs,
                plannedPieces = plan.plannedPieces,
            )
        }
        publishTelemetry(run)

        val result = runPreviewSlotScheduler(
            targetCount = count,
            slotPlans = slotPlans,
            cachedIndices = run.cachedIndices,
            updatePlan = { active -> if (ref != null) coordinator.planPreviewSlots(ref, active) },
            readBuffer = { requiredPieces, publish ->
                if (ref == null) PreviewSlotsBufferState(emptySet(), false, false) else {
                    val buffer = coordinator.previewBufferState(ref, pieces = requiredPieces)
                    if (publish) publishBuffer(run.work, buffer)
                    PreviewSlotsBufferState(buffer.verifiedPieces, buffer.budgetExhausted, buffer.waitingForPlan)
                }
            },
            onStatesChanged = { states -> updateState(run.work) { it.copy(slotStates = states) } },
            onReady = { showDecoding(run.work) },
            awaitMore = {
                updateState(run.work) {
                    if (ref == null) it.copy(statusHint = "正在重试未出图的位置…")
                    else it.copy(statusHint = "正在缓冲剩余采样分片…", waitingForData = true)
                }
                delay(POLL_MS)
            },
            decode = { slot -> decodeSlot(run, slot) },
            nowMs = SystemClock::elapsedRealtime,
        )

        if (result.budgetExhausted) run.reason = PreviewEndReason.BYTE_BUDGET
        val frames = run.work.frameCount.get()
        if (frames == count || (result.allAttempted && frames > 0 && result.terminalFailures == 0)) {
            run.reason = PreviewEndReason.COMPLETE
        } else if (!result.budgetExhausted && result.terminalFailures > 0 && run.frameError != null) {
            run.reason = PreviewEndReason.ERROR
        }
        if (frames == 0 && run.reason != PreviewEndReason.BYTE_BUDGET) {
            throw run.frameError ?: IOException("The system decoder returned no frames")
        }
    }

    private fun showDecoding(work: Active) =
        updateState(work) { it.copy(statusHint = "正在提取可用画面…", waitingForData = false) }

    private suspend fun decodeSlot(run: PreviewRun, slot: PreviewSlotPlan): PreviewSlotOutcome {
        currentCoroutineContext().ensureActive()
        val source = run.source
        val decoder = requireNotNull(run.backend)
        if (source != null) {
            val slotDeadlineNs = minOf(run.deadline, System.nanoTime() + SLOT_READ_BUDGET_NS)
            source.beginSlotRead(slotDeadlineNs)
        }
        val frame = try {
            decoder.frameAt(slot.requestUs)
        } catch (yield: PreviewSlotYieldException) {
            val actual = source?.snapshotSlotActualPieces().orEmpty()
            val missing = (yield.missingPieces + source?.snapshotSlotMissingPieces().orEmpty()).distinct()
            recordSlotTelemetry(run, slot, actual, yielded = true, published = false)
            DiagnosticLog.i("BtPreview", "Slot yield index=${slot.slotIndex} planned=${slot.plannedPieces} " +
                "missing=$missing actual=$actual reason=${yield.reason}")
            return PreviewSlotOutcome.YieldedMissing(missing, actual)
        } catch (error: Exception) {
            if (isReadCancellation(error, !currentCoroutineContext().isActive || source?.isClosed == true)) {
                throw CancellationException("Preview cancelled", error)
            }
            if (error is PieceUnavailable && error.reason == PieceFailure.BUDGET) {
                return PreviewSlotOutcome.BudgetExhausted
            }
            val missing = source?.snapshotSlotMissingPieces().orEmpty()
            val actual = source?.snapshotSlotActualPieces().orEmpty()
            if (missing.isNotEmpty() || source?.slotYielded == true) {
                // Platform MediaMetadataRetriever may wrap our IOException into a generic RuntimeException.
                recordSlotTelemetry(run, slot, actual, yielded = true, published = false)
                DiagnosticLog.i("BtPreview", "Slot yield(wrapped) index=${slot.slotIndex} planned=${slot.plannedPieces} " +
                    "missing=$missing actual=$actual")
                maybeRebuildDecoder(run)
                return PreviewSlotOutcome.YieldedMissing(missing, actual)
            }
            run.frameError = error
            val detail = source?.lastReadError ?: DiagnosticLog.errorSummary(error)
            DiagnosticLog.w("BtPreview", "Frame index=${slot.slotIndex} failed · $detail")
            recordSlotTelemetry(run, slot, actual, yielded = false, published = false)
            // A retriever can reject one HEVC keyframe after opening the video successfully.
            // Keep the diagnostic for the zero-frame case, but let other slots decode.
            if (error !is UnsupportedPreviewFormat) maybeRebuildDecoder(run)
            return PreviewSlotOutcome.RetryableError(detail, actual)
        } finally {
            source?.endSlotRead(run.deadline)
        }

        if (frame == null) {
            val missing = source?.snapshotSlotMissingPieces().orEmpty()
            val actual = source?.snapshotSlotActualPieces().orEmpty()
            if (missing.isNotEmpty() || source?.slotYielded == true) {
                recordSlotTelemetry(run, slot, actual, yielded = true, published = false)
                maybeRebuildDecoder(run)
                return PreviewSlotOutcome.YieldedMissing(missing, actual)
            }
            if (run.frameError == null) run.frameError = IOException("Decoder returned null frame")
            recordSlotTelemetry(run, slot, actual, yielded = false, published = false)
            return PreviewSlotOutcome.RetryableError("Decoder returned null frame", actual)
        }

        val actual = source?.snapshotSlotActualPieces().orEmpty()
        try {
            currentCoroutineContext().ensureActive()
            val timestamp = frame.presentationTimeUs / 1000
            val fingerprint = signature(frame.bitmap)
            if (run.work.frameCount.get() < run.targetCount && run.selection.accept(timestamp) { fingerprint }) {
                val output = writeFrame(requireNotNull(run.frameDirectory), frame.bitmap)
                val item = PreviewFrameItem(timestamp, Uri.fromFile(output), slot.slotIndex, fingerprint)
                val updatedFrames = publishFrameAndPersistPartial(run, item)
                run.work.frameCount.set(updatedFrames.size)
                recordSlotTelemetry(run, slot, actual, yielded = false, published = true)
            } else {
                recordSlotTelemetry(run, slot, actual, yielded = false, published = false)
            }
            return PreviewSlotOutcome.Succeeded(actual)
        } finally {
            frame.bitmap.recycle()
        }
    }

    private fun publishFrameAndPersistPartial(run: PreviewRun, item: PreviewFrameItem): List<PreviewFrameItem> {
        var latest = emptyList<PreviewFrameItem>()
        updateState(run.work) { job ->
            val nextFrames = (job.frames.filterNot { it.sampleIndex == item.sampleIndex } + item)
                .sortedWith(compareBy<PreviewFrameItem> { it.sampleIndex ?: Int.MAX_VALUE }.thenBy { it.timestampMs })
            latest = nextFrames
            job.copy(frames = nextFrames)
        }
        val directory = run.cacheDirectory
        if (directory != null && latest.isNotEmpty() && active === run.work && !run.work.cancelRequested) {
            try {
                // Atomic partial manifest update on the same serial decoding path.
                PreviewFrameCache.write(directory, latest, complete = false)
            } catch (error: Exception) {
                DiagnosticLog.w("BtPreview", "Partial frame cache write failed · ${DiagnosticLog.errorSummary(error)}")
            }
        }
        return latest
    }

    private fun recordSlotTelemetry(
        run: PreviewRun,
        slot: PreviewSlotPlan,
        actualPieces: List<Int>,
        yielded: Boolean,
        published: Boolean,
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val prev = run.telemetry[slot.slotIndex] ?: PreviewSlotTelemetry(slot.slotIndex, nowMs, slot.plannedPieces)
        val mergedActual = (prev.actualPieces + actualPieces).distinct()
        val hit = slot.plannedPieces.isNotEmpty() && mergedActual.any { it in slot.plannedPieces }
        val next = prev.copy(
            plannedPieces = slot.plannedPieces,
            actualPieces = mergedActual,
            hit = hit || prev.hit,
            yieldCount = prev.yieldCount + if (yielded) 1 else 0,
            firstPublishedAtMs = prev.firstPublishedAtMs ?: if (published) nowMs else null,
        )
        run.telemetry[slot.slotIndex] = next
        publishTelemetry(run)
        DiagnosticLog.i(
            "BtPreview",
            "Slot index=${slot.slotIndex} targetUs=${slot.requestUs} planned=${slot.plannedPieces} " +
                "actual=$mergedActual hit=${next.hit} yields=${next.yieldCount} published=$published",
        )
    }

    private fun publishTelemetry(run: PreviewRun) {
        val list = run.telemetry.values.sortedBy { it.slotIndex }
        updateState(run.work) { it.copy(slotTelemetry = list) }
    }

    private fun maybeRebuildDecoder(run: PreviewRun) {
        val source = run.source ?: return
        if (source.isClosed || run.work.cancelRequested || run.decoderRebuilds >= MAX_DECODER_REBUILDS) return
        run.decoderRebuilds++
        DiagnosticLog.i("BtPreview", "Rebuilding preview decoder attempt=${run.decoderRebuilds}")
        // Keep the current decoder usable if opening its replacement hits another missing piece.
        val previous = run.backend
        var fresh: PreviewBackend? = null
        try {
            fresh = backendFactory()
            source.setReadDeadline(minOf(run.deadline, System.nanoTime() + SLOT_READ_BUDGET_NS))
            fresh.open(source)
            run.backend = fresh
        } catch (error: Exception) {
            runCatching { fresh?.close() }
            if (isReadCancellation(error, source.isClosed || run.work.cancelRequested)) throw error
            DiagnosticLog.w("BtPreview", "Decoder rebuild failed · ${DiagnosticLog.errorSummary(error)}")
            return
        } finally {
            source.setReadDeadline(run.deadline)
        }
        runCatching { previous?.close() }
    }

    private suspend fun finishFailure(run: PreviewRun, error: Exception) {
        val work = run.work
        val closing = work.cancelRequested || run.source?.isClosed == true ||
            (!currentCoroutineContext().isActive && error !is TimeoutCancellationException)
        when {
            work.timeoutHint != null -> run.reason = PreviewEndReason.DEADLINE
            error is PreviewBlockedByPlayback -> run.reason = PreviewEndReason.PLAYBACK_ACTIVE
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
                    val complete = run.reason == PreviewEndReason.COMPLETE && job.frames.size >= run.targetCount
                    PreviewFrameCache.write(directory, job.frames, complete)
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
                // Stale-job guard: never overwrite state if a newer preview session has already started.
                if (active === run.work) {
                    mutableState.value = run.failure?.let { PreviewState.Failed(run.file, it) }
                        ?: PreviewState.Finished(
                            job.copy(
                                endReason = run.reason,
                                statusHint = run.work.timeoutHint ?: job.statusHint,
                                waitingForData = false,
                            ),
                        )
                }
            }
        }
    }

    private suspend fun finishBuffer(run: PreviewRun) {
        val ref = run.ticket?.ref ?: return
        try {
            val buffer = coordinator.previewBufferState(ref)
            publishBuffer(run.work, buffer)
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
        var revision: Long? = null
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
            buffer?.let { publishBuffer(work, it) }
            val frameCount = work.frameCount.get()
            if (frameCount > frames || (revision != null && buffer != null && buffer.progressRevision > revision)) {
                lastProgress = now
            }
            frames = frameCount
            if (buffer != null) revision = buffer.progressRevision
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

    private fun publishBuffer(work: Active, buffer: PreviewBufferState) = updateState(work) {
        it.copy(
            pieceLengthBytes = buffer.pieceLengthBytes,
            downloadBytesPerSecond = buffer.bytesPerSecond,
            budgetBytesUsed = buffer.chargedBytes,
            expandedHeadTailBudgetBytes = buffer.expandedStartupBytes,
        )
    }

    private fun updateState(work: Active, update: (PreviewJobState) -> PreviewJobState) {
        if (active !== work) return
        mutableState.update { state ->
            if (active === work && state is PreviewState.Running) PreviewState.Running(update(state.job)) else state
        }
    }

    private fun previewFailure(
        stage: String, error: Throwable, source: RangePreviewDataSource?, extension: String,
    ): EngineError {
        val summary = DiagnosticLog.errorSummary(error)
        val readFailure = source?.lastReadError?.takeUnless { it == summary }
        val detail = if (readFailure == null) summary else "$summary · $readFailure"
        val hadReadError = source?.lastReadError != null || source?.hadReadError == true
        if (isPreviewFormatFailure(stage, error, extension, hadReadError)) {
            return EngineError("PREVIEW_UNSUPPORTED", "系统解码器无法预览此视频（$detail）。请尝试直接播放。")
        }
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
        var mediaIndex: ContainerMediaIndex? = null
        var fileOffsetBytes: Long = 0L
        var pieceLengthBytes: Long = 0L
        var decoderRebuilds = 0
        val targetCount = PreviewJobState(file).targetCount
        val cachedIndices = mutableSetOf<Int>()
        val selection = PreviewFrameSelection()
        val telemetry = linkedMapOf<Int, PreviewSlotTelemetry>()
    }

    private companion object {
        const val POLL_MS = 250L
        const val STALL_NS = 25_000_000_000L
        const val SLOT_READ_BUDGET_NS = 4_000_000_000L // 4s per-slot read budget (within 3-5s spec)
        const val MAX_DECODER_REBUILDS = 2
        fun timeLeftMs(deadline: Long) = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1)
    }
}

private val PLATFORM_LIMITED_CONTAINERS = setOf("avi", "flv", "rmvb", "vob", "wmv")
private val PLATFORM_OPEN_LIMITS = setOf("mpg", "mpeg", "rm", "asf", "mxf")

// Only classify a failed decoder operation. Never skip a platform that can decode this file.
internal fun isPreviewFormatFailure(
    stage: String, error: Throwable, extension: String, hadReadError: Boolean,
): Boolean {
    if (hadReadError || error is CancellationException || error is InterruptedIOException ||
        error is PieceUnavailable || error is PreviewSlotYieldException ||
        error is FileNotFoundException || error is SecurityException
    ) return false
    // Some retrievers reject setDataSource with just a RuntimeException. Keep later failures
    // (e.g. writing a decoded bitmap) retryable when this device did open the container.
    if (stage == "打开解码器" && error is RuntimeException && extension in PLATFORM_OPEN_LIMITS) return true
    return error is UnsupportedPreviewFormat ||
        ((stage == "打开解码器" || stage == "抽帧") && extension in PLATFORM_LIMITED_CONTAINERS)
}

internal class PreviewSlotYieldException(
    val missingPieces: List<Int>,
    val reason: String,
) : IOException("Preview slot yielded: $reason")

private class RangePreviewDataSource(
    private val client: OkHttpClient,
    private val url: String,
    private val sizeBytes: Long,
    private val deadline: Long,
    private val cache: PreviewBlockCache,
    private val pieceLength: Long,
    private val fileOffsetBytes: Long,
) : PreviewDataSource() {
    private val closed = AtomicBoolean()
    val isClosed: Boolean get() = closed.get()
    private val pending = AtomicReference<Call?>()
    @Volatile var lastReadError: String? = null
        private set
    @Volatile var hadReadError = false
        private set
    @Volatile private var readDeadline = deadline
    @Volatile private var slotMode = false
    @Volatile var slotYielded = false
        private set
    private val slotActualPieces = LinkedHashSet<Int>()
    private val slotMissingPieces = LinkedHashSet<Int>()

    init {
        require(pieceLength > 0)
    }

    private fun absolutePieceAt(position: Long): Int =
        ((fileOffsetBytes + position) / pieceLength).toInt()

    @Synchronized
    fun beginSlotRead(slotDeadlineNs: Long) {
        lastReadError = null
        slotMode = true
        slotYielded = false
        slotActualPieces.clear()
        slotMissingPieces.clear()
        setReadDeadline(slotDeadlineNs)
    }

    @Synchronized
    fun endSlotRead(restoreDeadlineNs: Long) {
        slotMode = false
        readDeadline = minOf(deadline, restoreDeadlineNs)
        // Ensure any dangling in-flight call from a yielded slot is aborted cleanly.
        if (slotYielded) pending.getAndSet(null)?.cancel()
    }

    @Synchronized
    fun snapshotSlotActualPieces(): List<Int> = slotActualPieces.toList()

    @Synchronized
    fun snapshotSlotMissingPieces(): List<Int> = slotMissingPieces.toList()

    override fun setReadDeadline(deadlineNs: Long) { readDeadline = minOf(deadline, deadlineNs) }

    override fun getSize(): Long = sizeBytes

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed.get()) {
            throw PieceUnavailable("Preview source closed", PieceFailure.CANCELLED)
        }
        if (slotMode && slotYielded) {
            throw PreviewSlotYieldException(slotMissingPieces.toList(), "slot already yielded")
        }
        if (position in 0 until sizeBytes && size > 0) {
            val firstPiece = absolutePieceAt(position)
            val lastByte = (position + size - 1L).coerceAtMost(sizeBytes - 1L)
            val lastPiece = absolutePieceAt(lastByte)
            for (p in firstPiece..lastPiece) slotActualPieces.add(p)
        }
        return cache.read(position, buffer, offset, size, ::load)
    }

    private fun load(position: Long, count: Int, buffer: ByteArray, offset: Int): Int {
        val startedNs = System.nanoTime()
        val last = position + count - 1
        val piece = absolutePieceAt(position)
        val remainingMs = ((readDeadline - startedNs) / 1_000_000L).coerceAtLeast(1L)
        val builder = Request.Builder().url(url).header("Range", "bytes=$position-$last")
        if (slotMode) {
            builder.header("X-Bt-Preview-Wait-Ms", remainingMs.coerceIn(1_000L, 5_000L).toString())
        }
        val request = builder.build()
        while (!closed.get() && System.nanoTime() - readDeadline < 0) {
            val result = readRange(request, position, last, piece, buffer, offset, startedNs)
            if (result != null) return result
            // In slot mode, a 503 wait yields immediately so ready slots can jump ahead!
            if (slotMode) {
                slotMissingPieces.add(piece)
                slotYielded = true
                throw PreviewSlotYieldException(slotMissingPieces.toList(), "wait piece=$piece")
            }
        }
        if (isClosed) throw PieceUnavailable("Preview source closed", PieceFailure.CANCELLED)
        if (slotMode) {
            slotMissingPieces.add(piece)
            slotYielded = true
            throw PreviewSlotYieldException(slotMissingPieces.toList(), "slot budget piece=$piece")
        }
        lastReadError = readError(piece, startedNs, "Preview read timed out")
        hadReadError = true
        throw IOException("Preview read timed out")
    }

    private fun readRange(
        request: Request, position: Long, last: Long, piece: Int, buffer: ByteArray, offset: Int, startedNs: Long,
    ): Int? {
        val call = client.newCall(request)
        pending.set(call)
        if (closed.get()) call.cancel()
        call.timeout().deadlineNanoTime(readDeadline)
        try {
            return call.execute().use { response ->
                val resultHeader = response.header("X-Bt-Preview-Result")
                if (response.code == 503 && resultHeader == "budget") {
                    throw PieceUnavailable("Preview byte budget exhausted", PieceFailure.BUDGET)
                }
                if (response.code == 503 && resultHeader == "wait") return@use null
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
        } catch (error: PieceUnavailable) {
            throw error
        } catch (error: IOException) {
            if (isClosed) {
                DiagnosticLog.d("BtPreview", "Preview range read cancelled piece=$piece")
                throw PieceUnavailable("Preview source closed", PieceFailure.CANCELLED)
            }
            if (slotMode && (error is SocketTimeoutException || error is InterruptedIOException ||
                    System.nanoTime() - readDeadline >= 0)
            ) {
                call.cancel()
                slotMissingPieces.add(piece)
                slotYielded = true
                throw PreviewSlotYieldException(slotMissingPieces.toList(), "timeout piece=$piece")
            }
            lastReadError = readError(piece, startedNs, DiagnosticLog.errorSummary(error))
            hadReadError = true
            throw error
        } finally {
            pending.compareAndSet(call, null)
        }
    }

    private fun readError(piece: Int, startedNs: Long, detail: String): String =
        "Preview read piece=$piece waitedMs=${(System.nanoTime() - startedNs) / 1_000_000} · $detail"

    override fun close() {
        closed.set(true)
        pending.getAndSet(null)?.cancel()
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+)""")
    }
}
