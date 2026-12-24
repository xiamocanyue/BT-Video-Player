package com.btplayer.app.engine.source

import com.btplayer.app.core.network.SourceNetworkPolicy
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import okhttp3.HttpUrl

internal const val MAX_RULE_BYTES = 256 * 1024
internal const val MAX_RULE_DOCUMENT_BYTES = 2 * 1024 * 1024
internal const val MAX_RULE_REGEX = 512
private val sourceIdFormat = Regex("[a-z0-9]+(?:[.-][a-z0-9]+)*/[a-z0-9]+(?:[._-][a-z0-9]+)*")
private val ruleName = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
private val commitId = Regex("[0-9A-Fa-f]{40}|[0-9A-Fa-f]{64}")
private val variablePattern = Regex("\\{([A-Za-z][A-Za-z0-9_]*)\\}")
private val baseVariables = setOf("query", "page", "mediaId", "origin", "code", "actorKey")
private val endpoints = setOf("search", "detail", "actorSearch", "actorWorks", "collectionWorks")
private val jspRegexSelector = Regex("(?i):matches(?:own|wholetext|wholeowntext)?\\s*\\(")
private val xpathExtension = Regex("(?<!:)[A-Za-z_][\\w.-]*:[A-Za-z_][\\w.-]*\\s*\\(")

internal class RuleInvalid(message: String) : IllegalArgumentException(message)

internal object RuleCodec {
    private val json = Json { prettyPrint = true; allowStructuredMapKeys = false }

    fun decode(bytes: ByteArray): RuleV1 {
        checkRule(bytes.size in 1..MAX_RULE_BYTES, "规则文件大小超限")
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw RuleInvalid("规则文件编码无效")
        }
        val rule = try {
            json.decodeFromString<RuleV1>(text)
        } catch (_: SerializationException) {
            throw RuleInvalid("规则 JSON 字段无效或缺失")
        }
        validateRule(rule)
        return rule
    }

    fun encode(rule: RuleV1): String = json.encodeToString(RuleV1.serializer(), rule)
}

internal fun checkRule(condition: Boolean, reason: String) {
    if (!condition) throw RuleInvalid(reason)
}

