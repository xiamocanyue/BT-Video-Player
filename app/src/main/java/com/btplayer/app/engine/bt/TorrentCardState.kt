package com.btplayer.app.engine.bt

import com.btplayer.app.domain.TorrentCardUiModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Owned by the coordinator mailbox. The first Room emission can precede native task restoration. */
internal class TorrentCardState {
    private val downloadIds = mutableSetOf<String>()
    private val mutableCards = MutableStateFlow<List<TorrentCardUiModel>>(emptyList())
    val cards: StateFlow<List<TorrentCardUiModel>> = mutableCards

    fun rememberSelection(id: String) {
        downloadIds.add(id)
    }

    fun hasSelection(id: String): Boolean = id in downloadIds

    fun publish(next: List<TorrentCardUiModel>) {
        // Keep selections through handle replacement, but never carry them across a forgotten record.
        downloadIds.retainAll(next.mapTo(hashSetOf()) { it.torrentId })
        mutableCards.value = next
    }
}
