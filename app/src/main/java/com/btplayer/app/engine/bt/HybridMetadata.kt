package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentHashAlias

/** Only verified metadata can link two independent magnet handles. Never pick a partial match. */
internal fun <T : Any> hybridReplacementPeer(
    verified: List<TorrentHashAlias>,
    current: T,
    tasks: Collection<T>,
    aliases: (T) -> List<TorrentHashAlias>,
): T? {
    require(verified.containsAll(aliases(current)))
    if (verified.size != 2) return null
    val other = tasks.filter { it !== current && aliases(it).any(verified::contains) }
    require(other.size <= 1) { "Ambiguous hybrid torrent handles" }
    return other.singleOrNull()?.also { require(verified.containsAll(aliases(it))) }
}
