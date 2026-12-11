package com.btplayer.app.engine.source

import android.content.res.AssetManager
import com.btplayer.app.domain.BuiltinRuleRejection
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException

internal class BuiltinRulePack(val rules: Map<String, RuleV1>, val rejectedFiles: List<BuiltinRuleRejection>)

internal object BuiltinRulesLoader {
    private const val DIR = "rules/builtin"

    fun load(assets: AssetManager): BuiltinRulePack =
        load(assets.list(DIR).orEmpty().asList()) { file -> assets.open("$DIR/$file") }

    fun load(files: Iterable<String>, open: (String) -> InputStream): BuiltinRulePack {
        val valid = linkedMapOf<String, RuleV1>()
        val ids = mutableSetOf<String>()
        val rejected = mutableListOf<BuiltinRuleRejection>()
        for (file in files.sorted()) {
            try {
                checkRule(file.endsWith(".json"), "规则文件必须为 JSON")
                val rule = open(file).use { RuleCodec.decode(readRuleBytes(it)) }
                checkRule(ids.add(rule.sourceId), "源标识重复")
                valid[file] = rule
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val reason = when (failure) {
                    is RuleInvalid -> failure.message ?: "规则校验失败"
                    is IOException -> "无法读取规则文件（${failure.javaClass.simpleName}）"
                    else -> "规则处理失败（${failure.javaClass.simpleName}）"
                }
                rejected += BuiltinRuleRejection(file, reason)
            }
        }
        return BuiltinRulePack(valid, rejected)
    }
}

internal fun readRuleBytes(input: InputStream): ByteArray {
    val bytes = ByteArray(MAX_RULE_BYTES + 1)
    var offset = 0
    while (offset < bytes.size) {
        val read = input.read(bytes, offset, bytes.size - offset)
        if (read < 0) break
        offset += read
    }
    checkRule(offset <= MAX_RULE_BYTES, "规则文件大小超限")
    return bytes.copyOf(offset)
}
