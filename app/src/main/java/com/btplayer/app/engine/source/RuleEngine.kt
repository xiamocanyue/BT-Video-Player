package com.btplayer.app.engine.source

import com.btplayer.app.core.model.*
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.domain.*
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.SerializationException
import okhttp3.Headers
import okhttp3.HttpUrl

internal class RuleListExtraction(val feed: FeedPage, val magnets: List<MagnetCandidate> = emptyList())

/** Stream URLs are kept out of the shared UI references and their string representations. */
internal class RuleDetailExtraction(val media: MediaDetail, val streamTargets: Map<StreamRef, HttpUrl>)
internal class RuleResponseDocument(val body: String, val url: HttpUrl)
internal class RuleAuxiliaryRequest(val name: String, val url: HttpUrl, val format: RuleFormat)

internal class RuleEngine(
    private val network: NetworkStack? = null,
    private val regex: RuleRegex = RuleRegex(),
) {
    private val reader = RuleReader(regex)

    fun extractList(input: String, rule: RuleV1, endpointName: String, url: HttpUrl): SourceResult<RuleListExtraction> =
        extract {
            val endpoint = rule.endpoints[endpointName] ?: throw RuleInvalid("源不支持此端点")
            val list = rule.lists[endpoint.list] ?: throw RuleInvalid("此端点缺少列表定义")
            val document = RuleDocument.parse(input, url, endpoint.format)
            val rows = document.root.select(list.item)
            val hasMore = list.hasMore?.let { selector ->
                val match = document.root.select(selector)
                if (selector.json == null) match.isNotEmpty()
                else reader.field(document.root, selector).asBoolean() == true
            } ?: false
            when {
                endpointName == "actorSearch" -> RuleListExtraction(
                    FeedPage(emptyList(), hasMore = hasMore, actors = rows.mapNotNull { actor(rule, list, it, url) }),
                )
                rule.isMagnetEndpoint(endpointName) -> RuleListExtraction(
                    FeedPage(emptyList(), hasMore = hasMore),
                    rows.mapNotNull { magnet(rule, list, it, requireCode = endpointName == "search") },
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
        return ruleUrl(origin, endpoint.path, values, rule.policy(sameSource = true))
    }

    fun extractDetail(
        input: String, rule: RuleV1, url: HttpUrl, mediaId: String,
        extraResponses: Map<String, RuleResponseDocument> = emptyMap(),
    ): SourceResult<RuleDetailExtraction> = extract {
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
            documents[it.from]?.let { doc -> reader.values(doc.root, selector) }
        }.orEmpty()
        fun detailValue(selector: RuleSelector?) = detailValues(selector).firstOrNull()
        val title = detailValue(detail.title) ?: throw RuleInvalid("详情未抽取到标题")
        val cover = detail.cover?.let { selector ->
            detailValue(selector)?.let { raw -> documents[selector.from]?.let { cover(rule, it.url, raw) } }
        }
        val actors = detail.actors?.let { list ->
            documents[list.from]?.let { doc -> doc.root.select(list.item).mapNotNull { actor(rule, list, it, doc.url) } }
        }.orEmpty()
        val magnets = detail.magnets?.let { list ->
            documents[list.from]?.root?.select(list.item)?.mapNotNull { magnet(rule, list, it) }
        }.orEmpty()
        val targets = mutableMapOf<StreamRef, HttpUrl>()
        val streams = detail.streams?.let { spec ->
            documents[spec.from]?.let { streamLines(rule, spec, it, mediaId, targets) }
        }.orEmpty()
        RuleDetailExtraction(
            MediaDetail(rule.sourceId, mediaId, title, detailValue(detail.code), cover, detailValue(detail.date),
                actorNames = (detailValues(detail.actorNames) + actors.map { it.name }).distinct(),
                magnets = magnets, streams = streams, actors = actors),
            targets,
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
                reader.field(document.root, selector) ?: throw RuleInvalid("二次请求变量缺失")
            }
            RuleAuxiliaryRequest(request.name, ruleUrl(url, request.path, values + extracted, policy), request.format)
        }
    }

    suspend fun fetchDetail(
        rule: RuleV1, plannedUrl: HttpUrl, mediaId: String, code: String? = null,
    ): SourceResult<RuleDetailExtraction> {
        val stack = network ?: return SourceResult.Failure(SourceError.Blocked("规则网络未初始化"))
        if (RuleAccessMode.OKHTTP !in rule.access.html) {
            return SourceResult.Failure(SourceError.Blocked("该规则未启用 HTTP 详情访问"))
        }
        val policy = rule.policy(sameSource = true)
        val original = when (val result = stack.get(rule.sourceId, plannedUrl.toString(), policy, headers(rule, plannedUrl))) {
            is SourceResult.Success -> result.value
            is SourceResult.Failure -> return result
        }
        if (original.status !in 200..299) return SourceResult.Failure(SourceError.Network)
        val input = original.body.toString(Charsets.UTF_8)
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
                    extras[request.name] = RuleResponseDocument(response.value.body.toString(Charsets.UTF_8), response.value.url)
                }
            }
        }
        return extractDetail(input, rule, original.url, mediaId, extras)
    }

    private fun primaryDocument(input: String, rule: RuleV1, url: HttpUrl): RuleDocument =
        RuleDocument.parse(input, url, rule.endpoints["detail"]?.format ?: RuleFormat.HTML)

    private fun mediaItem(rule: RuleV1, list: RuleList, node: RuleNode, url: HttpUrl): DiscoverFeedItem? {
        val rawId = reader.field(node, list.fields["mediaId"]) ?: return null
        val id = if (rule.endpoints["detail"]?.fromMediaLink == true) {
            resourceUrl(rule, url, rawId, sameSource = true)?.toString() ?: return null
        } else rawId
        val title = reader.field(node, list.fields["title"]) ?: return null
        val count = reader.field(node, list.fields["magnetHint"])?.toIntOrNull()?.takeIf { it >= 0 }
        val online = reader.field(node, list.fields["onlineHint"]).asBoolean()
        return DiscoverFeedItem(rule.sourceId, id, title, code = reader.field(node, list.fields["code"]),
            cover = reader.field(node, list.fields["cover"])?.let { cover(rule, url, it) },
            availability = ResourceAvailability(count, online),
            uniqueMagnet = reader.field(node, list.fields["magnetUri"])?.takeIf { shortMagnet(it) != null },
        )
    }

    private fun actor(rule: RuleV1, list: RuleList, node: RuleNode, url: HttpUrl): ActorCandidate? {
        val id = reader.field(node, list.fields["actorKey"]) ?: return null
        val name = reader.field(node, list.fields["name"]) ?: return null
        val avatar = reader.field(node, list.fields["avatar"])?.let { cover(rule, url, it) }
        return ActorCandidate(rule.sourceId, id, name, avatar)
    }

    private fun magnet(rule: RuleV1, list: RuleList, node: RuleNode, requireCode: Boolean = false): MagnetCandidate? {
        fun field(name: String) = reader.field(node, list.fields[name])
        val code = field("code")
        val title = field("title")
        if (requireCode && (code == null || title == null)) return null
        val suppliedHash = field("infoHash")
        val uri = field("uri")?.takeIf { shortMagnet(it) != null } ?: suppliedHash?.let(::magnetFromHash) ?: return null
        val normalized = shortMagnet(uri) ?: return null
        val v1 = normalized.substringAfter("xt=urn:btih:", "").substringBefore('&').takeIf { it.length == 40 }
        val hash = v1?.uppercase() ?: normalized.substringAfter("xt=urn:btmh:1220", "").uppercase().takeIf { it.length == 64 }
        val date = field("date")
        return MagnetCandidate(
            uri, parseMagnetSize(field("size")), date, list.fields["tags"]?.let { reader.values(node, it) }.orEmpty(),
            hash, setOf(rule.sourceId), field("seeders")?.replace(",", "")?.toIntOrNull()?.takeIf { it >= 0 },
            title, magnetEpochDay(date), code,
        )
    }

    private fun streamLines(
        rule: RuleV1, config: RuleStreams, doc: RuleDocument, mediaId: String, targets: MutableMap<StreamRef, HttpUrl>,
    ): List<StreamLine> {
        fun episode(raw: String, label: String, id: String, number: Int? = null, title: String? = null): StreamEpisode? {
            val url = resourceUrl(rule, doc.url, raw) ?: return null
            val ref = StreamRef("stream.${UUID.randomUUID()}")
            targets[ref] = url
            return StreamEpisode(id, StreamCandidate(label, ref, config.sniff), number, title)
        }
        config.regex?.let {
            val entries = regex.find(it, doc.raw, true).distinct().mapIndexedNotNull { index, raw ->
                episode(raw, "第 ${index + 1} 集", "$mediaId-${index + 1}", index + 1)
            }
            return if (entries.isEmpty()) emptyList() else listOf(StreamLine("默认线路", entries))
        }
        val lines = config.lines ?: return emptyList()
        return doc.root.select(lines.item).mapIndexedNotNull { lineIndex, line ->
            val name = reader.field(line, lines.name) ?: "线路 ${lineIndex + 1}"
            val episodes = line.select(lines.episodes.item).mapIndexedNotNull { index, row ->
                val fields = lines.episodes.fields
                val raw = reader.field(row, fields["url"]) ?: return@mapIndexedNotNull null
                val title = reader.field(row, fields["title"])
                val label = reader.field(row, fields["label"]) ?: title ?: "第 ${index + 1} 集"
                val number = reader.field(row, fields["number"])?.toIntOrNull()
                val id = reader.field(row, fields["mediaId"]) ?: "$mediaId-${lineIndex + 1}-${index + 1}"
                episode(raw, label, id, number, title)
            }
            if (episodes.isEmpty()) null else StreamLine(name, episodes)
        }
    }

    private fun cover(rule: RuleV1, url: HttpUrl, raw: String): CoverRef? =
        resourceUrl(rule, url, raw)?.let { CoverRef(rule.sourceId, it.toString()) }

    private fun headers(rule: RuleV1, url: HttpUrl) = Headers.Builder().apply {
        if (rule.headers.userAgent != "default") add("User-Agent", rule.headers.userAgent)
        rule.headers.referer?.let {
            add("Referer", ruleUrl(url, it, emptyMap(), rule.policy(sameSource = true)).toString())
        }
    }.build()

    private fun resourceUrl(rule: RuleV1, base: HttpUrl, value: String, sameSource: Boolean = false): HttpUrl? = try {
        if (value.length > 4096) null else base.resolve(value)?.let(rule.policy(sameSource)::check)
    } catch (_: IOException) { null }

    private inline fun <T> extract(block: () -> T): SourceResult<T> = try {
        SourceResult.Success(block())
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

private fun magnetFromHash(value: String): String? {
    normalizeInfoHash(value)?.let { return "magnet:?xt=urn:btih:$it" }
    if (value.length == 64 && value.all { it in "0123456789abcdefABCDEF" }) {
        return shortMagnet("magnet:?xt=urn:btmh:1220$value")
    }
    return null
}

private val sizeFormat = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(B|[KMGT]I?B)?""", RegexOption.IGNORE_CASE)

private fun parseMagnetSize(value: String?): Long? {
    if (value == null || value.length > 40) return null
    val parts = sizeFormat.matchEntire(value.replace(",", ""))?.groupValues ?: return null
    val unit = parts[2].uppercase()
    val power = if (unit.length <= 1) 0 else "KMGT".indexOf(unit[0]) + 1
    var result = parts[1].toDoubleOrNull() ?: return null
    repeat(power) { result *= if ('I' in unit) 1024 else 1000 }
    return result.takeIf { it.isFinite() && it < Long.MAX_VALUE.toDouble() }?.toLong()
}
