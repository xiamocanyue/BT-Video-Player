package com.btplayer.app.engine.source

import android.content.Context
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.disk.DiskCache
import coil.fetch.Fetcher
import coil.fetch.SourceResult as CoilSource
import coil.key.Keyer
import coil.request.Options
import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.network.NetworkStack
import com.btplayer.app.domain.SourceError
import com.btplayer.app.domain.SourceResult
import java.io.File
import java.io.IOException
import okio.Buffer

internal fun sourceCoverLoader(
    context: Context,
    network: NetworkStack,
    mirrors: SourceMirrors,
    findRule: (String) -> RuleV1?,
): ImageLoader {
    val client = network.imageClient()
    val engine = RuleEngine()
    return ImageLoader.Builder(context)
        .diskCache { DiskCache.Builder().directory(File(context.cacheDir, "source-cover-cache")).build() }
        .components {
            add(Keyer<CoverRef> { ref, _ -> findRule(ref.sourceId)?.let { sourceCoverCacheKey(ref, it.revision) } })
            add(Fetcher.Factory<CoverRef> { ref, options, imageLoader ->
                Fetcher {
                    val rule = findRule(ref.sourceId) ?: throw IOException("Cover source is unavailable")
                    if (RuleAccessMode.OKHTTP !in rule.access.cover) throw IOException("Cover HTTP is disabled")
                    val key = sourceCoverCacheKey(ref, rule.revision)
                    imageLoader.readSourceCover(key, options)?.let { return@Fetcher it }
                    if (!options.networkCachePolicy.readEnabled) throw IOException("Cover network access is disabled")
                    val url = rule.policy().url(ref.url)
                    val downloaded = mirrors.use(rule) { effective, origin ->
                        when (val result = client.get(rule.sourceId, url.toString(), effective.imagePolicy(), engine.headers(effective, origin))) {
                            is SourceResult.Success -> if (result.value.status in 200..299) result
                                else SourceResult.Failure(SourceError.Network)
                            is SourceResult.Failure -> result
                        }
                    }
                    val response = (downloaded as? SourceResult.Success)?.value ?: throw IOException("Cover request failed")
                    if (response.truncated || response.body.isEmpty()) throw IOException("Invalid cover size")
                    val mime = response.headers["Content-Type"]?.substringBefore(';')
                    if (mime != null && !mime.startsWith("image/", ignoreCase = true) && mime != "application/octet-stream") {
                        throw IOException("Invalid cover media type")
                    }
                    if (response.headers["Cache-Control"]?.contains("no-store", ignoreCase = true) != true) {
                        imageLoader.writeSourceCover(key, options, response.body)
                    }
                    CoilSource(ImageSource(Buffer().write(response.body), options.context), mime, DataSource.NETWORK)
                }
            })
        }.build()
}

@OptIn(ExperimentalCoilApi::class)
private fun ImageLoader.readSourceCover(key: String, options: Options): CoilSource? {
    if (!options.diskCachePolicy.readEnabled) return null
    val cache = diskCache ?: return null
    val snapshot = cache.openSnapshot(key) ?: return null
    return CoilSource(ImageSource(snapshot.data, cache.fileSystem, key, snapshot), null, DataSource.DISK)
}

@OptIn(ExperimentalCoilApi::class)
private fun ImageLoader.writeSourceCover(key: String, options: Options, bytes: ByteArray) {
    if (!options.diskCachePolicy.writeEnabled) return
    val cache = diskCache ?: return
    val editor = cache.openEditor(key) ?: return
    try {
        cache.fileSystem.write(editor.data) { write(bytes) }
        cache.fileSystem.write(editor.metadata) { }
        editor.commit()
    } catch (_: IOException) {
        runCatching { editor.abort() }
    }
}

@OptIn(ExperimentalCoilApi::class)
internal fun ImageLoader.clearSourceCovers() {
    memoryCache?.clear()
    diskCache?.clear()
}
