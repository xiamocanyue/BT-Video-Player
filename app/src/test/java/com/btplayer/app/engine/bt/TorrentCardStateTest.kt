package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.engine.assertEquals

class TorrentCardStateTest {
    fun publishesFirstRecordsBeforeSelectionsAreRestored() {
        val state = TorrentCardState()
        val first = card("first", selected = false)
        state.publish(listOf(first))
        assertEquals(listOf(first), state.cards.value)
        check(!state.hasSelection("first"))

        state.rememberSelection("first")
        val restored = first.copy(inDownloadList = true)
        state.publish(listOf(restored))
        assertEquals(listOf(restored), state.cards.value)
        check(state.hasSelection("first"))
    }

    fun retainsSelectedRecordsOnlyWhileTheyExist() {
        val state = TorrentCardState()
        val kept = card("kept", selected = true)
        val removed = card("removed", selected = true)
        state.rememberSelection(kept.torrentId)
        state.rememberSelection(removed.torrentId)
        state.publish(listOf(kept, removed))
        state.publish(listOf(kept))
        check(state.hasSelection("kept"))
        check(!state.hasSelection("removed"))
        state.publish(emptyList())
        check(state.cards.value.isEmpty() && !state.hasSelection("kept"))
    }

    private fun card(id: String, selected: Boolean) = TorrentCardUiModel(
        torrentId = id, title = id, code = null, coverPath = null,
        lifecycle = TorrentLifecycle.READY, retention = RetentionIntent.PINNED, userRunIntent = UserRunIntent.PAUSE,
        selectedBytes = null, verifiedSelectedBytes = null, inDownloadList = selected,
    )
}
