package com.btplayer.app.engine.bt

import android.net.Network
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.core.network.TorrentPrivacy
import com.btplayer.app.core.network.publicRoute
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

internal const val MAX_TORRENT_BYTES = 8 * 1024 * 1024

internal class PublicMetadataCacheClient(client: OkHttpClient) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    suspend fun fetch(
        privacy: TorrentPrivacy,
        aliases: List<TorrentHashAlias>,
        activeNetwork: Network? = null,
        activeVpn: Network? = null,
    ): ByteArray? {
        if (privacy != TorrentPrivacy.PUBLIC) return null
        val v1 = aliases.firstOrNull { it.hashKind == HashKind.V1 } ?: return null
        val hash = v1.hashBytes.joinToString("") { "%02X".format(it.toInt() and 255) }
        // Fixed HTTPS endpoints only. Never follow a redirect with this network's DNS exception.
        val transport = client.newBuilder().proxy(Proxy.NO_PROXY)
            .publicRoute(activeNetwork, activeVpn, client.dns)
            .build()
        val urls = listOf(
            "https://itorrents.org/torrent/$hash.torrent",
            "https://btcache.me/torrent/$hash",
            "https://torrage.info/torrent.php?h=$hash",
        )
        return coroutineScope {
            val results = Channel<ByteArray?>(urls.size)
            val jobs = urls.map { url ->
                launch {
                    val bytes = fetchEndpoint(transport, url)
                    results.send(bytes?.takeIf { isVerifiedPublicMetadata(it, aliases) })
                }
            }
            try {
                repeat(urls.size) {
                    results.receive()?.let { return@coroutineScope it }
                }
                null
            } finally {
                jobs.forEach { it.cancel() }
            }
        }
    }

    private suspend fun fetchEndpoint(transport: OkHttpClient, url: String): ByteArray? =
        suspendCancellableCoroutine { continuation ->
            val call = transport.newCall(Request.Builder().url(url).build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resume(null) }

                override fun onResponse(call: Call, response: Response) {
                    val bytes = response.use {
                        val body = it.body
                        if (!it.isSuccessful || body == null || body.contentLength() > MAX_TORRENT_BYTES) null
                        else try {
                            body.byteStream().readBoundedTorrent()
                        } catch (_: IOException) {
                            null
                        }
                    }
                    continuation.resume(bytes)
                }
            })
        }

    private fun isVerifiedPublicMetadata(bytes: ByteArray, aliases: List<TorrentHashAlias>): Boolean {
        if (bytes.firstOrNull() != 'd'.code.toByte()) return false
        return try {
            val info = loadTorrent(bytes).torrentInfo
            !info.isPrivate && info.infoHashes().aliases().containsAll(aliases)
        } catch (_: RuntimeException) {
            false
        }
    }
}

internal fun java.io.InputStream.readBoundedTorrent(): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (output.size() > MAX_TORRENT_BYTES - count) throw IOException("Torrent metadata is too large")
        output.write(buffer, 0, count)
    }
}
