package com.btplayer.app.engine.source

import kotlinx.serialization.json.*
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

private fun relativeXpath(value: String): String = when {
    value.startsWith('/') -> ".$value"
    else -> value
}

private fun xpath(value: String, attr: String? = null, root: Boolean = false): RuleSelector {
    val exact = value.removeSuffix("/text()").removeSuffix("/@href")
    return RuleSelector(xpath = if (root) exact else relativeXpath(exact),
        attr = attr ?: if (value.endsWith("/@href")) "href" else null)
}

internal fun importKazumi(file: String, bytes: ByteArray, origin: RuleOrigin): ImportResult {
    if (bytes.size > MAX_RULE_BYTES) return ImportResult(file, skipped = "规则文件超限")
    val input = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
        ?: return ImportResult(file, skipped = "JSON 格式无效")
    fun field(name: String) = (input[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
    if (field("deprecated") == "true") return ImportResult(file, skipped = "deprecated: true")
    val supported = setOf("api", "type", "name", "version", "baseURL", "searchURL", "searchList", "searchName",
        "searchResult", "chapterRoads", "chapterResult", "useWebview", "muliSources", "userAgent",
        "referer", "searchMode", "chapterMode", "deprecated")
    val manual = (input.keys - supported).sorted()
    val modes = listOf(field("searchMode"), field("chapterMode"))
    if (modes.any { it.isNotEmpty() && it != "xpath" } || field("usePost") == "true" ||
        field("useLegacyParser") == "true" || field("useWebview") != "true") {
        return ImportResult(file, manual = manual + listOf("searchMode/chapterMode/usePost/useWebview"),
            skipped = "需要 API、POST、旧解析器或非嗅探播放器适配")
    }
    if (((input["antiCrawlerConfig"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true) {
        return ImportResult(file, manual = manual, skipped = "需要单独评审反爬配置")
    }
    val fields = listOf("name", "version", "baseURL", "searchURL", "searchList", "searchName", "searchResult",
        "chapterRoads", "chapterResult")
    val missing = fields.filter { field(it).isBlank() }
    if (missing.isNotEmpty()) return ImportResult(file, manual = missing, skipped = "必需 XPath 字段缺失")
    val base = field("baseURL").toHttpUrlOrNull()
    val search = field("searchURL").toHttpUrlOrNull()
    if (base == null || search == null || !base.isHttps || base.host != search.host || base.port != search.port ||
        "@keyword" !in field("searchURL")) return ImportResult(file, skipped = "搜索地址需要人工确认")
    val referer = field("referer").takeIf(String::isNotBlank)?.toHttpUrlOrNull()
    if (referer != null && (base.host != referer.host || base.port != referer.port || !referer.isHttps)) {
        return ImportResult(file, manual = manual + "referer", skipped = "Referer 地址跨源")
    }
    val path = search.encodedPath + (search.encodedQuery?.let { "?$it" } ?: "")
    val root = base.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
    val rule = RuleV1(
        1, "kazumi/${file.removeSuffix(".json").lowercase()}", field("version"), field("name"),
        setOf(RuleKind.MEDIA), origin, RuleDomains(listOf(root)),
        RuleAccess(setOf(RuleAccessMode.OKHTTP, RuleAccessMode.WEBVIEW_SESSION),
            media = setOf(RuleAccessMode.GATEWAY)),
        RuleHeaders(field("userAgent").ifBlank { "default" }, referer?.encodedPath?.let { "{origin}$it" }),
        endpoints = mapOf("search" to RuleEndpoint(path.replace("@keyword", "{query}").replace("%40keyword", "{query}"), "works"),
            "detail" to RuleEndpoint("/", fromMediaLink = true)),
        lists = mapOf("works" to RuleList(xpath(field("searchList"), root = true), mapOf(
            "mediaId" to xpath(field("searchResult"), "href"),
            "title" to xpath(field("searchName")),
        ))),
        detail = RuleDetail(
            title = RuleSelector(xpath = "//title"),
            streams = RuleStreams(sniff = true, lines = RuleStreamLines(
                item = xpath(field("chapterRoads"), root = true),
                episodes = RuleList(xpath(field("chapterResult")), mapOf(
                    "url" to RuleSelector(xpath = ".", attr = "href"),
                    "title" to RuleSelector(xpath = "."),
                )),
            )),
        ),
    )
    return verified(file, rule, listOf("搜索路径与 XPath", "同源作品链接", "线路 → 集，标记浏览器嗅探"),
        manual + "详情标题取 HTML title，分组未提供名称时按顺序编号")
}

private val yamlSettings = LoadSettings.builder().setAllowDuplicateKeys(false).setMaxAliasesForCollections(0)
    .setCodePointLimit(MAX_RULE_BYTES).build()

internal fun importCardigann(file: String, bytes: ByteArray, origin: RuleOrigin): ImportResult {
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
    val searchPath = cardigannPath(path, inputs, true, values)
    val dailyPath = if (hasConditional) cardigannPath(path, inputs, false, values) else null
    if (searchPath == null || (hasConditional && dailyPath == null)) {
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
        .filter { it.isHttps && it.encodedPath == "/" }.take(12).map { it.toString() }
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
        endpoints = buildMap {
            put("search", RuleEndpoint(searchPath, "magnets", format))
            dailyPath?.let { put("daily", RuleEndpoint(it, "magnets", format)) }
        }, lists = mapOf("magnets" to RuleList(rowsSelect, mapped)))
    return verified(file, rule, rule.endpoints.keys.toList() + mapped.keys, manual)
}

internal fun cardigannPath(
    rawPath: String, inputs: Map<String, Any?>, hasKeywords: Boolean, defaults: Map<String, String> = emptyMap(),
): String? {
    fun expand(value: String): String? {
        var missing = false
        val branches = conditional.replace(value) { it.groupValues[if (hasKeywords) 1 else 2] }
        val configured = configValue.replace(branches) { token ->
            defaults[token.groupValues[1]] ?: run { missing = true; "" }
        }
        val normalized = keyword.replace(configured, if (hasKeywords) "{query}" else "")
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
        RuleCodec.decode(RuleCodec.encode(rule).toByteArray(Charsets.UTF_8))
        ImportResult(file, rule, mapped, manual.distinct())
    } catch (error: RuleInvalid) {
        ImportResult(file, manual = manual, skipped = error.message ?: "规则校验失败")
    }
