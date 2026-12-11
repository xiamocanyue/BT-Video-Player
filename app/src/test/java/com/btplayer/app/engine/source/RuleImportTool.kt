package com.btplayer.app.engine.source

import java.io.File
import java.util.zip.ZipFile

internal val kazumiOrigin = RuleOrigin("https://github.com/Predidit/KazumiRules",
    "27e058d243d7f14ecf3ec14407724b3c314d1416", "MIT")
internal val jackettOrigin = RuleOrigin("https://github.com/Jackett/Jackett",
    "e4d2bd7f416f183f2aa690bc297735f9b3d6e5d5", "GPL-2.0")
internal val prowlarrOrigin = RuleOrigin("https://github.com/Prowlarr/Indexers",
    "99add58c7e039705b5955f54f3960390155e235c", "未声明")
private val metatubeOrigin = RuleOrigin("https://github.com/metatube-community/metatube-sdk-go",
    "7c837fb35b9db85a8d614e1c9aacda3271570f63", "Apache-2.0")

private val publicIndexers = listOf("sukebeinyaasi", "onejav", "torrentkitty", "1337x", "thepiratebay", "xxxclub", "u3c3")

/** Development entry point. Archives are opened as data without checking files out or executing their contents. */
object RuleImportTool {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 5 || args.size == 6) {
            "Usage: RuleImportTool <kazumi.zip> <jackett.zip> <prowlarr.zip> <metatube.zip> <report.md> [assets/rules]"
        }
        val report = File(args[4])
        val results = mutableListOf<Pair<RuleOrigin, ImportResult>>()
        val kazumiLicense = ZipFile(args[0]).use { zip ->
            val root = archiveRoot(kazumiOrigin)
            zip.entries().asSequence().map { it.name.removePrefix(root) }
                .filter { '/' !in it && it.endsWith(".json") && it != "index.json" }.sorted().forEach { name ->
                    results += kazumiOrigin to importKazumi(name, readPinned(zip, root, name), kazumiOrigin)
                }
            readPinned(zip, root, "LICENSE").toString(Charsets.UTF_8)
        }
        val jackettLicense = ZipFile(args[1]).use { zip ->
            val root = archiveRoot(jackettOrigin)
            for (id in publicIndexers) {
                val file = "$id.yml"
                val bytes = readPinned(zip, root, "src/Jackett.Common/Definitions/$file")
                var result = importCardigann(file, bytes, jackettOrigin)
                if (id == "thepiratebay" && result.rule == null) result = translatePirateBay(bytes, result.manual)
                results += jackettOrigin to result
            }
            readPinned(zip, root, "LICENSE").toString(Charsets.UTF_8)
        }
        ZipFile(args[2]).use { zip ->
            val root = archiveRoot(prowlarrOrigin)
            for (id in publicIndexers) {
                val file = "$id.yml"
                val bytes = readPinned(zip, root, "definitions/v11/$file")
                val result = importCardigann(file, bytes, prowlarrOrigin)
                results += prowlarrOrigin to ImportResult(file, converted = result.converted,
                    manual = result.manual, skipped = result.skipped ?: "有 Jackett 对应规则，本次只保留一个来源")
            }
        }
        ZipFile(args[3]).use { zip ->
            val root = archiveRoot(metatubeOrigin)
            val javbusPath = "provider/javbus/javbus.go"
            val javbus = readPinned(zip, root, javbusPath).toString(Charsets.UTF_8)
            check("movie-box" in javbus && "bigImage" in javbus && "star-name" in javbus)
            results += metatubeOrigin to ImportResult("JavBus", converted = listOf(
                "已核对普通和无码搜索入口", "已核对列表的 movie-box 与详情的 bigImage、品番、发售日期、star-name",
            ), manual = listOf("磁力表 AJAX 的变量、端点和选择器", "演员搜索与作品列表端点"),
                skipped = "固定快照只提供作品元数据解析，缺少完整的磁力与演员端点")
            val paths = zip.entries().asSequence().map { it.name.removePrefix(root) }.toList()
            for (name in listOf("AIRAV", "NJAV", "JavDB")) {
                check(paths.none { it.startsWith("provider/${name.lowercase()}/") })
                results += metatubeOrigin to ImportResult(name, skipped = "固定快照中没有对应提供方",
                    manual = listOf("补充可核验的公开规则与实页夹具"))
            }
        }
        report.writeText(conversionReport(results), Charsets.UTF_8)
        if (args.size == 5) return
        val output = File(args[5])
        val builtin = File(output, "builtin").apply { mkdirs() }
        for ((_, result) in results) {
            val rule = result.rule ?: continue
            val name = rule.sourceId.replace('/', '-')
            File(builtin, "$name.json").writeText(RuleCodec.encode(rule) + "\n", Charsets.UTF_8)
        }
        val licenses = File(output, "licenses").apply { mkdirs() }
        File(licenses, "kazumi-mit.txt").writeText(kazumiLicense, Charsets.UTF_8)
        File(licenses, "jackett-gpl-2.0.txt").writeText(jackettLicense, Charsets.UTF_8)
        File(licenses, "index.json").writeText("""
            [
              {"repo":"${kazumiOrigin.repo}","commit":"${kazumiOrigin.commit}","license":"MIT","asset":"kazumi-mit.txt"},
              {"repo":"${jackettOrigin.repo}","commit":"${jackettOrigin.commit}","license":"GPL-2.0","asset":"jackett-gpl-2.0.txt"}
            ]
        """.trimIndent() + "\n", Charsets.UTF_8)
    }
}

