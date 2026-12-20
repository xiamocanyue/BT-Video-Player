package com.btplayer.app.ui.search

import com.btplayer.app.domain.MagnetCandidate
import com.btplayer.app.engine.source.magnetEpochDay
import com.btplayer.app.engine.source.matchesWorkCode
import com.btplayer.app.engine.source.normalizeWorkCode
import java.time.LocalDate
import java.util.Locale
import kotlin.math.ln

internal enum class MagnetOrder(val label: String) {
    RELEVANCE("综合"), SEEDERS("做种人数"), DATE("发布时间"), SIZE("文件大小"), SOURCES("来源数"),
}

/** A hit from a direct tracker and the same hit through Knaben represent one source. */
internal fun MagnetCandidate.independentSources(): Int {
    val name = upstream ?: return sourceIds.size
    if ("btplayer/knaben" !in sourceIds) return sourceIds.size
    fun key(input: String) = input.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
    return (sourceIds - "btplayer/knaben").map { key(it.substringAfterLast('/')) }
        .plus(key(name)).distinct().size
}

internal fun orderedMagnets(
    input: List<MagnetCandidate>, query: String, order: MagnetOrder, source: String?,
    seeded: Boolean, today: Long = LocalDate.now().toEpochDay(), literal: Boolean = false,
): List<MagnetCandidate> {
    val matches = input.filter { (source == null || source in it.sourceIds) && (!seeded || (it.seeders ?: 0) > 0) }
    val code = if (literal) null else normalizeWorkCode(query)
    val words = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    fun MagnetCandidate.day() = epochDay ?: magnetEpochDay(date)
    fun relevance(item: MagnetCandidate): Double {
        val title = item.title.orEmpty()
        val exact = when {
            code != null && item.matchesWorkCode(code) -> 1.0
            title.equals(query, ignoreCase = true) -> 1.0
            words.isEmpty() -> 0.0
            else -> 0.85 * words.count { title.contains(it, ignoreCase = true) } / words.size
        }
        val seeds = item.seeders?.let { ln(1.0 + it.coerceIn(0, 1_000)) / ln(1001.0) } ?: 0.0
        val recency = item.day()?.let { 1.0 / (1 + (today - it).coerceAtLeast(0) / 365.0) } ?: 0.0
        val active = item.lastSeenDay?.let { 1.0 / (1 + (today - it).coerceAtLeast(0) / 30.0) } ?: 0.0
        return 40 * exact + 25 * seeds + 15 * active + 10 * recency + 10 * item.independentSources().coerceAtMost(4) / 4.0
    }
    return when (order) {
        MagnetOrder.RELEVANCE -> matches.map { it to relevance(it) }.sortedByDescending { it.second }.map { it.first }
        MagnetOrder.SEEDERS -> matches.sortedByDescending { it.seeders }
        MagnetOrder.DATE -> matches.sortedByDescending { it.day() }
        MagnetOrder.SIZE -> matches.sortedByDescending { it.sizeBytes }
        MagnetOrder.SOURCES -> matches.sortedByDescending { it.independentSources() }
    }
}
