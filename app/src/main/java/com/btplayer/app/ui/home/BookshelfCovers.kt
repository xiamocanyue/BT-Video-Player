package com.btplayer.app.ui.home

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.data.db.TorrentFileEntity
import com.btplayer.app.domain.ProfileResult
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.engine.source.extractWorkCodes
import com.btplayer.app.engine.source.normalizeWorkCode
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun TorrentCardUiModel.needsOnlineCover(): Boolean =
    coverPath.isNullOrBlank() && retention == RetentionIntent.PINNED && inDownloadList &&
        lifecycle == TorrentLifecycle.READY && runBlock == null

// Be stricter than interactive search. Never submit free text, parent directories or ambiguous sets.
internal fun bookshelfCode(card: TorrentCardUiModel, files: List<TorrentFileEntity>): String? {
    val videos = files.asSequence().filter {
        it.torrentId == card.torrentId && it.selectedForDownload && !it.isPadding && isVideo(it.relativePath)
    }.map { it.relativePath.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.') }
    val candidates = linkedSetOf<String>()
    var hasVideo = false
    var explicit = false
    fun collect(name: String) {
        val text = Normalizer.normalize(name, Normalizer.Form.NFKC).uppercase(Locale.ROOT)
        for (code in extractWorkCodes(text)) {
            // Avoid turning e.g. "Holiday 2024", IMG_1234 or CD-02 into a background query.
            if (code.substringBefore('-') in nonWorkPrefixes) continue
            candidates += code
            if (code in text || code.startsWith("FC2-PPV-") || code.startsWith("1PONDO-")) explicit = true
        }
    }
    for (video in videos) {
        hasVideo = true
        collect(video)
        if (candidates.size > 1) return null
    }
    if (!hasVideo) return null
    collect(card.title.substringAfterLast('/').substringAfterLast('\\'))
    card.code?.let(::normalizeWorkCode)?.let {
        candidates += it
        explicit = true
    }
    return candidates.singleOrNull()?.takeIf { explicit }
}

private val nonWorkPrefixes = setOf("IMG", "VID", "MOV", "DSC", "CAM", "CD", "DVD", "DISC", "DISK", "EP", "HDR")

/** One queue per open shelf. Leaving the screen or disabling the option cancels the item effects. */
internal class BookshelfCovers(
    private val files: suspend (String) -> List<TorrentFileEntity>,
    private val profile: (String) -> Flow<ProfileResult>,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val queue = Mutex()
    private data class Entry(val at: Long, val cover: CoverRef?)
    private val recent = linkedMapOf<String, Entry>()

    suspend fun lookup(card: TorrentCardUiModel): CoverRef? = withContext(Dispatchers.IO) {
        if (!card.needsOnlineCover()) return@withContext null
        try {
            queue.withLock {
                val code = bookshelfCode(card, files(card.torrentId)) ?: return@withLock null
                recent[code]?.let { if (now() - it.at in 0 until 60_000) return@withLock it.cover }
                val result = profile(code).lastOrNull() as? ProfileResult.Found
                val cover = result?.media?.takeIf { it.code?.let(::normalizeWorkCode) == code }?.coverRef
                recent[code] = Entry(now(), cover)
                if (recent.size > 64) recent.remove(recent.keys.first())
                cover
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // Cover lookup must never interrupt download controls or expose the file name in logs.
        }
    }
}
