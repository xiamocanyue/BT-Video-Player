package com.btplayer.app.engine.source

import com.btplayer.app.core.model.*
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.core.network.sourceRequestHeaders
import com.btplayer.app.core.network.SourceHttpResponse
import com.btplayer.app.core.network.sameOrigin
import com.btplayer.app.domain.*
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal val collectionKeyPattern = Regex("[a-zA-Z0-9_-]{1,64}")

internal class RuleListExtraction(
    val feed: FeedPage,
    val magnets: List<MagnetCandidate> = emptyList(),
    val subtitles: List<SubtitleCandidate> = emptyList(),
)

internal class RuleResponseDocument(val body: String, val url: HttpUrl)
internal class RuleAuxiliaryRequest(val name: String, val url: HttpUrl, val format: RuleFormat)

private val incompleteResponse = SourceResult.Failure(SourceError.RuleBroken("源响应超过大小上限，结果不完整"))

internal class RuleEngine(
    private val network: NetworkStack? = null,
    private val regex: RuleRegex = RuleRegex(),
) {
    fun extractList(input: String, rule: RuleV1, endpointName: String, url: HttpUrl): SourceResult<RuleListExtraction> =
        extract {
            val endpoint = rule.endpoints[endpointName] ?: throw RuleInvalid("源不支持此端点")
            val list = rule.lists[endpoint.list] ?: throw RuleInvalid("此端点缺少列表定义")
            val document = RuleDocument.parse(input, url, endpoint.format)
            val rows = select(document.root, list.item)
            val hasMore = list.hasMore?.let { selector ->
                val match = select(document.root, selector)
                if (selector.json == null) match.isNotEmpty()
                else field(document.root, selector).asBoolean() == true
            } ?: (endpoint.pageSize?.let { rows.size >= it } == true)
            when {
                RuleKind.SUBTITLE in rule.kinds -> {
                    val subtitles = rows.mapNotNull { subtitle(rule, list, it, url) }
                    checkRule(rows.isEmpty() || subtitles.isNotEmpty(), "字幕列表中没有有效的标题和下载地址，请检查规则或更换字幕源")
                    RuleListExtraction(FeedPage(emptyList(), hasMore = hasMore), subtitles = subtitles)
                }
                endpointName == "actorSearch" -> RuleListExtraction(
                    FeedPage(emptyList(), hasMore = hasMore, actors = rows.mapNotNull { actor(rule, list, it, url) }),
                )
                rule.isMagnetEndpoint(endpointName) -> RuleListExtraction(
                    FeedPage(emptyList(), hasMore = hasMore),
                    rows.mapNotNull { magnet(rule, list, it, listing = url) },
                )
                else -> RuleListExtraction(FeedPage(rows.mapNotNull { mediaItem(rule, list, it, url) }, hasMore = hasMore))
            }
        }

    /** Resolves a declared endpoint with percent-encoded values bound to the selected source authority. */
    fun endpointUrl(rule: RuleV1, endpointName: String, origin: HttpUrl, values: Map<String, String>): HttpUrl {
        val endpoint = rule.endpoints[endpointName] ?: throw RuleInvalid("源不支持此端点")
        if (endpoint.fromMediaLink) {
            val link = values["mediaId"] ?: throw RuleInvalid("缺少作品链接")
            checkRule(link.length <= 2048, "作品链接过长")
            return resourceUrl(rule, origin, link, sameSource = true) ?: throw RuleInvalid("作品链接不属于此源")
        }
        return ruleUrl(origin, endpoint.path, endpoint.pagingValues(values), rule.policy(sameSource = true))
    }

    private fun RuleEndpoint.pagingValues(values: Map<String, String>): Map<String, String> {
        val size = pageSize ?: return values
        val page = (values["page"] ?: "1").toIntOrNull()?.takeIf { it > 0 } ?: throw RuleInvalid("页码无效")
        return values + mapOf("offset" to ((page - 1L) * size).toString(), "limit" to size.toString(),
            "page" to page.toString())
    }

    suspend fun requestList(
        network: NetworkStack, rule: RuleV1, endpoint: String, url: HttpUrl, values: Map<String, String>,
    ): SourceResult<SourceHttpResponse> = requestEndpoint(network, rule, endpoint, url, values)

    private suspend fun requestEndpoint(
        network: NetworkStack, rule: RuleV1, endpoint: String, url: HttpUrl, values: Map<String, String>,
    ): SourceResult<SourceHttpResponse> {
        val spec = rule.endpoints[endpoint] ?: throw RuleInvalid("源不支持此端点")
        val policy = rule.policy(sameSource = true)
        val headers = headers(rule, url)
        if (spec.method == RuleMethod.GET) return network.get(rule.sourceId, url.toString(), policy, headers)
        if (endpoint == "detail") {
            val code = values["query"]
            if (code == null || normalizeWorkCode(code) != code) {
                return SourceResult.Failure(SourceError.Blocked("资料补全需要完整番号"))
            }
        }
        val variables = spec.pagingValues(values)
        val fields = spec.body.mapValues { (_, item) ->
            if (!item.content.startsWith('{')) return@mapValues item
            val key = item.content.removeSurrounding("{", "}")
            val value = variables[key] ?: throw RuleInvalid("POST 缺少请求参数")
            checkRule(value.length <= 4096, "POST 参数过长")
            if (key == "query") JsonPrimitive(value)
            else JsonPrimitive(value.toLongOrNull()?.takeIf { it >= 0 } ?: throw RuleInvalid("分页参数无效"))
        }
        val body = if (spec.method == RuleMethod.POST_JSON) {
            JsonObject(fields).toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        } else FormBody.Builder().apply { fields.forEach { (key, value) -> add(key, value.content) } }.build()
        checkRule(body.contentLength() in 1..65536, "POST 请求体超限")
        return network.post(rule.sourceId, url.toString(), policy.copy(exactOrigin = url), headers, body)
    }

    /** Resolve only a selected row. Listing, detail URL and every redirect must share an origin. */
    suspend fun resolveMagnet(
        network: NetworkStack, rule: RuleV1, candidate: MagnetCandidate,
    ): SourceResult<MagnetCandidate> {
        val selector = rule.endpoints["search"]?.magnetLink
        if (selector == null || candidate.detailUrl == null || candidate.sourceIds != setOf(rule.sourceId) ||
            RuleAccessMode.OKHTTP !in rule.access.html) {
            return SourceResult.Failure(SourceError.Blocked("磁力详情不属于此源"))
        }
        val policy = rule.policy(sameSource = true)
        val url = try {
            policy.url(candidate.detailUrl).takeIf { target ->
                rule.domains.candidates.any { sameOrigin(target, policy.url(it)) }
            }
        } catch (_: IOException) { null } ?: return SourceResult.Failure(SourceError.Blocked("磁力详情地址无效"))
        val result = network.get(rule.sourceId, url.toString(), policy.copy(exactOrigin = url), headers(rule, url))
        if (result is SourceResult.Failure) return result
        val response = (result as SourceResult.Success).value
        if (response.isBrowserChallenge()) return SourceResult.Failure(SourceError.Blocked("详情页需要网站验证"))
        if (response.status !in 200..299) return SourceResult.Failure(SourceError.Network)
        if (response.truncated) return incompleteResponse
        return withContext(Dispatchers.Default) {
            extract {
                val doc = RuleDocument.parse(response.decodeText(), response.url, RuleFormat.HTML)
                val uri = field(doc.root, selector) ?: throw RuleInvalid("详情页未找到磁力")
                val hash = magnetHash(uri) ?: throw RuleInvalid("详情页磁力无效")
                candidate.copy(uri = uri, detailUrl = null, infoHash = hash)
            }
        }
    }

    fun extractDetail(
        input: String, rule: RuleV1, url: HttpUrl, mediaId: String,
        extraResponses: Map<String, RuleResponseDocument> = emptyMap(),
    ): SourceResult<MediaDetail> = extract {
        val detail = rule.detail ?: throw RuleInvalid("源没有详情抽取规则")
        val documents = buildMap {
            put(null, primaryDocument(input, rule, url))
            for (request in detail.requests) {
                extraResponses[request.name]?.let {
                    put(request.name, RuleDocument.parse(it.body, rule.policy(sameSource = true).check(it.url), request.format))
                }
            }
        }
        fun detailValues(selector: RuleSelector?): List<String> = selector?.let {
            documents[it.from]?.let { doc -> values(doc.root, selector) }
        }.orEmpty()
        fun detailValue(selector: RuleSelector?) = detailValues(selector).firstOrNull()
        val title = detailValue(detail.title) ?: throw RuleInvalid("详情未抽取到标题")
        val cover = detail.cover?.let { selector ->
            detailValue(selector)?.let { raw -> documents[selector.from]?.let { cover(rule, it.url, raw) } }
        }
        val samples = detail.sampleImages?.let { selector ->
            val base = documents[selector.from]?.url ?: return@let emptyList()
            detailValues(selector).asSequence().mapNotNull { raw -> cover(rule, base, raw) }
                .filter { it.url.startsWith("https://") }.distinct().take(20).toList()
        }.orEmpty()
        val actors = detail.actors?.let { list ->
            documents[list.from]?.let { doc -> select(doc.root, list.item).mapNotNull { actor(rule, list, it, doc.url) } }
        }.orEmpty()
        val magnets = detail.magnets?.let { list ->
            documents[list.from]?.let { doc -> select(doc.root, list.item).mapNotNull { magnet(rule, list, it) } }
        }.orEmpty()
        // Read the label and the link from the same match. Missing links must not shift later tags.
        val collections = mutableListOf<WorkCollection>()
        fun metadata(selector: RuleSelector?, kind: CollectionKind): List<String> {
            if (selector == null || "collectionWorks" !in rule.endpoints || selector.attr != null ||
                selector.regex != null || selector.json != null) return detailValues(selector)
            val doc = documents[selector.from] ?: return emptyList()
            val names = linkedSetOf<String>()
            for (match in select(doc.root, selector)) {
                val element = (match as? RuleNode.Html)?.node ?: continue
                val name = element.text().trim()
                if (name.isEmpty() || !names.add(name)) continue
                val href = element.attr("href").trim()
                val target = resourceUrl(rule, doc.url, href, sameSource = true)
                if (target != null && sameOrigin(doc.url, target) && target.query == null && target.fragment == null &&
                    (href == target.encodedPath || href == target.toString()) && target.encodedPath.startsWith("/${kind.path}/")) {
                    val key = target.encodedPath.removePrefix("/${kind.path}/").removeSuffix("/")
                    if (collectionKeyPattern.matches(key)) collections += WorkCollection(rule.sourceId, kind, key, name)
                }
                if (kind != CollectionKind.GENRE || !selector.all || names.size == 50) break
            }
            return names.toList()
        }
        MediaDetail(rule.sourceId, mediaId, title, detailValue(detail.code), cover, detailValue(detail.date),
            actorNames = (detailValues(detail.actorNames) + actors.map { it.name }).distinct(),
            magnets = magnets, actors = actors,
            studio = metadata(detail.studio, CollectionKind.STUDIO).firstOrNull(),
            label = metadata(detail.label, CollectionKind.LABEL).firstOrNull(),
            series = metadata(detail.series, CollectionKind.SERIES).firstOrNull(),
            durationMinutes = detailValue(detail.durationMinutes)?.toIntOrNull()?.takeIf { it > 0 },
            tags = metadata(detail.tags, CollectionKind.GENRE).distinct().take(50),
            sampleImages = samples,
            collections = collections,
        )
    }

    fun additionalRequests(
        input: String, rule: RuleV1, url: HttpUrl, values: Map<String, String>,
    ): SourceResult<List<RuleAuxiliaryRequest>> = extract {
        val requests = rule.detail?.requests.orEmpty()
        checkRule(requests.size <= 2, "二次请求数量超限")
        val policy = rule.policy(sameSource = true)
        val document = primaryDocument(input, rule, policy.check(url))
        requests.map { request ->
            val extracted = request.variables.mapValues { (_, selector) ->
                field(document.root, selector) ?: throw RuleInvalid("二次请求变量缺失")
            }
            RuleAuxiliaryRequest(request.name, ruleUrl(url, request.path, values + extracted, policy), request.format)
        }
    }

    suspend fun fetchDetail(
        rule: RuleV1, plannedUrl: HttpUrl, mediaId: String, code: String? = null,
    ): SourceResult<MediaDetail> {
        val stack = network ?: return SourceResult.Failure(SourceError.Blocked("规则网络未初始化"))
        if (RuleAccessMode.OKHTTP !in rule.access.html) {
            return SourceResult.Failure(SourceError.Blocked("该规则未启用 HTTP 详情访问"))
        }
        val policy = rule.policy(sameSource = true)
        val params = if (code == null) emptyMap() else mapOf("query" to code)
        val original = when (val result = requestEndpoint(stack, rule, "detail", plannedUrl, params)) {
            is SourceResult.Success -> result.value
            is SourceResult.Failure -> return result
        }
        if (original.status !in 200..299) return SourceResult.Failure(SourceError.Network)
        if (original.truncated) return incompleteResponse
        val input = original.decodeText()
        val vars = buildMap { put("mediaId", mediaId); if (code != null) put("code", code) }
        val requests = when (val result = additionalRequests(input, rule, original.url, vars)) {
            is SourceResult.Success -> result.value
            is SourceResult.Failure -> return result
        }
        val extras = mutableMapOf<String, RuleResponseDocument>()
        for (request in requests) {
            when (val response = stack.get(rule.sourceId, request.url.toString(), policy, headers(rule, request.url))) {
                is SourceResult.Failure -> return response
                is SourceResult.Success -> {
                    if (response.value.status !in 200..299) return SourceResult.Failure(SourceError.Network)
                    if (response.value.truncated) return incompleteResponse
                    extras[request.name] = RuleResponseDocument(response.value.decodeText(), response.value.url)
                }
            }
        }
        return extractDetail(input, rule, original.url, mediaId, extras)
    }

    private fun primaryDocument(input: String, rule: RuleV1, url: HttpUrl): RuleDocument =
        RuleDocument.parse(input, url, rule.endpoints["detail"]?.format ?: RuleFormat.HTML)

    private fun RuleReader.subtitle(rule: RuleV1, list: RuleList, node: RuleNode, url: HttpUrl): SubtitleCandidate? {
        fun text(name: String) = field(node, list.fields[name], textOnly = true)
        val title = text("title")?.takeIf { it.isNotBlank() } ?: return null
        // A fragment alone points back to the listing. It also cannot distinguish two HTTP downloads.
        val path = text("downloadUrl")?.substringBefore('#')?.takeIf { it.isNotBlank() } ?: return null
        val target = resourceUrl(rule, url, path, sameSource = true)?.takeIf { sameOrigin(it, url) } ?: return null
        return SubtitleCandidate(rule.sourceId, target.toString(), title.take(200),
            text("language")?.take(24), text("format")?.take(12),
            field(node, list.fields["downloads"])?.toLongOrNull()?.takeIf { it >= 0 })
    }

    private fun RuleReader.mediaItem(rule: RuleV1, list: RuleList, node: RuleNode, url: HttpUrl): DiscoverFeedItem? {
        val rawId = field(node, list.fields["mediaId"]) ?: return null
        val id = if (rule.endpoints["detail"]?.fromMediaLink == true) {
            resourceUrl(rule, url, rawId, sameSource = true)?.toString() ?: return null
        } else rawId
        val title = field(node, list.fields["title"]) ?: return null
        val count = field(node, list.fields["magnetHint"])?.toIntOrNull()?.takeIf { it >= 0 }
        return DiscoverFeedItem(rule.sourceId, id, title, code = field(node, list.fields["code"]),
            cover = field(node, list.fields["cover"])?.let { cover(rule, url, it) },
            availability = ResourceAvailability(count),
            uniqueMagnet = field(node, list.fields["magnetUri"])?.takeIf { shortMagnet(it) != null },
        )
    }

    private fun RuleReader.actor(rule: RuleV1, list: RuleList, node: RuleNode, url: HttpUrl): ActorCandidate? {
        val id = field(node, list.fields["actorKey"]) ?: return null
        val name = field(node, list.fields["name"]) ?: return null
        val avatar = field(node, list.fields["avatar"])?.let { cover(rule, url, it) }
        return ActorCandidate(rule.sourceId, id, name, avatar)
    }

    private fun RuleReader.magnet(rule: RuleV1, list: RuleList, node: RuleNode, listing: HttpUrl? = null): MagnetCandidate? {
        fun field(name: String) = this.field(node, list.fields[name])
        val code = field("code")
        val title = field("title")
        if (listing != null && title == null) return null
        val suppliedHash = field("infoHash")
        val uri = field("uri")?.takeIf { shortMagnet(it) != null } ?: suppliedHash?.let(::magnetFromHash)
        val hash = if (uri == null) null else magnetHash(uri) ?: return null
        val detailUrl = if (uri == null) {
            if (listing == null || rule.endpoints["search"]?.magnetLink == null) return null
            val raw = field("detailUrl") ?: return null
            resourceUrl(rule, listing, raw, sameSource = true)?.takeIf { sameOrigin(it, listing) }
                ?.newBuilder()?.fragment(null)?.build()?.toString() ?: return null
        } else null
        val date = field("date")
        return MagnetCandidate(
            uri.orEmpty(), parseMagnetSize(field("size")), date, list.fields["tags"]?.let { values(node, it) }.orEmpty(),
            hash, setOf(rule.sourceId), field("seeders")?.replace(",", "")?.toIntOrNull()?.takeIf { it >= 0 },
            title, magnetEpochDay(date), code, detailUrl = detailUrl,
            lastSeenDay = magnetEpochDay(field("lastSeen")),
            upstream = field("upstream")?.takeIf { it.length <= 128 },
        )
    }

    private fun cover(rule: RuleV1, url: HttpUrl, raw: String): CoverRef? =
        resourceUrl(rule, url, raw)?.let { CoverRef(rule.sourceId, it.toString()) }

    fun headers(rule: RuleV1, url: HttpUrl) = sourceRequestHeaders(Headers.Builder().apply {
        if (rule.headers.userAgent != "default") add("User-Agent", rule.headers.userAgent)
        rule.headers.referer?.let {
            add("Referer", ruleUrl(url, it, emptyMap(), rule.policy(sameSource = true)).toString())
        }
    }.build())

    private fun resourceUrl(rule: RuleV1, base: HttpUrl, value: String, sameSource: Boolean = false): HttpUrl? = try {
        if (value.length > 4096) null else base.resolve(value)?.let(rule.policy(sameSource)::check)
    } catch (_: IOException) { null }

    private inline fun <T> extract(block: RuleReader.() -> T): SourceResult<T> = try {
        val reader = RuleReader(regex.begin())
        val result = reader.block()
        reader.checkBudget()
        SourceResult.Success(result)
    } catch (error: RuleInvalid) {
        SourceResult.Failure(SourceError.RuleBroken(error.message ?: "规则无效"))
    } catch (_: SerializationException) {
        SourceResult.Failure(SourceError.RuleBroken("规则响应不是有效 JSON"))
    } catch (_: IOException) {
        SourceResult.Failure(SourceError.RuleBroken("规则地址不符合限制"))
    } catch (_: IllegalArgumentException) {
        SourceResult.Failure(SourceError.RuleBroken("规则选择器无效"))
    }
}

