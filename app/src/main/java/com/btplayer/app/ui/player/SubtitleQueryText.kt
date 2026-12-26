package com.btplayer.app.ui.player

import com.btplayer.app.engine.bt.videoExtensions
import com.btplayer.app.engine.source.ambiguousSubtitleTitle
import com.btplayer.app.engine.source.extractWorkCodes
import com.btplayer.app.engine.source.normalizeWorkCode
import com.btplayer.app.engine.source.searchWorkCode
import com.btplayer.app.engine.source.subtitleInstallmentLabels
import com.btplayer.app.engine.source.workCodeQueries
import java.util.Locale

private val releaseTags = Regex("""\[[^\]]{1,80}]|【[^】]{1,80}】""")
private const val technicalMarker = """480p|720p|1080[pi]|2160p|4k|bluray|web-dl|webrip|x26[45]"""
private val technicalTag = Regex("""(?i)(?<![a-z0-9])(?:$technicalMarker|hevc|avc|av1|10bit|hdr10)(?![a-z0-9])""")
// Consume complete tags before looking for an unbracketed suffix. Splitting
// "[WEB-DL 1080p]" at the space would hide an earlier [02] from the episode parser.
private val tagOrTechnicalSuffix = Regex(
    """(?i)(${releaseTags.pattern})|(?:^|[\s_])(?:$technicalMarker)(?=\b|_).*""",
)
private val hdrSuffix = Regex("""(?i)[\s_]+(?:\[HDR10\+?]|HDR10\+?)$""")
private val episodeCodecSuffix = Regex("""(?i)(?:[\s_]+(?:hevc|avc|av1|10bit|hdr10\+?))+$""")
private val yearOrResolution = Regex(""".*-(?:19\d\d|20\d\d|480|720|1080|2160)$""")

private const val MAX_KEYWORD_LENGTH = 160
// Treat S01.E02 as a single installment before matching a bare BT episode,
// removing bracketed tags or offering a show-only retry.
private val splitSeasonEpisode = Regex("""(?i)(^|[\s_\[【])S(\d{1,2})(?:[\s_]+|-)E(\d{1,3})(?=$|[\s_\]】])""")
private val seasonSuffix = Regex("""(?i)(?:^|\s)(?:S|Season\s*)(\d{1,2})$""")
private val installmentNumber = Regex("""\d+""")
private val episodeSuffix = Regex(
    """(?i)(?:^|\s|(?=第))(S\d{1,2}E\d{1,3}|(?:EP?|Episode)[ -]?\d{1,3}|第\d{1,3}[集话話]|\d{1,3})$""",
)

// Detail and history may repeat the file name, while preview may supply the private task ID.
internal fun torrentSubtitleKeyword(
    fileName: String?, displayTitle: String, torrentId: String, cardTitle: String?,
): String {
    fun safeTitle(value: String?): String = value?.trim()?.takeUnless {
        it.contains(torrentId, ignoreCase = true)
    }.orEmpty()

    val file = safeTitle(fileName)
    val display = safeTitle(displayTitle)
    fun episodeTitle(value: String): String {
        val base = subtitleBase(value).replace('_', ' ').trim()
        bracketedEpisodeKeyword(base)?.let { return it }
        return cleanEpisodeTags(base)
    }
    val episode = episodeTitle(file)
    if (!episodeSuffix.matches(episode)) return subtitleKeyword(file.ifBlank { display })

    for (title in listOf(display, safeTitle(cardTitle))) {
        val name = episodeTitle(title)
        // In a collection title, the number in "Season 01" belongs to the
        // season. Comparing it with the current episode would discard the show.
        val season = seasonSuffix.find(name)
        if (season != null) {
            val show = name.take(season.range.first).trimEnd()
            if (show.isEmpty() || isResolution(episode)) continue
            val number = season.groupValues[1].padStart(2, '0')
            // The validated file label has one number, or two in SxxEyy.
            val parts = installmentNumber.findAll(episode).map { it.value.padStart(2, '0') }.toList()
            if (parts.size == 2 && parts.first() != number) continue
            return episodeKeyword(show, "S${number}E${parts.last()}")
        }
        val suffix = episodeSuffix.find(name)
        if (suffix != null && !suffix.groupValues[1].equals(episode, ignoreCase = true)) continue
        // Compose after cleaning: parsing "Sample Show 02" as a work code would drop "Sample".
        val show = name.substring(0, suffix?.range?.first ?: name.length).trimEnd()
        if (show.isNotBlank()) return episodeKeyword(show, episode)
    }
    return subtitleKeyword(file)
}

