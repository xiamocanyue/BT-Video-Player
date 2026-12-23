package com.btplayer.app.engine.source

import com.btplayer.app.core.diagnostics.CrashLog
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.core.model.SourceOriginKind
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.SourceNetworkSettings
import com.btplayer.app.data.db.SourceRuleDao
import com.btplayer.app.data.db.SourceRuleRepository
import com.btplayer.app.domain.BuiltinRuleRejection
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import com.btplayer.app.domain.UpdateResult
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class BuiltinRulesTest {
    fun emptyLookupsRetryAndMirrorChangesBypassTheOldCache() = runBlocking {
        val ruleName = "jackett-thepiratebay.json"
        val pack = readBuiltins(legacyFiles().filterKeys { it == ruleName })
        val rule = pack.rules.values.single()
        val queries = java.util.concurrent.CopyOnWriteArrayList<String>()
        val variants = workCodeQueries("ABC-123")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url.encodedPath == "/") "mirror" else {
                queries.add(request.url.host)
                val hash = if (request.url.host == "mirror.example") "b".repeat(40) else "a".repeat(40)
                if (queries.size <= variants.size) "[]" else """[{"name":"[ABC-123]","info_hash":"$hash"}]"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(body.toResponseBody()).build()
        }.build()
        val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
        val mirrors = SourceMirrors(network, object : MirrorStore {
            override val states = MutableStateFlow<Map<String, MirrorState>>(emptyMap())
            override suspend fun save(key: String, value: MirrorState) { states.value += key to value }
        })
        try {
            withCatalog(builtinPack = { pack }) { catalog ->
                val service = DiscoverService(catalog, network, mirrors)
                val code = service.search("[abc123].mp4", 1).last().interpretedCode!!
                check(service.magnetsForCode(code).last().magnets.isEmpty())
                repeat(2) {
                    assertEquals("A".repeat(40), service.magnetsForCode(code).last().magnets.single().infoHash)
                }
                assertEquals(variants.size + 1, queries.size)
                check(mirrors.overrideOrigin(rule, "https://mirror.example/") is SourceResult.Success)
                assertEquals("B".repeat(40), service.magnetsForCode(code).last().magnets.single().infoHash)
                assertEquals(List(variants.size + 1) { "apibay.org" } + "mirror.example", queries.toList())
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    fun keywordAndVariantLookupsKeepPerSourcePagination() = runBlocking {
        val pack = readBuiltins(builtinFiles().filterKeys { it == "jackett-sukebeinyaasi.json" })
        val requests = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val q = requireNotNull(request.url.queryParameter("q"))
            val p = requireNotNull(request.url.queryParameter("p"))
            requests += q to p
            val hash = (if (p == "1") "a" else "b").repeat(40)
            val name = if (q == "ABC-123") "ABC-1234" else q
            val body = """<table><tr class="default"><td></td><td><a>$name</a></td>
                <td><a href="magnet:?xt=urn:btih:$hash">download</a></td></tr></table>""" +
                if (p == "1") """<div class="pagination"><a rel="next">2</a></div>""" else ""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(body.toResponseBody()).build()
        }.build()
        val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), client)
        val mirrors = SourceMirrors(network, object : MirrorStore {
            override val states = MutableStateFlow<Map<String, MirrorState>>(emptyMap())
            override suspend fun save(key: String, value: MirrorState) { states.value += key to value }
        })
        try {
            withCatalog(builtinPack = { pack }) { catalog ->
                val service = DiscoverService(catalog, network, mirrors)
                assertEquals("测试 搜索", service.searchMagnets("测试 搜索").last().magnets.single().title)
                val first = service.searchMagnets("ABC-123").last()
                assertEquals("ABC123", first.magnets.single().title)
                val second = service.searchMagnets("ABC-123", first.next).last()
                assertEquals("B".repeat(40), second.magnets.single().infoHash)
                check(second.next.isEmpty())
                assertEquals(listOf("测试 搜索" to "1", "ABC-123" to "1", "ABC123" to "1", "ABC123" to "2"),
                    requests.toList())
                val literal = service.searchMagnets("Dune 2024", literal = true).last()
                assertEquals("Dune 2024", literal.magnets.single().title)
                assertEquals("Dune 2024" to "1", requests.last())
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    fun everyBuiltinFilePassesRuntimeValidation() {
        val files = builtinFiles()
        val pack = readBuiltins(files)
        for (name in files.keys.sorted()) {
            val rejection = pack.rejectedFiles.find { it.fileName == name }
            println("内置规则 $name · ${rejection?.let { "被拒 · ${it.reason}" } ?: "通过"}")
        }
        check(pack.rejectedFiles.isEmpty()) {
            pack.rejectedFiles.joinToString("\n") { "${it.fileName} · ${it.reason}" }
        }
        check(pack.rules.keys == files.keys) { "规则清单不一致 · ${files.keys - pack.rules.keys}" }
    }

    fun badBuiltinDoesNotPreventOtherRulesFromReachingCatalog() = runBlocking {
        val files = builtinFiles()
        val pack = BuiltinRulesLoader.load(files.keys + listOf("bad.json", "missing-runtime.json")) { name ->
            when (name) {
                "bad.json" -> """{"url":"https://example.test/?token=SECRET"}""".byteInputStream()
                "missing-runtime.json" -> throw NoClassDefFoundError("Cookie: session=SECRET")
                else -> files.getValue(name).inputStream()
            }
        }
        val good = readBuiltins(files)
        check(pack.rules.keys == good.rules.keys)
        check(pack.rejectedFiles == listOf(
            BuiltinRuleRejection("bad.json", "规则 JSON 字段无效或缺失"),
            BuiltinRuleRejection("missing-runtime.json", "规则处理失败（NoClassDefFoundError）"),
        ))
        val repository = SourceRuleRepository(TestSourceRuleDao()) { it() }
        val seed = good.rules.values.first()
        val previousId = "fixture/previous"
        val previousJson = RuleCodec.encode(seed).replaceFirst("\"${seed.sourceId}\"", "\"$previousId\"")
        check(RuleCodec.decode(previousJson.encodeToByteArray()).sourceId == previousId)
        repository.syncBuiltins(mapOf(previousId to (seed.revision to previousJson)), 1)
        withCatalog(repository, { pack }) { catalog ->
            val expectedIds = good.rules.values.map { it.sourceId }.toSet() + previousId
            check(catalog.availableRules().map { it.sourceId }.toSet() == expectedIds)
            withTimeout(5_000) { catalog.sources.first { sources -> sources.map { it.rule.sourceId }.toSet() == expectedIds } }
            check(catalog.builtinRuleLoadStatus.value.loadedFiles.toSet() == pack.rules.keys)
            check(catalog.builtinRuleLoadStatus.value.rejectedFiles == pack.rejectedFiles)
        }
    }

    fun catalogUsesSameSearchOrderForVisibleAndEnabledRules() = runBlocking {
        val pack = readBuiltins(builtinFiles())
        withCatalog(builtinPack = { pack }) { catalog ->
            val all = catalog.availableRules().map { it.sourceId }
            check(all.toSet() == pack.rules.values.map { it.sourceId }.toSet())
            assertEquals(listOf("jackett/sukebeinyaasi", "jackett/torrentkitty", "btplayer/jav321", "btplayer/javbus"), all)
            val visible = withTimeout(5_000) { catalog.sources.first { it.isNotEmpty() } }
            check(visible.map { it.rule.sourceId } == all)
            check(catalog.setEnabled(all.first(), false) is SourceResult.Success)
            check(catalog.availableRules().map { it.sourceId } == all.drop(1))
            val active = withTimeout(5_000) { catalog.activeRules.first { it.size == all.size - 1 } }
            check(active.map { it.sourceId } == all.drop(1))
        }
    }

    fun catalogUpgradeKeepsSubscriptionsAndDisabledSources() = runBlocking {
        val repository = SourceRuleRepository(TestSourceRuleDao()) { it() }
        val pack = readBuiltins(builtinFiles())
        val old = readBuiltins(legacyFiles() + builtinFiles().filterKeys {
            it == "jackett-sukebeinyaasi.json" || it == "jackett-torrentkitty.json"
        })
        assertEquals(10, old.rules.size)
        repository.syncBuiltins(old.rules.values.associate { it.sourceId to (it.revision to RuleCodec.encode(it)) }, 1)
        val subscribed = old.rules.getValue("jackett-dmhy.json")
        val id = subscribed.sourceId
        check(repository.activateValidated(id, "https://fixture.example/index", null, subscribed.revision,
            RuleCodec.encode(subscribed), 2))
        check(repository.selectOrigin(id, SourceOriginKind.BUILTIN, 3))
        check(repository.setEnabled("jackett/torrentkitty", false, 4))
        withCatalog(repository, { pack }) { catalog ->
            assertEquals(listOf("jackett/sukebeinyaasi", "btplayer/jav321", "btplayer/javbus", id),
                catalog.availableRules().map { it.sourceId })
            val kept = checkNotNull(repository.find(id))
            check(kept.builtinRevision == null && kept.subscriptionRevision == subscribed.revision)
            assertEquals(false, repository.find("jackett/torrentkitty")?.enabled)
            assertEquals(pack.rules.values.map { it.sourceId }.toSet() + id, repository.all().map { it.sourceId }.toSet())
        }
    }

    fun builtinLoadPropagatesCancellation() {
        val cancelled = CancellationException("fixture")
        val thrown = runCatching { BuiltinRulesLoader.load(listOf("one.json")) { throw cancelled } }.exceptionOrNull()
        check(thrown === cancelled)
    }

    fun catalogRetriesFailedInitializationAndCanReload() = runBlocking {
        val pack = readBuiltins(builtinFiles())
        var attempts = 0
        withCatalog(builtinPack = {
            when (++attempts) {
                1 -> throw UnsatisfiedLinkError("https://example.test/?token=SECRET")
                2 -> pack
                else -> BuiltinRulePack(emptyMap(), emptyList())
            }
        }) { catalog ->
            val failed = withTimeout(5_000) { catalog.builtinRuleLoadStatus.first { !it.loading } }
            check(failed.initializationError == "内置规则初始化失败（UnsatisfiedLinkError）")
            check(failed.loadedFiles.isEmpty())
            check(catalog.availableRules().map { it.sourceId }.toSet() == pack.rules.values.map { it.sourceId }.toSet())
            check(attempts == 2)
            check(catalog.builtinRuleLoadStatus.value.initializationError == null)
            check(catalog.builtinRuleLoadStatus.value.loadedFiles.toSet() == pack.rules.keys)
            check(catalog.retryBuiltinRules() is SourceResult.Success)
            check(catalog.availableRules().isEmpty() && attempts == 3)
        }
    }

    fun captureConvertsLinkageErrorAndPropagatesCancellation() = runBlocking {
        val dao = TestSourceRuleDao()
        var failure: Throwable? = null
        val failingReads = object : SourceRuleDao by dao {
            override suspend fun all() = failure?.let { throw it } ?: dao.all()
        }
        withCatalog(SourceRuleRepository(failingReads) { it() }, { BuiltinRulePack(emptyMap(), emptyList()) }) { catalog ->
            check(catalog.retryBuiltinRules() is SourceResult.Success)
            failure = NoClassDefFoundError("Cookie: session=SECRET")
            val update = catalog.checkUpdates().single() as UpdateResult.Failed
            check(update.error == SourceError.Blocked("规则源操作失败（NoClassDefFoundError）"))
            val cancelled = CancellationException("fixture")
            failure = cancelled
            check(runCatching { catalog.checkUpdates() }.exceptionOrNull() === cancelled)
        }
    }

    fun crashLogKeepsBoundedStackTailWithoutRequestData() {
        val dir = Files.createTempDirectory("btplayer-crash-log").toFile()
        val file = File(dir, "crash.log")
        val root = IllegalStateException("Cookie: session=COOKIE_VALUE; https://example.test/?private=QUERY_VALUE")
        root.stackTrace = Array(2_500) { StackTraceElement("fixture.Crash", "oldFrame$it", "Crash.kt", it) }
        val last = NoClassDefFoundError("token=TOKEN_VALUE").apply {
            stackTrace = arrayOf(StackTraceElement("fixture.Crash", "lastFrame", "Crash.kt", 12))
            initCause(root)
            addSuppressed(IllegalArgumentException("URL https://example.test/?x=SUPPRESSED_VALUE").apply {
                stackTrace = arrayOf(StackTraceElement("fixture.Crash", "suppressedFrame", "Crash.kt", 13))
            })
        }
        try {
            CrashLog.append(dir, root)
            check(file.length() in 1..65_536)
            root.stackTrace = arrayOf(StackTraceElement("fixture.Crash", "causeFrame", "Crash.kt", 14))
            CrashLog.append(dir, last)
            check(file.length() in 1..65_536)
            val lines = CrashLog.recentLines(dir)
            check(lines.lines().size == 200 && "oldFrame2499" in lines && "oldFrame0(" !in lines)
            check("NoClassDefFoundError" in lines && "lastFrame" in lines && "suppressedFrame" in lines && "causeFrame" in lines)
            val persisted = file.readText()
            check(listOf("COOKIE_VALUE", "QUERY_VALUE", "TOKEN_VALUE", "SUPPRESSED_VALUE", "https://").none { it in persisted })
        } finally {
            Files.deleteIfExists(file.toPath())
            Files.deleteIfExists(dir.toPath())
        }
    }

    fun apkRuleComparisonRejectsMissingExtraAndChangedAssets() {
        val expected = sourceRuleAssets()
        val first = expected.keys.sorted().first()
        val apk = Files.createTempFile("btplayer-assets", ".apk").toFile()
        try {
            fun write(contents: Map<String, ByteArray>) {
                ZipOutputStream(apk.outputStream()).use { zip ->
                    for ((name, bytes) in contents) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
            }
            write(expected)
            check(apkRuleAssetsMatch(apk) == expected.keys)
            write(expected - first + ("assets/rules/extra.json" to byteArrayOf(1)))
            val wrongList = checkNotNull(runCatching { apkRuleAssetsMatch(apk) }.exceptionOrNull())
            check(first in wrongList.message.orEmpty() && "assets/rules/extra.json" in wrongList.message.orEmpty())
            write(expected + (first to byteArrayOf(1)))
            val wrongBytes = checkNotNull(runCatching { apkRuleAssetsMatch(apk) }.exceptionOrNull())
            check(first in wrongBytes.message.orEmpty())
        } finally {
            Files.deleteIfExists(apk.toPath())
        }
    }

    private suspend fun withCatalog(
        repository: SourceRuleRepository = SourceRuleRepository(TestSourceRuleDao()) { it() },
        builtinPack: () -> BuiltinRulePack,
        test: suspend (SourceCatalog) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val network = NetworkStack.forTesting(flowOf(SourceNetworkSettings()), OkHttpClient())
        val pins = object : SubscriptionPins {
            override val values = flowOf(emptyMap<String, String>())
            override suspend fun set(key: String, expected: String?, value: String) = error("Unexpected pin update")
        }
        try {
            test(SourceCatalog(repository, network, pins, scope, builtinPack = builtinPack))
        } finally {
            scope.cancel()
        }
    }
}

private fun sourceRulesDir(): File = listOf(File("app/src/main/assets/rules"), File("src/main/assets/rules"))
    .first { it.isDirectory }

private fun legacyFiles(): Map<String, File> {
    val dir = sourceRulesDir().resolve("../../../test/resources/legacy-rules").canonicalFile
    return checkNotNull(dir.listFiles()).filter { it.extension == "json" }.associateBy { it.name }
}

private fun builtinFiles(): Map<String, File> = checkNotNull(File(sourceRulesDir(), "builtin").listFiles())
    .filter { it.isFile }.associateBy { it.name }.also { check(it.isNotEmpty()) }

private fun readBuiltins(files: Map<String, File>): BuiltinRulePack =
    BuiltinRulesLoader.load(files.keys) { name -> files.getValue(name).inputStream() }

private fun sourceRuleAssets(): Map<String, ByteArray> {
    val root = sourceRulesDir()
    return root.walkTopDown().filter { it.isFile }.associate { file ->
        "assets/rules/${file.relativeTo(root).invariantSeparatorsPath}" to file.readBytes()
    }
}

internal fun apkRuleAssetsMatch(apk: File): Set<String> {
    val expected = sourceRuleAssets()
    return ZipFile(apk).use { zip ->
        val entries = zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("assets/rules/") }.toList()
        val names = entries.map { it.name }.toSet()
        check(entries.size == names.size) { "APK 中有重复的规则资产" }
        check(names == expected.keys) {
            "APK 规则资产清单不一致 · 缺少 ${expected.keys - names} · 多出 ${names - expected.keys}"
        }
        for (entry in entries) {
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            check(bytes.contentEquals(expected.getValue(entry.name))) { "APK 规则资产内容不一致 · ${entry.name}" }
        }
        names
    }
}