internal fun validateRule(rule: RuleV1) {
    checkRule(rule.schema == 1, "规则版本不受支持")
    checkRule(rule.sourceId.length <= 128 && sourceIdFormat.matches(rule.sourceId), "源标识需要有效命名空间")
    checkRule(rule.name.length in 1..128 && rule.name.isNotBlank() && rule.revision.length in 1..64 &&
        rule.revision.isNotBlank() && rule.kinds.isNotEmpty(), "规则基本字段无效")
    checkRule(rule.origin.license.isNotBlank() && rule.origin.license.length <= 128 &&
        commitId.matches(rule.origin.commit), "规则出处无效")
    checkedUrl(rule.origin.repo, SourceNetworkPolicy())
    checkRule(rule.domains.candidates.size in 1..12, "镜像数量无效")
    rule.domains.candidates.forEach {
        val url = checkedUrl(it, rule.policy())
        checkRule(url.encodedPath == "/" && url.query == null && url.fragment == null, "镜像必须为站点根地址")
    }
    rule.domains.publishPage?.let { checkedUrl(it, rule.policy()) }
    rule.domains.probePath?.let {
        checkRule(rule.domains.signature == null, "镜像探测路径不能覆盖内容签名")
        validateTemplate(it, emptySet())
    }
    rule.domains.signature?.let {
        validateTemplate(it.path, emptySet())
        validateSelector(RuleSelector(sel = it.selector, attr = it.attr), emptySet())
        checkRule(it.equals.length in 1..256, "镜像签名文本无效")
    }
    validateAccess(rule)
    if (RuleKind.SUBTITLE in rule.kinds) {
        checkRule(rule.kinds.size == 1 && rule.endpoints.keys == setOf("search") &&
            rule.access.html == setOf(RuleAccessMode.OKHTTP) && !rule.domains.allowHttp,
            "字幕源仅支持独立的 HTTPS 搜索端点")
    }
    checkRule(rule.headers.userAgent.length in 1..512 &&
        rule.headers.userAgent.all { it.code in 32..126 }, "User-Agent 无效")
    rule.headers.referer?.let { validateTemplate(it, setOf("origin")) }
    checkRule(rule.endpoints.isNotEmpty() && rule.endpoints.keys.all { it in endpoints }, "端点名称无效")
    checkRule(rule.lists.size <= 32 && rule.lists.keys.all(ruleName::matches), "列表标识无效")
    rule.lists.values.forEach { validateList(it, emptySet()) }
    rule.endpoints.forEach { (name, endpoint) ->
        val paging = if (endpoint.pageSize != null) setOf("offset", "limit") else emptySet()
        if (name == "collectionWorks") {
            checkRule(RuleKind.MEDIA in rule.kinds && rule.detail != null && endpoint.method == RuleMethod.GET &&
                endpoint.path == "/{collectionKind}/{collectionKey}/{page}", "作品合集需要分类、编号和页码")
        } else {
            validateTemplate(endpoint.path, baseVariables + paging)
        }
        checkRule(endpoint.pageSize == null || (name == "search" && endpoint.pageSize in 1..500 &&
            endpoint.supportsPaging()), "分页大小或模板无效")
        if (endpoint.method == RuleMethod.GET) {
            checkRule(endpoint.body.isEmpty(), "GET 不支持请求体")
        } else if (name == "detail") {
            checkRule(rule.isProfileFallback && rule.endpoints.size == 1 &&
                rule.kinds == setOf(RuleKind.MEDIA) && !rule.domains.allowHttp &&
                rule.access.html == setOf(RuleAccessMode.OKHTTP) && rule.detail?.code != null &&
                rule.detail.requests.isEmpty() && rule.detail.magnets == null &&
                !endpoint.fromMediaLink && '{' !in endpoint.path && endpoint.body.size == 1 &&
                endpoint.body.keys.all(ruleName::matches) && endpoint.body.values.single().content == "{query}",
                "番号补全仅支持独立的 HTTPS 资料表单、单一番号字段和详情番号校验")
        } else {
            checkRule(name == "search" && RuleAccessMode.OKHTTP in rule.access.html &&
                endpoint.body.size in 1..32 && endpoint.body.keys.all(ruleName::matches), "POST 仅支持声明搜索字段")
            val variables = setOf("{query}", "{page}") + paging.map { "{$it}" }
            for (item in endpoint.body.values) {
                val raw = item.content
                checkRule(item !is JsonNull && raw.length <= 1024 &&
                    (raw in variables || raw.none { it == '{' || it == '}' }), "POST 请求字段无效")
            }
        }
        endpoint.magnetLink?.let {
            checkRule(rule.isMagnetEndpoint(name) && RuleAccessMode.OKHTTP in rule.access.html && it.json == null,
                "磁力详情需要 HTML 链接选择器")
            validateSelector(it, emptySet())
        }
        checkRule(!endpoint.fromMediaLink || (name == "detail" && endpoint.path == "/"), "媒体链接只能绑定详情端点")
        if (name == "detail") {
            checkRule(endpoint.list == null && rule.detail != null, "详情端点缺少详情定义")
        } else {
            val list = rule.lists[endpoint.list] ?: throw RuleInvalid("端点缺少列表定义")
            val keys = list.fields.keys
            when {
                RuleKind.SUBTITLE in rule.kinds ->
                    checkRule("title" in keys && "downloadUrl" in keys, "字幕列表需要 title 和 downloadUrl")
                name == "actorSearch" -> checkRule("actorKey" in keys && "name" in keys, "演员列表字段缺失")
                rule.isMagnetEndpoint(name) -> {
                    checkRule(("detailUrl" in keys) == (endpoint.magnetLink != null), "详情链接必须声明提取规则")
                    checkRule("title" in keys && keys.any { it in setOf("uri", "infoHash", "detailUrl") },
                        "磁力列表字段缺失")
                }
                else -> checkRule("mediaId" in keys && "title" in keys, "作品列表字段缺失")
            }
            validateFormat(list, endpoint.format)
        }
    }
    rule.detail?.let { detail ->
        checkRule("detail" in rule.endpoints && detail.requests.size <= 2, "详情端点或二次请求数量无效")
        val documents = detail.requests.map { it.name }.toSet()
        checkRule(documents.size == detail.requests.size && documents.all(ruleName::matches), "二次请求标识无效")
        detail.requests.forEach { request ->
            val declared = request.variables.keys
            checkRule(declared.size <= 16 && declared.all { ruleName.matches(it) && it !in baseVariables },
                "二次请求变量无效")
            validateTemplate(request.path, baseVariables + declared)
            request.variables.values.forEach { validateSelector(it, emptySet()) }
        }
        listOfNotNull(detail.title, detail.code, detail.cover, detail.date, detail.actorNames,
            detail.studio, detail.label, detail.series, detail.durationMinutes, detail.tags, detail.sampleImages)
            .forEach { validateSelector(it, documents) }
        detail.actors?.let {
            validateList(it, documents)
            checkRule("actorKey" in it.fields && "name" in it.fields, "演员字段缺失")
        }
        detail.magnets?.let {
            validateList(it, documents)
            checkRule("uri" in it.fields || "infoHash" in it.fields, "磁力列表字段缺失")
        }
    }
}