private fun episodeKeyword(show: String, episode: String) =
    show.take(MAX_KEYWORD_LENGTH - episode.length - 1).trimEnd() + " " + episode

private fun isResolution(value: String) = value == "480" || value == "720"

// A release tag may hide the episode in "[Group] 02 [1080p]". Without a
// technical marker, "[Orbit] 02" may instead contain the only show title.
private fun cleanEpisodeTags(base: String, removedTechnicalTag: Boolean = false): String {
    val tags = releaseTags.findAll(base).toList()
    if (!removedTechnicalTag && tags.none { technicalTag.containsMatchIn(it.value) }) return base
    if (tags.any { isEpisodeTag(it) || extractWorkCodes(it.value).isNotEmpty() }) return base
    val clean = withoutReleaseTags(base)
    return if (clean.isBlank() || isResolution(clean)) base else clean
}

private fun subtitleBase(title: String): String {
    if (title.contains("://") || title.startsWith("magnet:", true) || title == "BT Player") return ""
    val name = title.substringAfterLast('/').substringAfterLast('\\').take(512)
    val stem = if (name.substringAfterLast('.', "").lowercase() in videoExtensions) name.substringBeforeLast('.') else name
    val base = stem.replace('.', ' ')
        .replace(tagOrTechnicalSuffix, "$1").trim()
        .replace(hdrSuffix, "")
        .replace(splitSeasonEpisode, "$1S$2E$3")
    // A bracketed release tag may hide another codec, as in "[02].HEVC.[1080p]".
    // Walk backwards without removing episode tags or work codes from the middle.
    var removedTag = false
    var prefix = base.replace(episodeCodecSuffix, "")
    for (tag in releaseTags.findAll(prefix).toList().asReversed()) {
        if (tag.range.last != prefix.lastIndex || !technicalTag.containsMatchIn(tag.value) ||
            extractWorkCodes(tag.value).isNotEmpty()
        ) break
        removedTag = true
        prefix = prefix.take(tag.range.first).trimEnd { it.isWhitespace() || it == '_' }
            .replace(episodeCodecSuffix, "")
    }
    // Codec names can also be title words. Only strip the suffix for an episode.
    if (prefix == base) return base
    val candidate = if (removedTag) cleanEpisodeTags(prefix, removedTechnicalTag = true) else prefix
    val episode = candidate.replace('_', ' ').trim()
    if (isResolution(episode)) return base
    return if (episodeSuffix.containsMatchIn(episode) || bracketedEpisodeKeyword(episode) != null) candidate else base
}

internal fun subtitleKeyword(title: String): String {
    val base = subtitleBase(title)
    bracketedEpisodeKeyword(base.replace('_', ' '))?.let { return it }
    // An underscore can separate a multipart code's date and episode. Parse before cleaning free text.
    val code = searchWorkCode(base)?.takeUnless {
        // "Episode 12" can look like a code. Keep the title when it also names the show.
        it.matches(yearOrResolution) || (it.substringBefore('-') in subtitleInstallmentLabels && normalizeWorkCode(base) == null)
    }
    if (code != null) return numberedShowKeyword(base, code) ?: code
    return base.replace('_', ' ').trim().take(MAX_KEYWORD_LENGTH)
}

private val spaces = Regex("""\s+""")
private fun withoutReleaseTags(value: String) = releaseTags.replace(value, " ").trim().replace(spaces, " ")

private fun isEpisodeTag(tag: MatchResult) = episodeSuffix.matches(tag.value.drop(1).dropLast(1).trim())

// Extract the episode before stripping release tags. Only accept a single
// episode at the end of the title, optionally followed by other bracketed tags.
private fun bracketedEpisodeKeyword(base: String): String? {
    val match = releaseTags.findAll(base).singleOrNull(::isEpisodeTag) ?: return null
    val episode = match.value.drop(1).dropLast(1).trim()
    if (isResolution(episode)) return null
    if (withoutReleaseTags(base.substring(match.range.last + 1)).isNotEmpty()) return null
    if (searchWorkCode(base.removeRange(match.range)) != null) return null
    val prefix = base.take(match.range.first).trimEnd(' ', '-')
    if (prefix.isEmpty()) return episode
    val show = withoutReleaseTags(prefix)
    if (show.isEmpty() || episodeSuffix.containsMatchIn(show)) return null
    return episodeKeyword(show, episode)
}

