package com.btplayer.app.engine.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owned by one PlayerActivity. A late click must never satisfy a newer request. */
internal class OnlineVideoPicker {
    class Choice(val index: Int, val positionMs: Long)

    class Request(val labels: List<String>, val resumeMs: Long) {
        private val answer = CompletableDeferred<Choice>()

        fun choose(index: Int, resume: Boolean): Boolean =
            index in labels.indices && answer.complete(Choice(index, if (resume) resumeMs else 0L))

        internal suspend fun await() = try {
            answer.await()
        } finally {
            answer.cancel()
        }
    }

    private val current = MutableStateFlow<Request?>(null)
    val pending = current.asStateFlow()

    suspend fun select(labels: List<String>, resumeMs: Long): Choice {
        val request = Request(labels, resumeMs)
        current.value = request
        return try {
            request.await()
        } finally {
            current.compareAndSet(request, null)
        }
    }
}
