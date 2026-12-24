package com.btplayer.app.ui

import com.btplayer.app.core.model.ParseDiagnostics
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.domain.TorrentParseState
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.home.MagnetInput
import com.btplayer.app.ui.home.ParseQueue
import com.btplayer.app.ui.home.ParseSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

class ParseQueueTest {
    private val diagnostics = ParseDiagnostics(0, null, 0, 0, 0)
    private fun ready(id: String) = TorrentParseState.Ready(
        id, listOf(TorrentFileLayout(2, "$id/movie.mp4", 42L)), false, diagnostics,
    )
    private fun magnet(name: String) = MagnetInput("magnet:?private-$name", name)

    fun remainsSubscribedWithNoScreenAndReleasesOnCompletion() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            var starts = 0
            val queue = ParseQueue(scope) { starts++ }
            val state = MutableStateFlow<TorrentParseState>(TorrentParseState.Resolving(diagnostics))
            val id = queue.submit(listOf(ParseSource(magnet("Title")) { state }))
            assertEquals(1, state.subscriptionCount.value)
            assertEquals("Title", queue.groups.value.single().title)
            // Submitting a second link and completing it must not replace the first waiter.
            queue.submit(listOf(ParseSource(magnet("Second")) { flowOf(ready("second")) }))
            assertEquals(2, starts)
            assertEquals(1, queue.groups.value.sumOf { it.activeMagnets })
            state.value = ready("first")
            assertEquals(0, state.subscriptionCount.value)
            val first = queue.groups.value.single { it.id == id }
            assertEquals("first", first.title)
            assertEquals(setOf(2), first.choices.singleFiles.value)
            first.choices.singleFiles.value = emptySet()
            check(first.status.contains("选择下载文件"))
            queue.pinned("second")
            assertEquals(first, queue.groups.value.single())
            check(queue.groups.value.single().choices.singleFiles.value.isEmpty())
            queue.dismiss(id)
            check(queue.groups.value.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    fun batchLimitsAreSharedAndPartialPinPreservesUnfinishedRows() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val queue = ParseQueue(scope) {}
            val states = List(6) { MutableStateFlow<TorrentParseState>(TorrentParseState.Resolving(diagnostics)) }
            val inputs = states.mapIndexed { i, state -> ParseSource(magnet("Item $i")) { state } }
            val id = queue.submit(inputs.take(5))
            queue.submit(inputs.drop(5))
            assertEquals(listOf(1, 1, 1, 1, 0, 0), states.map { it.subscriptionCount.value })
            val document = queue.submit(listOf(ParseSource(null) { flowOf(ready("local")) }))
            check(queue.groups.value.single { it.id == document }.ready == 1)
            states[0].value = ready("one")
            states[1].value = ready("one")
            assertEquals(listOf(0, 0, 1, 1, 1, 1), states.map { it.subscriptionCount.value })
            val choices = queue.groups.value.single { it.id == id }.choices
            choices.batchFiles.value = mapOf("two" to setOf(2))
            queue.pinned("one")
            val batch = queue.groups.value.single { it.id == id }
            check(batch.batch && batch.resolving == 3 && batch.rows.size == 3)
            assertEquals(setOf(2), batch.choices.batchFiles.value["two"])
            queue.dismiss(id)
            assertEquals(listOf(0, 0, 0, 0, 0, 1), states.map { it.subscriptionCount.value })
            queue.stopAll()
            check(states.all { it.subscriptionCount.value == 0 })
            assertEquals(1, queue.groups.value.single { it.id == document }.ready)
        } finally {
            scope.cancel()
        }
    }

    fun stopRetryAndSharedWaitersDoNotInterfere() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val queue = ParseQueue(scope) {}
            val state = MutableStateFlow<TorrentParseState>(
                TorrentParseState.Resolving(diagnostics.copy(stillSearching = true, canStop = true)),
            )
            val input = ParseSource(magnet("A")) { state }
            val id = queue.submit(listOf(input))
            queue.submit(listOf(ParseSource(magnet("B")) { state }))
            queue.stop(id, input)
            assertEquals(1, state.subscriptionCount.value)
            check(queue.groups.value.last().rows.single().state is TorrentParseState.Failed)
            queue.retry(id, input)
            queue.retry(id, input)
            assertEquals(2, state.subscriptionCount.value)
            state.value = ready("shared")
            queue.pinned("shared")
            check(queue.groups.value.isEmpty())
            queue.retry(id, input)
            assertEquals(0, state.subscriptionCount.value)
            val broken = ParseSource(magnet("C")) { flow { error("bad input") } }
            queue.submit(listOf(broken))
            check(queue.groups.value.single().rows.single().state is TorrentParseState.Failed)
        } finally {
            scope.cancel()
        }
    }
}
