package com.btplayer.app.ui.player

import com.btplayer.app.engine.source.normalizeWorkCode
import com.btplayer.app.engine.source.searchWorkCode
import com.btplayer.app.engine.source.workCodeQueries
import java.util.Locale

private val mediaExtension = Regex("""(?i)\.(mkv|mp4|mov|webm|avi|m4v|wmv|flv|rmvb|ts|m2ts|mpg|mpeg)$""")
private val technicalSuffix = Regex("""(?i)(?:^|[\s_])(?:480p|720p|1080[pi]|2160p|4k|bluray|web-dl|webrip|x26[45])(?=\b|_).*""")
private val hdrSuffix = Regex("""(?i)[\s_]+(?:\[HDR10\+?]|HDR10\+?)$""")
private val yearOrResolution = Regex(""".*-(?:19\d\d|20\d\d|480|720|1080|2160)$""")
private val installmentLabels = setOf("SEASON", "EPISODE", "EP", "PART", "DISC", "DISK", "CD", "VOL", "VOLUME")

private const val MAX_KEYWORD_LENGTH = 160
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
    val episode = subtitleBase(file).replace('_', ' ').trim()
    if (!episodeSuffix.matches(episode)) return subtitleKeyword(file.ifBlank { display })

    for (title in listOf(display, safeTitle(cardTitle))) {
        val name = subtitleBase(title).replace('_', ' ').trim()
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

private fun subtitleBase(title: String): String {
    if (title.contains("://") || title.startsWith("magnet:", true) || title == "BT Player") return ""
    return title.substringAfterLast('/').substringAfterLast('\\').take(512)
        .replace(mediaExtension, "").replace('.', ' ')
        .replace(technicalSuffix, "").trim()
        .replace(hdrSuffix, "")
}

internal fun subtitleKeyword(title: String): String {
    val base = subtitleBase(title)
    // An underscore can separate a multipart code's date and episode. Parse before cleaning free text.
    val code = searchWorkCode(base)?.takeUnless {
        // "Episode 12" can look like a code. Keep the title when it also names the show.
        it.matches(yearOrResolution) || (it.substringBefore('-') in installmentLabels && normalizeWorkCode(base) == null)
    }
    if (code != null) return numberedShowKeyword(base, code) ?: code
    return base.replace('_', ' ').trim().take(MAX_KEYWORD_LENGTH)
}

private val releaseTags = Regex("""\[[^\]]{1,80}]|【[^】]{1,80}】""")

private val spaces = Regex("""\s+""")
private fun withoutReleaseTags(value: String) = releaseTags.replace(value, " ").trim().replace(spaces, " ")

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
    val clean = withoutReleaseTags(keyword)
    val base = subtitleBase(clean)
    val code = normalizeWorkCode(base)
    val show = if (code == null) base.replace(episodeSuffix, "").trim() else ""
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
