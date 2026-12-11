package com.btplayer.app.engine.source

import com.btplayer.app.core.network.SourceNetworkPolicy
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

@Serializable
private data class ManifestDocument(
    val publisher: String,
    val publicKey: String? = null,
    val rules: List<ManifestRule>,
    val signature: String? = null,
)

@Serializable
private data class ManifestPayload(
    val publisher: String,
    val publicKey: String,
    val rules: List<ManifestRule>,
)

@Serializable
private data class ManifestRule(val sourceId: String, val revision: String, val url: String, val sha256: String)

internal class SubscriptionEntry(val sourceId: String, val revision: String, val url: HttpUrl, val sha256: String)

internal class VerifiedManifest(
    val publisher: String,
    val fingerprint: String?,
    val entries: List<SubscriptionEntry>,
)

private val publisherPattern = Regex("[a-z0-9]+(?:[.-][a-z0-9]+)*")
private val ruleNamePattern = Regex("[a-z0-9]+(?:[._-][a-z0-9]+)*")
private val sha256Pattern = Regex("[0-9a-fA-F]{64}")
private val manifestJson = Json { ignoreUnknownKeys = false }

internal fun decodeSubscriptionManifest(input: String, origin: HttpUrl): VerifiedManifest {
    val manifest = try {
        manifestJson.decodeFromString<ManifestDocument>(input)
    } catch (_: SerializationException) {
        throw RuleInvalid("订阅清单字段无效")
    }
    checkRule(manifest.publisher.length in 1..64 && publisherPattern.matches(manifest.publisher), "发布者命名空间无效")
    checkRule(manifest.rules.size in 1..64, "订阅规则数量不在允许范围内")
    checkRule((manifest.publicKey == null) == (manifest.signature == null), "公钥和签名必须同时提供")
    val fingerprint = manifest.publicKey?.let { publicKey ->
        val key = decodeBase64(publicKey, 32)
        val signature = decodeBase64(checkNotNull(manifest.signature), 64)
        val payload = ManifestPayload(manifest.publisher, publicKey, manifest.rules)
        val bytes = manifestJson.encodeToString(ManifestPayload.serializer(), payload).encodeToByteArray()
        val verified = runCatching {
            Ed25519Signer().run {
                init(false, Ed25519PublicKeyParameters(key, 0))
                update(bytes, 0, bytes.size)
                verifySignature(signature)
            }
        }.getOrDefault(false)
        checkRule(verified, "订阅清单签名验证失败")
        sha256Hex(key)
    }
    val ids = hashSetOf<String>()
    val entries = manifest.rules.map {
        checkRule(it.sourceId.length <= 128 && it.sourceId.substringBefore('/') == manifest.publisher &&
            ruleNamePattern.matches(it.sourceId.substringAfter('/', "")) && ids.add(it.sourceId), "订阅源标识重复或不属于发布者")
        checkRule(it.revision.length in 1..64 && it.revision.isNotBlank() &&
            sha256Pattern.matches(it.sha256), "订阅规则版本或 SHA-256 无效")
        checkRule(it.url.length in 1..2048 && it.url.none { ch -> ch == '\\' || ch.isWhitespace() || ch.isISOControl() },
            "订阅规则地址无效")
        val url = try {
            SourceNetworkPolicy().check(origin.resolve(it.url) ?: throw RuleInvalid("订阅规则地址无效"))
        } catch (_: IOException) {
            throw RuleInvalid("订阅规则地址不符合网络策略")
        }
        checkRule(url.fragment == null, "订阅规则地址不能包含片段")
        SubscriptionEntry(it.sourceId, it.revision, url, it.sha256.lowercase())
    }
    return VerifiedManifest(manifest.publisher, fingerprint, entries)
}

private fun decodeBase64(value: String, size: Int): ByteArray {
    val bytes = try {
        Base64.getDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
        throw RuleInvalid("订阅公钥或签名不是有效 Base64")
    }
    checkRule(bytes.size == size && Base64.getEncoder().encodeToString(bytes) == value, "订阅公钥或签名格式无效")
    return bytes
}

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

internal fun decodeSubscriptionRule(bytes: ByteArray, entry: SubscriptionEntry): RuleV1 {
    checkRule(sha256Hex(bytes) == entry.sha256, "订阅规则 SHA-256 不匹配")
    return RuleCodec.decode(bytes).also {
        checkRule(it.sourceId == entry.sourceId && it.revision == entry.revision, "规则标识或版本与清单不一致")
    }
}
