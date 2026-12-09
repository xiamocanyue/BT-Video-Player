package com.btplayer.app.engine.bt

/** Select a file if a verified piece overlaps any of its bytes, including a shared boundary. */
internal fun verifiedLegacySelection(filePieces: Map<Int, IntRange>, verified: (Int) -> Boolean): Set<Int> =
    filePieces.filterValues { pieces -> pieces.any(verified) }.keys
