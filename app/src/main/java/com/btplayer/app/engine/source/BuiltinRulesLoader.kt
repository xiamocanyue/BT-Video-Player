package com.btplayer.app.engine.source

import android.content.res.AssetManager
import java.io.IOException
import java.io.InputStream

internal class BuiltinRulePack(val rules: List<RuleV1>, val rejectedFiles: List<String>)

internal object BuiltinRulesLoader {
    private const val DIR = "rules/builtin"

    fun load(assets: AssetManager): BuiltinRulePack {
        val valid = linkedMapOf<String, RuleV1>()
        val rejected = mutableListOf<String>()
        for (file in assets.list(DIR).orEmpty().filter { it.endsWith(".json") }.sorted()) {
            try {
                val rule = assets.open("$DIR/$file").use { RuleCodec.decode(readRuleBytes(it)) }
                if (valid.putIfAbsent(rule.sourceId, rule) != null) rejected += file
            } catch (_: IOException) {
                rejected += file
            } catch (_: RuleInvalid) {
                rejected += file
            }
        }
        return BuiltinRulePack(valid.values.toList(), rejected)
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
