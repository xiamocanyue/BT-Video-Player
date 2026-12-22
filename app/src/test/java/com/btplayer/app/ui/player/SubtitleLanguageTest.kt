package com.btplayer.app.ui.player

import com.btplayer.app.engine.assertEquals

internal fun subtitleLabelsRespectScriptBeforeRegion() {
    for (code in listOf("zh-CN", "zh_sg", "zh-Hans-TW", " ZH_hAnS ", "chs", "zho-Hans")) {
        assertEquals("简体中文", subtitleLanguage(code))
    }
    for (code in listOf("zh-TW", "zh_hk", "zh-MO", "zh-Hant-CN", "cht", "zht", "chi-Hant")) {
        assertEquals("繁体中文", subtitleLanguage(code))
    }
    for (code in listOf("zh", "chi", "zho", "zhe", "zh-Latn-CN", "zh-US")) {
        assertEquals("中文", subtitleLanguage(code))
    }
    assertEquals("未知语言", subtitleLanguage(null))
    assertEquals("未知语言", subtitleLanguage("  "))
    assertEquals("英语", subtitleLanguage("EN_us"))
    assertEquals("韩语", subtitleLanguage("kor"))
}

internal fun compactChineseSubtitleTagsStayInFilters() {
    val labels = listOf("ZHS", "zhHant", "zh", "en", "zhCN", "zhTW").map(::subtitleLanguage)
    fun indices(filter: String) = labels.indices.filter { matchesSubtitleLanguage(labels[it], filter) }
    assertEquals(listOf(0, 1, 2, 4, 5), indices("中文"))
    assertEquals(listOf(0, 4), indices("简体中文"))
    assertEquals(listOf(1, 5), indices("繁体中文"))
    assertEquals(listOf("全部", "中文", "简体中文", "繁体中文", "英语"), subtitleLanguageFilters(labels))
    for (prefix in listOf("zh", "chi", "zho")) {
        for (suffix in listOf("CN", "sg", "Hans", "TW", "hk", "MO", "Hant")) {
            assertEquals(subtitleLanguage("$prefix-$suffix"), subtitleLanguage(prefix + suffix))
        }
    }
    for (code in listOf("sc", "tc", "zhcnextra", "zhxx", "xzhhant")) {
        check(!matchesSubtitleLanguage(subtitleLanguage(code), "中文"))
    }
}

internal fun chineseSubtitleFiltersPreserveUnspecifiedResults() {
    val labels = listOf("ja", "zh-TW", null, "zh", "zh-CN", "en", "cht").map(::subtitleLanguage)
    assertEquals(listOf("全部", "中文", "简体中文", "繁体中文", "英语", "日语", "未知语言"),
        subtitleLanguageFilters(labels))
    fun indices(filter: String) = labels.indices.filter { matchesSubtitleLanguage(labels[it], filter) }
    assertEquals(labels.indices.toList(), indices("全部"))
    assertEquals(listOf(1, 3, 4, 6), indices("中文"))
    assertEquals(listOf(1, 6), indices("繁体中文"))
    assertEquals(listOf(4), indices("简体中文"))
    assertEquals(listOf(5), indices("英语"))
    assertEquals(listOf("全部", "中文"), subtitleLanguageFilters(listOf("繁体中文", "繁体中文")))
    assertEquals(listOf("全部", "中文", "简体中文"), subtitleLanguageFilters(listOf("简体中文", "中文")))
    assertEquals(listOf("全部", "日语"), subtitleLanguageFilters(listOf("日语")))
}
