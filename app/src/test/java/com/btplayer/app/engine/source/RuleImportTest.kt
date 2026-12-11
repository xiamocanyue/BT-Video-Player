package com.btplayer.app.engine.source

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.domain.SourceResult
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class RuleImportTest {
    fun cardigannKeepsOnlyThePinnedKeywordBranch() {
        val imported = importCardigann("u3c3.yml", fixture("jackett-u3c3.yml"), jackettOrigin)
        val rule = checkNotNull(imported.rule) { imported.skipped.orEmpty() }
        assertEquals("/?search2=eelja3lfe1a1&search={query}", rule.endpoints.getValue("search").path)
        assertEquals(setOf("search"), rule.endpoints.keys)
        check(imported.manual.any { "else" in it })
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
        val unsupportedSearch = fixture("jackett-torrentkitty.yml").toString(Charsets.UTF_8)
            .replace("{{ .Keywords }}", "{{ .Today.Year }}")
        val result = importCardigann("torrentkitty.yml", unsupportedSearch.toByteArray(), jackettOrigin)
        check(result.rule == null && result.manual.any { it.contains("模板") })
        val report = conversionReport(listOf(jackettOrigin to result))
        check("torrentkitty.yml" in report && "search.paths/inputs" in report && jackettOrigin.commit in report)
        check("else" in report)
        assertEquals("/ok", cardigannPath("{{ if .Keywords }}ok{{ else }}{{ .Today.Year }}{{ end }}", emptyMap()))
    }

    fun convertedRevisionIncludesRuleContent() {
        val fixture = fixture("jackett-u3c3.yml").decodeToString()
        fun revision(yaml: String): String =
            checkNotNull(importCardigann("u3c3.yml", yaml.encodeToByteArray(), jackettOrigin).rule).revision

        val first = revision(fixture)
        check(Regex(jackettOrigin.commit.take(12) + "-[0-9a-f]{8}").matches(first))
        assertEquals(first, revision(fixture))
        val renamed = fixture.replace("name: U3C3", "name: U3C3 changed")
        check(first != revision(renamed))
    }

    fun builtinRulesValidateAndMatchLicenseIndex() {
        val root = listOf(File("app/src/main/assets/rules"), File("src/main/assets/rules")).first { it.isDirectory }
        val licenseRows = Json.parseToJsonElement(root.resolve("licenses/index.json").readText()).jsonArray
        val bundled = root.resolve("builtin").listFiles().orEmpty().filter { it.extension == "json" }
        check(bundled.isNotEmpty())
        for (asset in bundled) {
            val rule = RuleCodec.decode(asset.readBytes())
            validateRule(rule)
            assertEquals(rule.sourceId.replace('/', '-'), asset.nameWithoutExtension)
            val license = licenseRows.map { it.jsonObject }.first { row ->
                row.getValue("repo").jsonPrimitive.content == rule.origin.repo &&
                    row.getValue("commit").jsonPrimitive.content == rule.origin.commit &&
                    row.getValue("license").jsonPrimitive.content == rule.origin.license
            }
            check(root.resolve("licenses").resolve(license.getValue("asset").jsonPrimitive.content).isFile)
        }
    }

    fun torrentKittyExtractsExactWorkFromCapturedSearch() {
        val path = "src/main/assets/rules/builtin/jackett-torrentkitty.json"
        val rule = RuleCodec.decode(listOf(File("app/$path"), File(path)).first { it.isFile }.readBytes())
        assertEquals(listOf("https://www.torrentkitty.cam/", "https://www.torrentkitty.ink/"), rule.domains.candidates)
        assertEquals(setOf("search"), rule.endpoints.keys)
        val href = RuleEngine().endpointUrl(rule, "search", rule.domains.candidates.first().toHttpUrl(),
            mapOf("query" to "SSIS-531", "page" to "1"))
        val html = fixture("torrentkitty-cam-search.html").decodeToString()
        val page = (RuleEngine().extractList(html, rule, "search", href) as SourceResult.Success).value
        assertEquals(3, page.magnets.size)
        assertEquals(2, page.magnets.count { it.matchesWorkCode("SSIS-531") })
        check(page.magnets.all { it.uri.startsWith("magnet:?xt=urn:btih:") })
    }

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/rule-import/$name")).use(::readRuleBytes)
}
