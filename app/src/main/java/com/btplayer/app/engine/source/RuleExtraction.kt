package com.btplayer.app.engine.source

import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

private const val MAX_ROWS = 500
private val jsonSegment = Regex("""\.([A-Za-z0-9_-]+)|\[(\*|[0-9]{1,6})\]""")

internal fun jsonPathTokens(path: String): List<String> {
    checkRule(path.startsWith('$'), "JSON 路径必须以根节点开始")
    var cursor = 1
    val tokens = mutableListOf<String>()
    while (cursor < path.length) {
        val match = jsonSegment.matchAt(path, cursor) ?: throw RuleInvalid("JSON 路径语法无效")
        tokens += if (match.groupValues[1].isNotEmpty()) ".${match.groupValues[1]}" else match.groupValues[2]
        cursor = match.range.last + 1
        checkRule(tokens.size <= 24, "JSON 路径过深")
    }
    return tokens
}

internal class RuleRegex(private val now: () -> Long = System::nanoTime) {
    private val patterns = object : LinkedHashMap<String, Pattern>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pattern>?): Boolean = size > 128
    }

    @Synchronized
    private fun compile(pattern: String): Pattern = patterns.getOrPut(pattern) { Pattern.compile(pattern) }

    fun begin(): Budget = Budget(now())

    inner class Budget(private val started: Long) {
        fun check() {
            if (Thread.currentThread().isInterrupted || now() - started >= TimeUnit.MILLISECONDS.toNanos(1500)) {
                throw RuleInvalid("规则抽取总耗时超限")
            }
        }

        fun find(pattern: String, text: String, all: Boolean): List<String> {
            checkRule(pattern.length <= MAX_RULE_REGEX, "正则长度超限")
            val singleStarted = now()
            val compiled = compile(pattern)
            val sequence = DeadlineChars(text, check = {
                val elapsed = now()
                if (Thread.currentThread().isInterrupted || elapsed - singleStarted >= TimeUnit.MILLISECONDS.toNanos(200)) {
                    throw RuleInvalid("规则正则超时")
                }
                if (elapsed - started >= TimeUnit.MILLISECONDS.toNanos(1500)) {
                    throw RuleInvalid("规则抽取总耗时超限")
                }
            })
            return try {
                val matcher = compiled.matcher(sequence)
                buildList {
                    while (size < MAX_ROWS && matcher.find()) {
                        val matched = if (matcher.groupCount() == 0) matcher.group() else matcher.group(1)
                        if (matched != null) add(matched)
                        if (!all) break
                    }
                }
            } catch (_: StackOverflowError) {
                throw RuleInvalid("规则正则递归超限")
            }
        }
    }
}

private class DeadlineChars(
    private val text: String,
    private val check: () -> Unit,
    private val start: Int = 0,
    private val end: Int = text.length,
) : CharSequence {
    override val length: Int get() { check(); return end - start }
    override fun get(index: Int): Char {
        check()
        return text[start + index]
    }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        check()
        return DeadlineChars(text, check, start + startIndex, start + endIndex)
    }
    override fun toString(): String { check(); return text.substring(start, end) }
}

internal class RuleDocument private constructor(val url: HttpUrl, val root: RuleNode) {
    companion object {
        fun parse(input: String, url: HttpUrl, format: RuleFormat): RuleDocument {
            val bounded = limitRuleDocument(input)
            val root = when (format) {
                RuleFormat.HTML -> RuleNode.Html(Jsoup.parse(bounded, url.toString()))
                RuleFormat.JSON -> RuleNode.Structured(Json.parseToJsonElement(bounded))
                RuleFormat.XML, RuleFormat.RSS -> {
                    // Use jsoup's non-fetching XML tree, never an external entity resolver.
                    checkRule(!bounded.contains("<!DOCTYPE", true) && !bounded.contains("<!ENTITY", true),
                        "XML 不允许声明文档类型或实体")
                    RuleNode.Html(Jsoup.parse(bounded, url.toString(), Parser.xmlParser()))
                }
            }
            return RuleDocument(url, root)
        }
    }
}

internal sealed interface RuleNode {
    class Html(val node: Element) : RuleNode
    class Structured(val node: JsonElement) : RuleNode
}

private fun RuleNode.select(selector: RuleSelector): List<RuleNode> = when (this) {
    is RuleNode.Html -> when {
        selector.sel != null -> node.select(selector.sel).take(MAX_ROWS).map(RuleNode::Html)
        selector.xpath != null -> node.selectXpath(selector.xpath).take(MAX_ROWS).map(RuleNode::Html)
        else -> throw RuleInvalid("HTML 文档的选择器无效")
    }
    is RuleNode.Structured -> {
        val path = selector.json ?: throw RuleInvalid("JSON 文档的选择器无效")
        var nodes = listOf(node)
        for (token in jsonPathTokens(path)) {
            nodes = nodes.asSequence().flatMap { value ->
                when {
                    token.startsWith('.') -> sequenceOfNotNull((value as? JsonObject)?.get(token.drop(1)))
                    token == "*" -> (value as? JsonArray)?.asSequence() ?: emptySequence()
                    else -> sequenceOfNotNull((value as? JsonArray)?.getOrNull(token.toInt()))
                }
            }.take(MAX_ROWS).toList()
        }
        nodes.map(RuleNode::Structured)
    }
}

private fun <T : Any> sequenceOfNotNull(value: T?): Sequence<T> = if (value == null) emptySequence() else sequenceOf(value)

internal class RuleReader(private val budget: RuleRegex.Budget) {
    fun checkBudget() = budget.check()

    fun select(node: RuleNode, selector: RuleSelector): List<RuleNode> {
        checkBudget()
        return node.select(selector)
    }

    fun values(node: RuleNode, selector: RuleSelector, textOnly: Boolean = false): List<String> {
        val results = select(node, selector).asSequence().mapNotNull { match ->
            when (match) {
                is RuleNode.Html -> selector.attr?.let { attribute ->
                    match.node.attr(attribute).takeIf { match.node.hasAttr(attribute) }
                } ?: if (selector.attr == null) match.node.text() else null
                is RuleNode.Structured -> (match.node as? JsonPrimitive)
                    ?.takeIf { it !is JsonNull && (!textOnly || it.isString) }?.content
            }
        }.map(String::trim).filter(String::isNotEmpty).flatMap { value ->
            selector.regex?.let { budget.find(it, value, selector.all).asSequence() } ?: sequenceOf(value)
        }
        return if (selector.all) results.take(MAX_ROWS).toList() else results.take(1).toList()
    }

    fun field(node: RuleNode, selector: RuleSelector?, textOnly: Boolean = false) =
        selector?.let { values(node, it, textOnly).firstOrNull() }
}

private fun limitRuleDocument(input: String): String {
    var bytes = 0
    var index = 0
    while (index < input.length) {
        val point = input.codePointAt(index)
        bytes += when {
            point < 0x80 -> 1
            point < 0x800 -> 2
            point < 0x10000 -> 3
            else -> 4
        }
        checkRule(bytes <= MAX_RULE_DOCUMENT_BYTES, "规则文档超过大小上限，结果不完整")
        index += Character.charCount(point)
    }
    return input
}
