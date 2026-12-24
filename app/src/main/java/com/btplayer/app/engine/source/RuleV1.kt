package com.btplayer.app.engine.source

import com.btplayer.app.core.network.SourceNetworkPolicy
import com.btplayer.app.domain.SourceCapabilities
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal class RuleV1(
    val schema: Int,
    val sourceId: String,
    val revision: String,
    val name: String,
    val kinds: Set<RuleKind>,
    val origin: RuleOrigin,
    val domains: RuleDomains,
    val access: RuleAccess,
    val headers: RuleHeaders = RuleHeaders(),
    val endpoints: Map<String, RuleEndpoint>,
    val lists: Map<String, RuleList> = emptyMap(),
    val detail: RuleDetail? = null,
) {
    fun policy(sameSource: Boolean = false) = SourceNetworkPolicy(
        allowHttp = domains.allowHttp,
        allowedHosts = if (sameSource) domains.candidates.map { SourceNetworkPolicy(domains.allowHttp).url(it).host }.toSet()
            else null,
    )

    fun imagePolicy() = policy().copy(vpnImageHosts = policy(sameSource = true).allowedHosts.orEmpty())

    // A form on the detail endpoint accepts an exact code, never a free-text search.
    val isProfileFallback: Boolean get() = endpoints["detail"]?.method == RuleMethod.POST_FORM

    fun capabilities() = SourceCapabilities(
        search = "search" in endpoints && RuleKind.MEDIA in kinds,
        detail = "detail" in endpoints,
        magnets = detail?.magnets != null,
        actorSearch = "actorSearch" in endpoints,
        actorWorks = "actorWorks" in endpoints,
        magnetSearch = RuleKind.MAGNET in kinds && "search" in endpoints,
        subtitleSearch = RuleKind.SUBTITLE in kinds && "search" in endpoints,
    )
}

@Serializable
internal enum class RuleKind {
    @SerialName("media") MEDIA, @SerialName("magnet") MAGNET, @SerialName("subtitle") SUBTITLE,
}

@Serializable
internal class RuleOrigin(val repo: String, val commit: String, val license: String)

@Serializable
internal class RuleDomains(
    val candidates: List<String>,
    val publishPage: String? = null,
    val signature: RuleSignature? = null,
    val allowHttp: Boolean = false,
    val probePath: String? = null,
)

@Serializable
internal class RuleSignature(val path: String, val selector: String, val attr: String? = null, val equals: String)

@Serializable
internal enum class RuleAccessMode { OKHTTP, WEBVIEW_SESSION }

@Serializable
internal class RuleAccess(
    val html: Set<RuleAccessMode>,
    val cover: Set<RuleAccessMode> = emptySet(),
)

@Serializable
internal class RuleHeaders(val userAgent: String = "default", val referer: String? = null)

@Serializable
internal enum class RuleFormat {
    @SerialName("html") HTML, @SerialName("json") JSON,
    @SerialName("xml") XML, @SerialName("rss") RSS,
}

@Serializable
internal enum class RuleMethod { GET, POST_JSON, POST_FORM }

@Serializable
internal class RuleEndpoint(
    val path: String,
    val list: String? = null,
    val format: RuleFormat = RuleFormat.HTML,
    val fromMediaLink: Boolean = false,
    val method: RuleMethod = RuleMethod.GET,
    val body: Map<String, JsonPrimitive> = emptyMap(),
    val pageSize: Int? = null,
    val magnetLink: RuleSelector? = null,
) {
    fun supportsPaging() = sequenceOf(path).plus(body.values.asSequence().map { it.content })
        .any { "{offset}" in it || "{page}" in it }
}

internal fun RuleV1.isMagnetEndpoint(name: String): Boolean =
    RuleKind.MAGNET in kinds && name == "search"

@Serializable(with = RuleSelectorSerializer::class)
internal class RuleSelector(
    val sel: String? = null,
    val xpath: String? = null,
    val json: String? = null,
    val attr: String? = null,
    val text: Boolean = false,
    val all: Boolean = false,
    val regex: String? = null,
    val from: String? = null,
)

@Serializable
private class RuleSelectorData(
    val sel: String? = null, val xpath: String? = null, val json: String? = null,
    val attr: String? = null, val text: Boolean = false, val all: Boolean = false,
    val regex: String? = null, val from: String? = null,
)

internal object RuleSelectorSerializer : KSerializer<RuleSelector> {
    private val delegate = RuleSelectorData.serializer()
    override val descriptor = delegate.descriptor

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): RuleSelector {
        val jsonDecoder = decoder as JsonDecoder
        val raw = jsonDecoder.decodeJsonElement()
        if (raw is JsonPrimitive && raw.isString) return RuleSelector(sel = raw.content)
        val data = jsonDecoder.json.decodeFromJsonElement(delegate, raw)
        return RuleSelector(data.sel, data.xpath, data.json, data.attr, data.text, data.all, data.regex, data.from)
    }

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: RuleSelector) {
        encoder.encodeSerializableValue(delegate, RuleSelectorData(
            value.sel, value.xpath, value.json, value.attr, value.text, value.all, value.regex, value.from,
        ))
    }
}

@Serializable
internal class RuleList(
    val item: RuleSelector,
    val fields: Map<String, RuleSelector>,
    val hasMore: RuleSelector? = null,
    val from: String? = null,
)

@Serializable
internal class RuleDetail(
    val title: RuleSelector,
    val code: RuleSelector? = null,
    val cover: RuleSelector? = null,
    val date: RuleSelector? = null,
    val actorNames: RuleSelector? = null,
    val studio: RuleSelector? = null,
    val label: RuleSelector? = null,
    val series: RuleSelector? = null,
    val durationMinutes: RuleSelector? = null,
    val tags: RuleSelector? = null,
    val sampleImages: RuleSelector? = null,
    val actors: RuleList? = null,
    val magnets: RuleList? = null,
    val requests: List<RuleDetailRequest> = emptyList(),
)

@Serializable
internal class RuleDetailRequest(
    val name: String,
    val path: String,
    val variables: Map<String, RuleSelector> = emptyMap(),
    val format: RuleFormat = RuleFormat.HTML,
)