private fun String?.asBoolean(): Boolean? = when (this?.lowercase()) {
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> null
}

internal fun magnetHash(uri: String): String? {
    val normalized = shortMagnet(uri) ?: return null
    val v1 = normalized.substringAfter("xt=urn:btih:", "").substringBefore('&').takeIf { it.length == 40 }
    val hash = v1 ?: normalized.substringAfter("xt=urn:btmh:1220", "").takeIf { it.length == 64 }
    return hash?.uppercase()?.takeUnless { it.all { char -> char == '0' } }
}

private fun magnetFromHash(value: String): String? {
    normalizeInfoHash(value)?.let { return "magnet:?xt=urn:btih:$it" }
    if (value.length == 64 && value.all { it in "0123456789abcdefABCDEF" }) {
        return shortMagnet("magnet:?xt=urn:btmh:1220$value")
    }
    return null
}

private val sizeFormat = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(B|[KMGT]I?B)?""", RegexOption.IGNORE_CASE)

internal fun parseMagnetSize(value: String?): Long? {
    if (value == null || value.length > 40) return null
    val parts = sizeFormat.matchEntire(value.replace(",", ""))?.groupValues ?: return null
    val unit = parts[2].uppercase()
    val power = if (unit.length <= 1) 0 else "KMGT".indexOf(unit[0]) + 1
    var result = parts[1].toDoubleOrNull() ?: return null
    repeat(power) { result *= if ('I' in unit) 1024 else 1000 }
    return result.takeIf { it.isFinite() && it < Long.MAX_VALUE.toDouble() }?.toLong()
}
