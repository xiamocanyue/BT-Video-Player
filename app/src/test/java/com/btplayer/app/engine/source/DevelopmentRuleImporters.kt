package com.btplayer.app.engine.source

import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

internal class ImportResult(
    val file: String,
    val rule: RuleV1? = null,
    val converted: List<String> = emptyList(),
    val manual: List<String> = emptyList(),
    val skipped: String? = null,
)

private val keyword = Regex("""\{\{\s*\.Keywords\s*}}""")
private val conditional = Regex("""\{\{\s*if\s+\.Keywords\s*}}([\s\S]*?)\{\{\s*else\s*}}([\s\S]*?)\{\{\s*end\s*}}""")
private val configValue = Regex("""\{\{\s*\.Config\.([A-Za-z0-9_-]+)\s*}}""")
internal const val IMPORT_CODE_CAPTURE = """(?i)\b([a-z]{2,12}(?:-[a-z]{2,10})?-[0-9]{2,9})\b"""

private val yamlSettings = LoadSettings.builder().setAllowDuplicateKeys(false).setMaxAliasesForCollections(0)
    .setCodePointLimit(MAX_RULE_BYTES).build()

internal fun importCardigann(
    file: String,
    bytes: ByteArray,
    origin: RuleOrigin,
    verifiedMirrors: Set<String>? = null,
): ImportResult {
    if (bytes.size > MAX_RULE_BYTES) return ImportResult(file, skipped = "规则文件超限")
    val input = runCatching { Load(yamlSettings).loadFromString(bytes.toString(Charsets.UTF_8)).asMap() }.getOrNull()
        ?: return ImportResult(file, skipped = "安全 YAML 解析失败")
    val id = input["id"]?.toString().orEmpty()
    if (id !in setOf("sukebeinyaasi", "onejav", "torrentkitty", "1337x", "thepiratebay", "xxxclub", "u3c3") ||
        input["type"] != "public") return ImportResult(file, skipped = "仅允许 U8 公开 Cardigann 源")
    val search = input["search"].asMap()
    val rawPaths = search["paths"] as? List<*> ?: return ImportResult(file, skipped = "搜索路径缺失")
    val rows = search["rows"].asMap()
    val fields = search["fields"].asMap()
    val manual = mutableListOf<String>()
    manual += (fields.keys - setOf("title", "code", "magnet", "download", "infohash", "infoHash", "date", "size", "seeders"))
        .map { "fields.$it" }
    if ("filters" in rows) manual += "rows.filters"
    if ("keywordsfilters" in search) manual += "search.keywordsfilters"
    val raw = rawPaths.singleOrNull().asMap()
    val path = raw["path"]?.toString() ?: return ImportResult(file, manual = manual + "search.paths",
        skipped = "多搜索路径需要人工合并")
    val format = if (raw["response"].asMap()["type"] == "json") RuleFormat.JSON else RuleFormat.HTML
    if ((raw["method"]?.toString() ?: "GET").uppercase() != "GET") return ImportResult(file, manual = manual + "search.paths.method",
        skipped = "仅导入 GET 路径")
    val rowSelector = rows["selector"]?.toString() ?: return ImportResult(file, skipped = "列表选择器缺失")
    val values = (input["settings"] as? List<*>).orEmpty().map { it.asMap() }.mapNotNull { setting ->
        val name = setting["name"]?.toString()
        val default = setting["default"]?.toString()
        if (name != null && default != null) name to default else null
    }.toMap()
    val inputs = search["inputs"].asMap() + raw["inputs"].asMap()
    val hasConditional = (listOf(path) + inputs.values.map { it.toString() }).any(conditional::containsMatchIn)
    val searchPath = cardigannPath(path, inputs, values)
    if (hasConditional) manual += "search.paths/inputs 的 else 分支（未转换）"
    if (searchPath == null) {
        return ImportResult(file, manual = manual + "search.paths/inputs 模板表达式", skipped = "需要人工转写查询分支")
    }
    if ("{{" in rowSelector) return ImportResult(file, manual = manual + "rows.selector", skipped = "列表选择器包含动态模板")
    fun selector(field: String, regex: String? = null): RuleSelector? {
        val config = fields[field].asMap()
        val value = config["selector"]?.toString() ?: return null
        if ("{{" in value) return null
        if ("filters" in config && regex == null) {
            manual += "fields.$field.filters"
            return null
        }
        return if (format == RuleFormat.JSON) {
            RuleSelector(json = value.takeIf { it.startsWith('$') } ?: "$.$value", regex = regex)
        } else RuleSelector(sel = value, attr = config["attribute"]?.toString(), regex = regex)
    }
    val title = selector("title") ?: return ImportResult(file, manual = manual + "fields.title", skipped = "标题选择器需人工转写")
    val magnet = selector("magnet") ?: selector("download")?.takeIf { it.sel?.contains("magnet:") == true }
    val hash = selector("infoHash") ?: selector("infohash")
    if (magnet == null && hash == null) return ImportResult(file, manual = manual + "fields.magnet/download",
        skipped = "列表未提供可直接读取的磁力或 infohash")
    val code = selector("code") ?: selector("title", IMPORT_CODE_CAPTURE)?.also { manual += "番号由标题提取，等待实页验证" }
        ?: return ImportResult(file, skipped = "缺少番号")
    val originHosts = (input["links"] as? List<*>).orEmpty().mapNotNull { it?.toString()?.toHttpUrlOrNull() }
        .filter { it.isHttps && it.encodedPath == "/" && (verifiedMirrors == null || it.host in verifiedMirrors) }
        .take(12).map { it.toString() }
    if (originHosts.isEmpty()) return ImportResult(file, skipped = "缺少 HTTPS 镜像")
    val mapped = buildMap {
        put("title", title)
        put("code", code)
        magnet?.let { put("uri", it) }
        hash?.let { put("infoHash", it) }
        selector("size")?.let { put("size", it) }
        selector("date", """^([0-9]{4}[-/][0-9]{1,2}[-/][0-9]{1,2})""")?.let { put("date", it) }
        selector("seeders")?.let { put("seeders", it) }
    }
    val rowsSelect = if (format == RuleFormat.JSON) RuleSelector(json = rowSelector) else RuleSelector(sel = rowSelector)
    val publisher = if (origin.repo.endsWith("/Indexers")) "prowlarr" else "jackett"
    val rule = RuleV1(1, "$publisher/$id", origin.commit.take(12), input["name"]?.toString() ?: id, setOf(RuleKind.MAGNET),
        origin, RuleDomains(originHosts), RuleAccess(setOf(RuleAccessMode.OKHTTP)),
        endpoints = mapOf("search" to RuleEndpoint(searchPath, "magnets", format)), lists = mapOf("magnets" to RuleList(rowsSelect, mapped)))
    return verified(file, rule, rule.endpoints.keys.toList() + mapped.keys, manual)
}

