package com.btplayer.app.engine.bt

/** One watchdog per preview. Merely adding, dropping or retrying a request is not progress. */
internal class PreviewProgress {
    private val blocks = mutableMapOf<Int, Int>()
    var revision = 0L
        private set

    fun update(targets: Set<Int>, verified: (Int) -> Boolean, partial: Map<Int, Int>) {
        for (piece in targets) {
            val count = if (verified(piece)) Int.MAX_VALUE else partial[piece] ?: 0
            if (count > (blocks[piece] ?: 0)) {
                blocks[piece] = count
                revision++
            }
        }
    }
}