internal fun conversionReport(records: List<Pair<RuleOrigin, ImportResult>>): String = buildString {
    appendLine("# P2-24 开源规则转换报告")
    appendLine()
    appendLine("规则以 Git 快照作为输入。转换器只读取 ZIP 内的 JSON、YAML、许可证或待核对的源码文本。")
    appendLine()
    for ((origin, entries) in records.groupBy({ it.first.repo }, { it })) {
        val provenance = entries.first().first
        appendLine("## ${origin.substringAfterLast('/')}")
        appendLine()
        appendLine("固定版本 [${provenance.commit}]($origin/tree/${provenance.commit})，许可证 ${provenance.license}。")
        val deprecated = entries.count { (_, result) -> result.skipped == "deprecated: true" }
        if (deprecated > 0) appendLine("跳过标为废弃的 $deprecated 条规则。")
        appendLine()
        appendLine("| 规则或站点 | 结果 | 转换的字段 | 需要人工处理的字段或能力 |")
        appendLine("| --- | --- | --- | --- |")
        entries.filterNot { (_, result) -> result.skipped == "deprecated: true" }.forEach { (_, result) ->
            val state = if (result.rule != null) "已生成，选择器【待验证】" else result.skipped.orEmpty()
            appendLine("| ${result.file} | $state | ${result.converted.joinToString("、").ifEmpty { "—" }} | " +
                "${result.manual.joinToString("、").ifEmpty { "—" }} |")
        }
        appendLine()
    }
    appendLine("排除需要账号的 ClearJAV、Empornium 和 PornoLab。生成规则已通过本地 schema 检查，实页搜索、磁力命中和播放仍需验收。")
}

private fun archiveRoot(origin: RuleOrigin) = "${origin.repo.substringAfterLast('/')}-${origin.commit}/"

private fun readPinned(zip: ZipFile, root: String, file: String): ByteArray {
    val entry = zip.getEntry(root + file) ?: error("Pinned archive is missing a selected rule")
    return zip.getInputStream(entry).use(::readRuleBytes)
}

private fun translatePirateBay(bytes: ByteArray, unsupported: List<String>): ImportResult {
    val file = "thepiratebay.yml"
    val evidence = bytes.toString(Charsets.UTF_8)
    if (listOf("default: apibay.org", "q.php?q=", "data_top100_", "default: recent", "selector: info_hash",
            "selector: seeders", "selector: name", "selector: size").any { it !in evidence }) {
        return ImportResult(file, skipped = "固定版本缺少查询与字段映射所需证据")
    }
    val list = RuleList(RuleSelector(json = "$[*]"), mapOf(
        "title" to RuleSelector(json = "$.name"),
        "code" to RuleSelector(json = "$.name", regex = IMPORT_CODE_CAPTURE),
        "infoHash" to RuleSelector(json = "$.info_hash"),
        "seeders" to RuleSelector(json = "$.seeders"),
        "size" to RuleSelector(json = "$.size"),
    ))
    val rule = RuleV1(
        1, "jackett/thepiratebay", jackettOrigin.commit.take(12), "The Pirate Bay", setOf(RuleKind.MAGNET),
        jackettOrigin, RuleDomains(listOf("https://apibay.org/")), RuleAccess(setOf(RuleAccessMode.OKHTTP)),
        endpoints = mapOf(
            "search" to RuleEndpoint("/q.php?q={query}&cat=", "magnets", RuleFormat.JSON),
            "daily" to RuleEndpoint("/precompiled/data_top100_recent.json", "magnets", RuleFormat.JSON),
        ), lists = mapOf("magnets" to list),
    )
    return verified(file, rule, listOf("人工转写 GET JSON 查询和 recent 分支", "标题、番号、infohash、大小和做种数"),
        unsupported + listOf("分类和上传者可选过滤", "原标题改写与 Unix 日期"))
}
