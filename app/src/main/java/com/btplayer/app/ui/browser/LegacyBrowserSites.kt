package com.btplayer.app.ui.browser

// Older versions saved a copy of every default on the first edit.
// Match all stored fields so renamed, recategorized and external sites survive upgrades.
private data class LegacySite(val name: String, val path: String, val category: String)

private val retiredSites = setOf(
    LegacySite("Knaben 聚合", "https://knaben.org/search/{keyword}/0/1/seeders", "GENERAL"),
    LegacySite("The Pirate Bay", "https://thepiratebay.org/search.php?q={keyword}", "GENERAL"),
    LegacySite("SolidTorrents", "https://solidtorrents.to/search?q={keyword}", "GENERAL"),
    LegacySite("Bitsearch", "https://bitsearch.to/search?q={keyword}", "GENERAL"),
    LegacySite("1337x", "https://1337x.to/search/{keyword}/1/", "GENERAL"),
    LegacySite("Nyaa", "https://nyaa.si/?f=0&c=0_0&q={keyword}", "ANIME"),
    LegacySite("动漫花园", "https://share.dmhy.org/topics/list?keyword={keyword}", "ANIME"),
    LegacySite("蜜柑计划", "https://mikanani.me/Home/Search?searchstr={keyword}", "ANIME"),
)

internal fun savedBrowserSite(
    name: String, path: String, external: Boolean, category: String, legacy: Boolean,
): SearchSiteTemplate? {
    if (legacy && !external && LegacySite(name, path, category) in retiredSites) return null
    val current = SiteCategory.entries.firstOrNull { it.name == category } ?: SiteCategory.GENERAL
    return SearchSiteTemplate(name, path, external, current)
}
