package com.btplayer.app.engine.source

import com.btplayer.app.core.model.ActorCandidate
import com.btplayer.app.core.model.ActorRef
import com.btplayer.app.core.model.DiscoverFeedItem
import com.btplayer.app.core.model.MediaRef
import com.btplayer.app.engine.assertEquals

class DiscoverAggregationTest {
    fun mergesWorkNumbersAcrossSourcesWithoutMergingUnknownTitles() {
        val first = DiscoverFeedItem("one/source", "work1", "Title", "abc 123")
        val other = DiscoverFeedItem("two/source", "work2", "Title", "ＡＢＣ-１２３")
        val unknown = DiscoverFeedItem("one/source", "work3", "Same title")
        val separate = DiscoverFeedItem("two/source", "work4", "Same title")
        val result = mergeDiscoverItems(listOf(first, first, other, unknown, separate))
        assertEquals(listOf("work1", "work3", "work4"), result.map { it.stableMediaId })
        assertEquals(listOf(MediaRef("two/source", "work2")), result.first().alternateSources)
    }

    fun groupsActorsByNormalizedNameAndKeepsAlternateSources() {
        val primary = ActorCandidate("one/source", "actor1", "Lina")
        val alternate = ActorCandidate("two/source", "actor2", " Ｌｉｎａ ")
        val distinct = ActorCandidate("two/source", "actor3", "Lin")
        val actors = mergeActors(listOf(primary, alternate, distinct))
        assertEquals(listOf("actor1", "actor3"), actors.map { it.actorKey })
        assertEquals(listOf(ActorRef("two/source", "actor2")), actors.first().alternateSources)
    }
}
