package com.btplayer.app.engine.source

import com.btplayer.app.engine.assertEquals

class RuleImportTest {
    fun kazumiConvertsPinnedXpathAndSkipsDeprecated() {
        val imported = importKazumi("AGE.json", fixture("kazumi-AGE.json"), kazumiOrigin)
        val rule = checkNotNull(imported.rule) { imported.skipped.orEmpty() }
        assertEquals("/search?query={query}", rule.endpoints.getValue("search").path)
        check(rule.endpoints.getValue("detail").fromMediaLink && rule.detail?.streams?.sniff == true)
        assertEquals(kazumiOrigin.commit, rule.origin.commit)
        assertEquals("deprecated: true", importKazumi("1ANI.json", fixture("kazumi-1ANI.json"), kazumiOrigin).skipped)
    }

    fun cardigannSplitsThePinnedKeywordConditional() {
        val imported = importCardigann("u3c3.yml", fixture("jackett-u3c3.yml"), jackettOrigin)
        val rule = checkNotNull(imported.rule) { imported.skipped.orEmpty() }
        assertEquals("/?search2=eelja3lfe1a1&search={query}", rule.endpoints.getValue("search").path)
        assertEquals("/?search2=&search=", rule.endpoints.getValue("daily").path)
        assertEquals("href", rule.lists.getValue("magnets").fields.getValue("uri").attr)
        check(imported.manual.contains("rows.filters"))
    }

    fun cardigannUsesPinnedProwlarrDefaults() {
        val imported = importCardigann("sukebeinyaasi.yml", fixture("prowlarr-sukebeinyaasi.yml"), prowlarrOrigin)
        val rule = checkNotNull(imported.rule) { imported.skipped.orEmpty() }
        val path = rule.endpoints.getValue("search").path
        check(path.contains("q={query}") && path.contains("c=0_0"))
        assertEquals(prowlarrOrigin.commit, rule.origin.commit)
    }

    fun conversionReportListsUnsupportedTemplatesWithoutOutput() {
        val result = importCardigann("torrentkitty.yml", fixture("jackett-torrentkitty.yml"), jackettOrigin)
        check(result.rule == null && result.manual.any { it.contains("模板") })
        val report = conversionReport(listOf(jackettOrigin to result))
        check("torrentkitty.yml" in report && "search.paths/inputs" in report && jackettOrigin.commit in report)
        assertEquals(null, cardigannPath("{{ if .Keywords }}ok{{ else }}{{ .Today.Year }}{{ end }}", emptyMap(), false))
    }

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/rule-import/$name")).use(::readRuleBytes)
}
