package com.btplayer.app.engine.source

import com.btplayer.app.core.model.normalizeInfoHash
import com.btplayer.app.core.model.shortMagnet
import com.btplayer.app.domain.MagnetCandidate

internal fun MagnetCandidate.matchesWorkCode(code: String): Boolean =
    title != null && code in extractWorkCodes(title)

internal fun mergeMagnetCandidates(magnets: List<MagnetCandidate>): List<MagnetCandidate> {
    val unique = linkedMapOf<String, MagnetCandidate>()
    for (item in magnets) {
        // Until we have a validated hash, only deduplicate within the same source and detail URL.
        if (item.uri.isEmpty() && !item.detailUrl.isNullOrBlank()) {
            val source = item.sourceIds.singleOrNull() ?: continue
            unique.putIfAbsent("detail:$source:${item.detailUrl}", item)
            continue
        }
        val short = shortMagnet(item.uri) ?: continue
        val primary = short.substringAfter("xt=urn:btih:", "").substringBefore('&')
        val v2 = short.substringAfter("xt=urn:btmh:1220", "").substringBefore('&').takeIf { it.length == 64 }
        val hash = item.infoHash?.let(::normalizeInfoHash) ?: normalizeInfoHash(primary)
            ?: v2?.uppercase() ?: continue
        if (hash.all { it == '0' }) continue
        val former = unique[hash]
        unique[hash] = if (former == null) item.copy(infoHash = hash) else former.copy(
            sourceIds = former.sourceIds + item.sourceIds,
            seeders = listOfNotNull(former.seeders, item.seeders).maxOrNull(),
            sizeBytes = former.sizeBytes ?: item.sizeBytes,
            date = former.date ?: item.date,
            epochDay = former.epochDay ?: item.epochDay,
            title = former.title ?: item.title,
            upstream = former.upstream ?: item.upstream,
            lastSeenDay = listOfNotNull(former.lastSeenDay, item.lastSeenDay).maxOrNull(),
        )
    }
    return unique.values.toList()
}
