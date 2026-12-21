package com.btplayer.app.ui.player

import com.btplayer.app.engine.source.normalizeWorkCode
import com.btplayer.app.engine.source.searchWorkCode
import java.util.Locale

private val mediaExtension = Regex("""(?i)\.(mkv|mp4|mov|webm|avi|m4v|wmv|flv|rmvb|ts|m2ts|mpg|mpeg)$""")
private val technicalSuffix = Regex("""(?i)(?:^|[\s_])(?:480p|720p|1080[pi]|2160p|4k|bluray|web-dl|webrip|x26[45])(?=\b|_).*""")
private val yearOrResolution = Regex(""".*-(?:19\d\d|20\d\d|480|720|1080|2160)$""")
private val installmentLabels = setOf("SEASON", "EPISODE", "EP", "PART", "DISC", "DISK", "CD", "VOL", "VOLUME")

// Home and preview may supply a collection title or the private task ID instead of an episode.
internal fun torrentSubtitleTitle(fileName: String?, displayTitle: String, torrentId: String): String =
    listOfNotNull(fileName, displayTitle).firstOrNull {
        it.isNotBlank() && !it.contains(torrentId, ignoreCase = true)
    }.orEmpty()

internal fun subtitleKeyword(title: String): String {
    if (title.contains("://") || title.startsWith("magnet:", true) || title == "BT Player") return ""
    val base = title.substringAfterLast('/').substringAfterLast('\\').take(512)
        .replace(mediaExtension, "").replace('.', ' ')
        .replace(technicalSuffix, "").trim()
    // An underscore can separate a multipart code's date and episode. Parse before cleaning free text.
    val code = searchWorkCode(base)?.takeUnless {
        // "Episode 12" can look like a code. Keep the title when it also names the show.
        it.matches(yearOrResolution) || (it.substringBefore('-') in installmentLabels && normalizeWorkCode(base) == null)
    }
    return (code ?: base.replace('_', ' ').trim()).take(160)
}

internal fun subtitleLanguage(code: String?): String = when (code?.lowercase()) {
    "zh", "chi", "zho", "zht", "zhe", "zh-cn", "zh-tw", "zh-hans", "zh-hant", "chs", "cht" -> "中文"
    "en", "eng" -> "英语"
    "ja", "jpn" -> "日语"
    "ko", "kor" -> "韩语"
    else -> code?.take(16)?.takeIf { it.isNotBlank() }?.let {
        Locale.forLanguageTag(it).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE).ifBlank { it }
    } ?: "未知语言"
}