private fun validateAccess(rule: RuleV1) {
    checkRule(rule.access.html.isNotEmpty(), "访问模式组合无效")
    checkRule(rule.detail?.requests.isNullOrEmpty() || RuleAccessMode.OKHTTP in rule.access.html, "二次请求需要 HTTP 访问")
}

private fun validateList(list: RuleList, documents: Set<String>) {
    checkRule(list.from == null || list.from in documents, "列表文档引用无效")
    checkRule(list.fields.size in 1..24 && list.fields.keys.all(ruleName::matches), "列表字段无效")
    validateSelector(list.item, emptySet())
    list.fields.values.forEach { validateSelector(it, emptySet()) }
    list.hasMore?.let { validateSelector(it, emptySet()) }
}

private fun validateFormat(list: RuleList, format: RuleFormat) {
    (list.fields.values + listOfNotNull(list.item, list.hasMore)).forEach {
        checkRule((it.json != null) == (format == RuleFormat.JSON), "选择器与端点格式不符")
    }
}

private fun validateSelector(selector: RuleSelector, documents: Set<String>) {
    val paths = listOfNotNull(selector.sel, selector.xpath, selector.json)
    checkRule(paths.size == 1 && paths.first().isNotBlank() && paths.first().length <= 1024, "选择器必须三选一")
    checkRule(selector.from == null || selector.from in documents, "选择器文档引用无效")
    checkRule(selector.attr == null || (selector.attr.length in 1..128 && selector.attr.none(Char::isWhitespace) &&
        !selector.text && selector.json == null), "选择器取值方式无效")
    selector.sel?.let {
        checkRule(!jspRegexSelector.containsMatchIn(it) && "~=" !in it, "CSS 正则须通过 regex 字段声明")
    }
    selector.xpath?.let { checkRule(!xpathExtension.containsMatchIn(it), "XPath 禁用扩展函数") }
    selector.json?.let { jsonPathTokens(it) }
    selector.regex?.let(::validateRegex)
}

private fun validateRegex(regex: String) {
    checkRule(regex.length in 1..MAX_RULE_REGEX, "正则长度超限")
    try {
        Pattern.compile(regex)
    } catch (_: PatternSyntaxException) {
        throw RuleInvalid("正则语法无效")
    }
}

internal fun validateTemplate(path: String, variables: Set<String>) {
    val relative = path.removePrefix("{origin}")
    checkRule(path.length in 1..2048 && relative.startsWith('/') && !relative.startsWith("//") &&
        path.none { it == '\\' || it == '#' || it.isISOControl() || it.isWhitespace() }, "请求路径模板无效")
    val matches = variablePattern.findAll(path).toList()
    checkRule(matches.all { it.groupValues[1] in variables &&
        (it.groupValues[1] != "origin" || it.range.first == 0) } &&
        variablePattern.replace(path, "").none { it == '{' || it == '}' }, "请求模板变量无效")
}

internal fun ruleUrl(origin: HttpUrl, template: String, values: Map<String, String>, policy: SourceNetworkPolicy): HttpUrl {
    validateTemplate(template, baseVariables + values.keys)
    val rendered = variablePattern.replace(template.removePrefix("{origin}")) { match ->
        val value = values[match.groupValues[1]] ?: throw RuleInvalid("请求缺少模板参数")
        checkRule(value.length <= 4096, "请求模板参数过长")
        percentEncode(value)
    }
    return try {
        policy.check(origin.resolve(rendered) ?: throw RuleInvalid("请求路径解析失败"))
    } catch (_: IOException) {
        throw RuleInvalid("请求地址不符合规则限制")
    }
}

private fun percentEncode(value: String): String = buildString {
    val hex = "0123456789ABCDEF"
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val n = byte.toInt() and 255
        val char = n.toChar()
        if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char in "-._~") append(char)
        else {
            append('%')
            append(hex[n shr 4])
            append(hex[n and 15])
        }
    }
}

private fun checkedUrl(raw: String, policy: SourceNetworkPolicy): HttpUrl = try {
    checkRule(raw.length in 1..2048, "规则地址长度无效")
    policy.url(raw)
} catch (_: IOException) {
    throw RuleInvalid("规则地址无效")
}
