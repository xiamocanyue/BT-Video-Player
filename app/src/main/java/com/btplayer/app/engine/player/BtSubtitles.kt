package com.btplayer.app.engine.player

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.data.settings.BtSubtitlePreference
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.engine.bt.TorrentCoordinator
import com.btplayer.app.engine.bt.TorrentReadRef
import com.btplayer.app.engine.bt.sameStemCompanions
import java.io.File
import java.io.IOException
import java.text.Normalizer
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

// Treat brackets and "+" like dots in [CHS], 【CHT】 or (CHS+ENG), never split inside a word.
private const val tagSeparator = """[.\s_&+\p{Ps}\p{Pe}-]"""
private const val chineseCode = "(?:zh|zho|chi)"

private fun bilingual(first: String, second: String) =
    "(?:$first$second|$second$first)(?:[双雙][语語字])?"

private fun languageTag(codes: String, names: String) =
    Regex("""(?:^|$tagSeparator)(?:$codes)(?:$|$tagSeparator)|$names""")

// Keep single characters on the token side so that words such as 简介 or 英雄 are not language tags.
private val simplified = languageTag(
    "chs|zhs|$chineseCode[-_.]?(?:cn|hans|sg)|sc|[简簡]|${bilingual("[简簡]", "[英日]")}", "简体|簡體|简中|簡中",
)
private val traditional = languageTag(
    "cht|zht|$chineseCode[-_.]?(?:tw|hant|hk|mo)|tc|繁|${bilingual("繁", "[英日]")}", "繁体|繁體|繁中",
)
private val chinese = languageTag("$chineseCode|chinese|${bilingual("中", "[英日]")}", "中文")
private val english = languageTag("en|eng|english|英|${bilingual("英", "[简簡繁中日]")}", "英文|英语|英語")

// Release names may join two three-letter codes into one token. Split only
// complete pairs, leaving the existing language and preference rules in charge.
private val joinedBilingualCode = Regex(
    """(^|$tagSeparator)(?:ch[st](?:eng|jpn)|(?:eng|jpn)ch[st])(?=$|$tagSeparator)""",
)

private fun languageRank(suffix: String, preference: BtSubtitlePreference): Int {
    val text = Normalizer.normalize(suffix, Normalizer.Form.NFKC).lowercase()
        .replace(joinedBilingualCode) { it.value.dropLast(3) + "." + it.value.takeLast(3) }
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

internal data class BtSubtitleTarget(val file: TorrentFileRef, val srtOnly: Boolean) {
    val extensions = if (srtOnly) setOf("srt") else SubtitleCharsetHelper.extensions
}

internal fun btSubtitleCandidates(
    target: BtSubtitleTarget,
    files: List<TorrentFileLayout>,
    preference: BtSubtitlePreference,
    remembered: SavedSubtitle.Bt? = null,
): List<BtSubtitle> {
    val video = target.file
    val stem = files.getOrNull(video.fileIndex)?.relativePath?.substringBeforeLast('.') ?: return emptyList()
    val ranked = sameStemCompanions(files, video.fileIndex).map { files[it] }.filter {
        it.sizeBytes in 1L..SubtitleCharsetHelper.MAX_FILE.toLong() &&
            it.relativePath.substringAfterLast('.').lowercase() in target.extensions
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

internal suspend fun readPartFileSubtitle(
    name: String,
    ref: TorrentReadRef,
    helper: SubtitleCharsetHelper,
    readVerified: suspend (TorrentReadRef, Long, Int) -> ByteArray,
): SubtitleSource? = ref.use {
    if (!ref.lifetime.isActive || ref.sizeBytes !in 1L..SubtitleCharsetHelper.MAX_FILE.toLong()) return null
    val bytes = readVerified(ref, 0L, ref.sizeBytes.toInt())
    if (!ref.lifetime.isActive || bytes.size.toLong() != ref.sizeBytes) return null
    helper.readSource(bytes.inputStream(), name, false).takeIf { it.bytes.size == bytes.size && ref.lifetime.isActive }
}

// Cached ranges are only a notification. Re-check verified bytes and hold a read reference
// while reading. A piece can become available just before the disk write finishes.
internal suspend fun TorrentCoordinator.readBtSubtitle(
    file: TorrentFileRef,
    helper: SubtitleCharsetHelper,
): SubtitleSource = withContext(Dispatchers.IO) {
    for (attempt in 0..4) {
        if (attempt > 0) delay(250L * attempt)
        val payload = acquireCompletedPayload(file) {}
        if (payload == null) {
            // Paused downloads can have every subtitle byte without a standalone file.
            val (name, ref) = acquirePartFile(file, SubtitleCharsetHelper.MAX_FILE) ?: continue
            val source = readPartFileSubtitle(name, ref, helper, ::verifiedBytesForRef)
            if (source != null) return@withContext source
            continue
        }
        payload.ref.use { ref ->
            val source = payload.file.inputStream().use { helper.readSource(it, payload.file.name, false) }
            if (ref.lifetime.isActive && source.bytes.size.toLong() == ref.sizeBytes) return@withContext source
        }
    }
    throw IOException("BT subtitle is not available")
}