internal fun cardigannPath(
    rawPath: String, inputs: Map<String, Any?>, defaults: Map<String, String> = emptyMap(),
): String? {
    fun expand(value: String): String? {
        var missing = false
        val branches = conditional.replace(value) { it.groupValues[1] }
        val configured = configValue.replace(branches) { token ->
            defaults[token.groupValues[1]] ?: run { missing = true; "" }
        }
        val normalized = keyword.replace(configured, "{query}")
        return normalized.takeUnless { missing || "{{" in it || "}}" in it }
    }
    val path = expand(rawPath)?.takeUnless { "://" in it || it.startsWith("//") } ?: return null
    val args = inputs.map { (key, value) -> "$key=${expand(value.toString()) ?: return null}" }
    val prefix = "/" + path.trimStart('/')
    return if (args.isEmpty()) prefix else prefix + (if ('?' in prefix) "&" else "?") + args.joinToString("&")
}

private fun Any?.asMap(): Map<String, Any?> = (this as? Map<*, *>).orEmpty().entries
    .mapNotNull { (key, value) -> (key as? String)?.let { it to value } }.toMap()

internal fun verified(file: String, rule: RuleV1, mapped: List<String>, manual: List<String>): ImportResult =
    try {
        val fields = Json.parseToJsonElement(RuleCodec.encode(rule)).jsonObject
        val content = JsonObject(fields - "revision").toString().encodeToByteArray()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
        val commit = rule.origin.commit.take(12)
        // Preserve the already published byte-for-byte rule while its content stays identical.
        val revision = if (rule.sourceId == "jackett/sukebeinyaasi" &&
            digest == "5bcb6200b3c1e096c2b63a6da42726a550211d9c9d2163fbf626ac79e554d9ca"
        ) commit else "$commit-${digest.take(8)}"
        val stamped = JsonObject(fields + ("revision" to JsonPrimitive(revision)))
        ImportResult(file, RuleCodec.decode(stamped.toString().encodeToByteArray()), mapped, manual.distinct())
    } catch (error: RuleInvalid) {
        ImportResult(file, manual = manual, skipped = error.message ?: "规则校验失败")
    }
