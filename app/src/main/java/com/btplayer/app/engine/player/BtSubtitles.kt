package com.btplayer.app.engine.player

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.data.settings.BtSubtitlePreference
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.sameStemCompanions
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// A non-null choice without an automatic rank is explicit, including "subtitles off".
internal data class SubtitleChoice(val id: Long?, val file: File? = null, val autoRank: Int? = null)

internal data class BtSubtitle(val file: TorrentFileRef, val rank: Int, val preference: BtSubtitlePreference) {
    fun rememberedBy(saved: SavedSubtitle?) = saved is SavedSubtitle.Bt && saved.index == file.fileIndex

    fun shouldSelect(current: SubtitleChoice?, saved: SavedSubtitle? = null): Boolean {
        if (current != null && current.autoRank == null) return false
        if (rememberedBy(saved)) return true
        return preference != BtSubtitlePreference.MANUAL && (current == null || rank < requireNotNull(current.autoRank))
    }
}

private val simplified = Regex("""(?:^|[.\s_&-])(?:chs|zhs|zh[-_]?(?:cn|hans|sg)|sc)(?:$|[.\s_&-])|简体|簡體|简中|簡中""")
private val traditional = Regex("""(?:^|[.\s_&-])(?:cht|zht|zh[-_]?(?:tw|hant|hk)|tc)(?:$|[.\s_&-])|繁体|繁體|繁中""")
private val chinese = Regex("""(?:^|[.\s_&-])(?:zh|chi|zho|chinese)(?:$|[.\s_&-])|中文""")
private val english = Regex("""(?:^|[.\s_&-])(?:en|eng|english)(?:$|[.\s_&-])|英文|英语|英語""")

private fun languageRank(suffix: String, preference: BtSubtitlePreference): Int {
    val text = suffix.lowercase()
    return when {
        preference == BtSubtitlePreference.ENGLISH && english.containsMatchIn(text) -> 0
        preference == BtSubtitlePreference.TRADITIONAL && traditional.containsMatchIn(text) -> 0
        simplified.containsMatchIn(text) -> 1
        traditional.containsMatchIn(text) -> 2
        chinese.containsMatchIn(text) -> 3
        text.isEmpty() -> 4
        english.containsMatchIn(text) -> 5
        else -> 6
    }
}

internal fun btSubtitleCandidates(
    video: TorrentFileRef,
    files: List<TorrentFileLayout>,
    preference: BtSubtitlePreference,
    remembered: SavedSubtitle.Bt? = null,
): List<BtSubtitle> {
    val stem = files.getOrNull(video.fileIndex)?.relativePath?.substringBeforeLast('.') ?: return emptyList()
    val ranked = sameStemCompanions(files, video.fileIndex).map { files[it] }.filter {
        it.sizeBytes in 1L..SubtitleCharsetHelper.MAX_FILE.toLong() &&
            it.relativePath.substringAfterLast('.').lowercase() in SubtitleCharsetHelper.extensions
    }.sortedBy {
        languageRank(it.relativePath.substringBeforeLast('.').drop(stem.length), preference)
    }
    // A change of language preference can push the saved track beyond the watch limit.
    // Reserve the last slot only for an eligible match, keeping the normal order for reset.
    val savedRank = remembered?.let { saved -> ranked.indexOfFirst { it.fileIndex == saved.index } } ?: -1
    val watched = if (savedRank >= MAX_BT_SUBTITLE_TRACKS) {
        ranked.take(MAX_BT_SUBTITLE_TRACKS - 1) + ranked[savedRank]
    } else ranked.take(MAX_BT_SUBTITLE_TRACKS)
    return watched.mapIndexed { rank, file ->
        BtSubtitle(TorrentFileRef(video.torrentId, file.fileIndex), rank, preference)
    }
}

private const val MAX_BT_SUBTITLE_TRACKS = 12

// Wait independently, so a missing preferred language never blocks an already playable one.
// Each watch unsubscribes after completion. The consumer reads and decodes one file at a time.
internal fun completedBtSubtitles(
    candidates: List<BtSubtitle>,
    ranges: (TorrentFileRef) -> Flow<List<CachedRangeSegment>>,
): Flow<BtSubtitle> = channelFlow {
    for (candidate in candidates) launch {
        try {
            ranges(candidate.file).first { segments ->
                segments.singleOrNull()?.let { it.startFraction == 0f && it.endFraction == 1f } == true
            }
            send(candidate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // A removed file must not cancel the other watches.
        }
    }
}

// Cached ranges are only a notification. Re-check verified bytes and hold a read reference
// while reading. A piece can become available just before the disk write finishes.
internal suspend fun TorrentCoordinator.readBtSubtitle(
    file: TorrentFileRef,
    helper: SubtitleCharsetHelper,
): SubtitleSource = withContext(Dispatchers.IO) {
    for (attempt in 0..4) {
        if (attempt > 0) delay(250L * attempt)
        val payload = acquireCompletedPayload(file) {} ?: continue
        payload.ref.use { ref ->
            val source = payload.file.inputStream().use { helper.readSource(it, payload.file.name, false) }
            if (ref.lifetime.isActive && source.bytes.size.toLong() == ref.sizeBytes) return@withContext source
        }
    }
    throw IOException("BT subtitle is not available")
}
