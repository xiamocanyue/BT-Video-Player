package com.btplayer.app.engine.bt

import android.util.Log
import com.btplayer.app.core.model.DownloadDiagnostics
import com.btplayer.app.core.model.PieceWaitReport
import com.btplayer.app.core.model.PieceWaitResult
import com.btplayer.app.core.model.RuntimeTransferStats
import com.btplayer.app.core.model.TorrentEngineDiagnostics
import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import com.btplayer.app.core.model.downloadReport
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import com.btplayer.app.engine.player.ContainerSeekIndex
import com.btplayer.app.engine.player.IndexedContainer
import com.btplayer.app.ui.settings.formatEngineDiagnosticsReport
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.libtorrent4j.Priority

internal fun cancelledReadLogsDebugAndTimeoutLogsWarning() = runBlocking {
    suspend fun read(use: PieceUse, error: Exception?, closing: Boolean): Pair<PieceWaitReport, Pair<Int, String>> {
        val reports = mutableListOf<PieceWaitReport>()
        val messages = mutableListOf<Pair<Int, String>>()
        val wait = PieceReadWait(1, use, { reports.add(it) }, { level, message -> messages.add(level to message) })
        val failure = assertThrows<IOException> {
            wait.await(30, { 123 }, { closing }) {
                wait.waiting(123)
                if (error != null) throw error
                awaitCancellation()
            }
        }
        if (error == null) assertEquals(PieceFailure.DEADLINE, (failure as PieceUnavailable).reason)
        assertEquals(PieceWaitResult.WAITING, reports.first().result)
        return reports.last() to messages.single()
    }
    for (use in listOf(PieceUse.PREVIEW, PieceUse.PLAYBACK)) {
        for ((error, closing) in listOf(
            IOException("Canceled") to true,
            PieceUnavailable("Preview reference was closed", PieceFailure.CANCELLED) to false,
        )) {
            val (report, log) = read(use, error, closing)
            assertEquals(PieceWaitResult.CANCELLED, report.result)
            assertEquals(Log.DEBUG, log.first)
            check("piece=123" in log.second && "result=CANCELLED" in log.second)
        }
        val (report, log) = read(use, null, false)
        assertEquals(PieceWaitResult.TIMEOUT, report.result)
        assertEquals(Log.WARN, log.first)
        check(report.waitedMs >= 20 && "piece=123 waitedMs=${report.waitedMs}" in log.second)
        val (missing, warning) = read(use, PieceUnavailable("Missing piece"), false)
        assertEquals(PieceWaitResult.MISSING, missing.result)
        assertEquals(Log.WARN, warning.first)
        val (unexpected, unexpectedLog) = read(use, IOException("Canceled"), false)
        assertEquals(PieceWaitResult.MISSING, unexpected.result)
        assertEquals(Log.WARN, unexpectedLog.first)
    }
}

internal fun tailMoovSchedulesHeadAndActualIndexTogether() = runBlocking {
    val pieceLength = 512 * 1024
    val fileOffset = 128L
    fun boxHeader(name: String, size: Int) =
        ByteBuffer.allocate(8).putInt(size).put(name.toByteArray(Charsets.US_ASCII)).array()
    val ftypSize = 16
    val moovStart = 24 * pieceLength
    val moovSize = 18 * pieceLength
    val size = moovStart + moovSize
    // A sparse MP4 box fixture with a tail moov whose first piece is before the old four-MiB window.
    val headers = mapOf(
        0L to boxHeader("ftyp", ftypSize),
        ftypSize.toLong() to boxHeader("mdat", moovStart - ftypSize),
        moovStart.toLong() to boxHeader("moov", moovSize),
    )
    val container = requireNotNull(IndexedContainer.fromHeader(headers.getValue(0L)))
    val index = ContainerSeekIndex(size.toLong()) { offset, count ->
        assertEquals(8, count)
        headers.getValue(offset)
    }.locate(container)
    assertEquals(moovStart.toLong() until size.toLong(), index)
    val fallback = videoStartupRanges(fileOffset, size.toLong(), pieceLength)
    val startup = videoStartupRanges(fileOffset, size.toLong(), pieceLength, index)
    val indexFirst = PieceLocation.map(fileOffset, moovStart.toLong(), pieceLength).index
    val indexLast = PieceLocation.map(fileOffset, size - 1L, pieceLength).index
    check(fallback.none { indexFirst in it })
    check(startup.first().first == 0 && startup.last() == indexFirst..indexLast)
    for (preview in listOf(false, true)) {
        val scheduler = PieceScheduler(pieceLength)
        if (preview) {
            scheduler.registerPreview(1, pieceLength.toLong(), Long.MAX_VALUE)
            scheduler.planPreview(1, startup.flatMap { it.toList() }.associateWith { pieceLength }, headTail = true)
        } else {
            scheduler.openPlayback(1, 0, indexLast, fallback)
            scheduler.updatePlaybackStartup(1, startup)
        }
        val deadlines = mutableMapOf<Int, Int>()
        val plan = PiecePriorityPlan(Array(indexLast + 1) { Priority.DEFAULT }, emptySet())
        var changed = emptyMap<Int, Priority>()
        fun apply(verified: Set<Int> = emptySet()) =
            scheduler.apply(true, false, { it in verified }, { focus, pieces, force ->
                changed = plan.changes(focus, pieces, force)
            }, { piece, deadline ->
                if (deadline == null) deadlines.remove(piece) else deadlines[piece] = deadline
            }, nowNs = 1_000_000_000L)
        apply()
        assertEquals(Priority.TOP_PRIORITY, changed[0])
        assertEquals(Priority.TOP_PRIORITY, changed[indexFirst])
        assertEquals(Priority.TOP_PRIORITY, changed[indexLast])
        check(0 in deadlines && indexFirst in deadlines)
        check(scheduler.requestedRanges().any {
            indexFirst in it.pieces && it.priority == Priority.TOP_PRIORITY.swig().toInt() && it.deadlineMs != null
        })
        apply(setOf(0, indexFirst))
        check(0 !in deadlines && indexFirst !in deadlines)
        scheduler.closeRef(1)
        apply(setOf(0, indexFirst))
        check(deadlines.isEmpty() && scheduler.requestedRanges().isEmpty())
    }
}