// "Sample Show 02" contains SHOW-02 only because the last word sits next to the episode.
// Require a preceding title and a separate number, keeping standalone and explicit codes intact.
private val numberedShow = Regex(
    """(.+ ([A-Za-z]{2,12})) (?:- )?([0-9]{2,3})(?: (?i:HEVC|AVC|AV1|10bit)\b.*)?""",
)

private fun numberedShowKeyword(base: String, code: String): String? {
    val clean = withoutReleaseTags(base.replace('_', ' '))
    val (show, lastWord, number) = numberedShow.matchEntire(clean)?.destructured ?: return null
    if (!code.equals("$lastWord-$number", ignoreCase = true)) return null
    return episodeKeyword(show, number)
}

internal fun subtitleRetryKeywords(keyword: String): List<String> {
    val parsed = subtitleBase(keyword)
    val raw = bracketedEpisodeKeyword(parsed.replace('_', ' ')) ?: withoutReleaseTags(parsed)
    // Parse explicit codes before replacing episode separators, as in automatic search.
    val code = normalizeWorkCode(raw)
    val title = raw.replace('_', ' ')
    val base = if (code == null && episodeSuffix.containsMatchIn(title)) title else raw
    val show = if (code == null) base.replace(episodeSuffix, "").trim() else ambiguousSubtitleTitle(base).orEmpty()
    val variants = code?.let(::workCodeQueries).orEmpty()
    return (listOf(base, show) + variants)
        .filter { it.isNotBlank() && it != keyword && it.length <= MAX_KEYWORD_LENGTH }
        .distinct().take(3)
}

private val chineseLabels = setOf("中文", "简体中文", "繁体中文")
private val chineseTagAlias = Regex("""^(zh|zho|chi)[.．]?(cn|sg|tw|hk|mo|hans|hant)$""", RegexOption.IGNORE_CASE)

internal fun subtitleLanguage(code: String?): String {
    val tag = code?.trim()?.takeIf { it.isNotEmpty() }?.replace('_', '-') ?: return "未知语言"
    // Subscription rules may supply display names instead of language codes. Match whole fields only.
    when (tag.lowercase().replace('簡', '简').replace('體', '体')) {
        "简", "简中", "简体", "简体中文", "中文简体", "中文(简体)", "中文（简体）" -> return "简体中文"
        "繁", "繁中", "繁体", "繁体中文", "中文繁体", "中文(繁体)", "中文（繁体）" -> return "繁体中文"
        "中文", "chinese" -> return "中文"
    }
    val locale = Locale.forLanguageTag(chineseTagAlias.replace(tag.take(32), "$1-$2"))
    return when (locale.language) {
        "chs", "zhs" -> "简体中文"
        "cht", "zht" -> "繁体中文"
        "zhe" -> "中文"
        "zh", "chi", "zho" -> when (locale.script) {
            "Hans" -> "简体中文"
            "Hant" -> "繁体中文"
            "" -> when (locale.country) {
                "CN", "SG" -> "简体中文"
                "TW", "HK", "MO" -> "繁体中文"
                else -> "中文"
            }
            else -> "中文"
        }
        "en", "eng" -> "英语"
        "ja", "jpn" -> "日语"
        "ko", "kor" -> "韩语"
        else -> locale.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE).ifBlank { tag.take(16) }
    }
}

internal fun subtitleLanguageFilters(labels: List<String>): List<String> {
    val distinct = labels.toSet()
    val chinese = chineseLabels.filter { it in distinct }
    return buildList {
        add("全部")
        if (chinese.isNotEmpty()) add("中文")
        // Only add narrower filters when they actually reduce the Chinese results.
        if (chinese.size > 1) addAll(chinese - "中文")
        if ("英语" in distinct) add("英语")
        if ("日语" in distinct) add("日语")
        addAll(distinct - chineseLabels - setOf("英语", "日语", "全部"))
    }
}

internal fun matchesSubtitleLanguage(label: String, filter: String): Boolean =
    filter == "全部" || label == filter || (filter == "中文" && label in chineseLabels)