internal fun previewProgressCountsOnlyTargetBlocksAndVerification() {
    val progress = PreviewProgress()
    val targets = setOf(3, 4)
    progress.update(targets, { false }, mapOf(5 to 8))
    assertEquals(0L, progress.revision)
    progress.update(targets, { false }, mapOf(3 to 1))
    progress.update(targets, { false }, mapOf(3 to 1, 5 to 100))
    assertEquals(1L, progress.revision)
    progress.update(targets, { false }, mapOf(3 to 2))
    progress.update(targets, { it == 3 }, emptyMap())
    assertEquals(3L, progress.revision)
    progress.update(setOf(4, 6), { it == 3 }, mapOf(3 to 80))
    progress.update(targets, { it == 3 }, emptyMap())
    assertEquals(3L, progress.revision)
}

internal fun aboutDiagnosticsIncludeEachDownloadWithoutRawIds() {
    val first = TorrentRuntimeDiagnostics(
        "private-task-A", RuntimeTransferStats(), 0, null, null, false, 0, 0, emptySet(), null, null, 0, 0,
        DownloadDiagnostics(2048, 4096, 4, 8, recentWait = PieceWaitReport(0, 5, 600, PieceWaitResult.TIMEOUT)),
    )
    val second = first.copy(torrentId = "private-task-B", download = DownloadDiagnostics(32, 64, 1, 2))
    val report = formatEngineDiagnosticsReport(
        TorrentEngineDiagnostics(torrents = listOf(first, second)),
        mapOf(first.torrentId to "Demo"),
    )
    check("1. Demo" in report && "2. 未命名任务" in report)
    check(first.downloadReport() in report.substringBefore("2. 未命名任务"))
    check(second.downloadReport() in report.substringAfter("2. 未命名任务"))
    check("private-task" !in report)
    check("下载诊断" !in formatEngineDiagnosticsReport(TorrentEngineDiagnostics(), emptyMap()))
}

internal fun periodicDownloadSamplesAreRateLimitedAndReportIsNumeric() {
    val limiter = DownloadLogSampler()
    assertEquals(1, limiter.next(listOf(1, 2), 1L))
    assertEquals(null, limiter.next(listOf(1, 2), 5_000_000_000L))
    assertEquals(2, limiter.next(listOf(1, 2), 5_000_000_001L))
    assertEquals(1, limiter.next(listOf(1, 2), 10_000_000_001L))
    val snapshot = TorrentRuntimeDiagnostics(
        "magnet:?xt=secret&tr=https://example.test/?token=secret", RuntimeTransferStats(
            downloadBytesPerSecond = 4096, uploadBytesPerSecond = 1024, connectedPeers = 3,
        ), 2, null, null, false, 0, 0, emptySet(), null, null, 0, 0,
        DownloadDiagnostics(2048, 4096, 4, 8, recentWait = PieceWaitReport(0, 5, 600, PieceWaitResult.TIMEOUT)),
    )
    val report = snapshot.downloadReport()
    check("4096 B/s" in report && "peer 3 · seed 2" in report && "4/8" in report && "分片 5 · 600 ms" in report)
    check(listOf("secret", "magnet:", "token", "example.test").none { it in report })
}
