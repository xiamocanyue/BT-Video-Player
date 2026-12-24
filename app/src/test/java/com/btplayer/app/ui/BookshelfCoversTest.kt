package com.btplayer.app.ui

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.data.db.TorrentFileEntity
import com.btplayer.app.data.settings.AppSettings
import com.btplayer.app.domain.MediaDetail
import com.btplayer.app.domain.ProfileResult
import com.btplayer.app.domain.TorrentCardUiModel
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.home.BookshelfCovers
import com.btplayer.app.ui.home.bookshelfCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

class BookshelfCoversTest {
    private val card = TorrentCardUiModel(
        "id", "Collection", null, null, TorrentLifecycle.READY,
        RetentionIntent.PINNED, UserRunIntent.PAUSE, 100, 0,
    )
    private val video = TorrentFileEntity("id", 0, "OTHER-456/private abc-123 CD02.mp4", 100, false, true)
    private val cover = CoverRef("media", "https://example.org/cover.jpg")

    fun acceptsOnlyOneCodeFromSelectedVideosAndTitle() {
        fun code(vararg paths: String) = bookshelfCode(card, paths.map { video.copy(relativePath = it) })
        assertEquals("ABC-123", bookshelfCode(card, listOf(video,
            video.copy(relativePath = "BAD-321.mp4", selectedForDownload = false),
            video.copy(relativePath = "BAD-321.mkv", isPadding = true),
            video.copy(relativePath = "BAD-321.ass"))))
        assertEquals("ABC-123", code("abc-123.mp4", "ABC-123.CD02.mkv"))
        assertEquals("FC2-PPV-123456", code("fc2ppv123456.mkv"))
        assertEquals("1PONDO-123456_789", code("1pondo-123456_789.mp4"))
        assertEquals("ABC-123", bookshelfCode(card.copy(title = "ABC-123"), listOf(video.copy(relativePath = "clip.mp4"))))
        assertEquals(null, bookshelfCode(card.copy(title = "ABC-123"), emptyList()))
        assertEquals(null, code("Holiday 2024.mp4", "IMG_1234.mp4", "DSC-5678.mkv"))
        assertEquals(null, code("ABC-123.mp4", "ABC-1234.mp4"))
        assertEquals(null, code("ABC-123.mp4", "XYZ456.mp4"))
        assertEquals(null, bookshelfCode(card.copy(title = "ABC-124"), listOf(video)))
    }

    fun localAndUnavailableTasksDoNotStartLookups() = runBlocking {
        check(!AppSettings().onlineBookshelfCovers)
        var reads = 0
        val loader = BookshelfCovers({ reads++; listOf(video) }, { error("unexpected query") })
        for (skip in listOf(card.copy(coverPath = "/local.jpg"), card.copy(inDownloadList = false),
            card.copy(retention = RetentionIntent.EPHEMERAL), card.copy(lifecycle = TorrentLifecycle.DELETED),
            card.copy(runBlock = RunBlockReason.NETWORK_STOPPED), card.copy(runBlock = RunBlockReason.WIFI_REQUIRED))) {
            assertEquals(null, loader.lookup(skip))
        }
        assertEquals(0, reads)
    }

    fun lookupChecksProfileAndCoalescesRepeatedCards() = runBlocking {
        var now = 0L
        val queries = mutableListOf<String>()
        var returned = "ABC-1234"
        val loader = BookshelfCovers({ listOf(video.copy(torrentId = it)) }, {
            queries += it
            flowOf(ProfileResult.Found(MediaDetail("media", "key", "Demo", returned, cover), setOf("media"), true))
        }, { now })
        assertEquals(null, loader.lookup(card))
        returned = "abc-123"
        assertEquals(null, loader.lookup(card))
        now += 60_000
        val first = async { loader.lookup(card) }
        val second = async { loader.lookup(card.copy(torrentId = "other")) }
        assertEquals(cover, first.await())
        assertEquals(cover, second.await())
        assertEquals(listOf("ABC-123", "ABC-123"), queries)
    }

    fun failureKeepsPlaceholderAndCancellationPropagates() = runBlocking {
        val failed = BookshelfCovers({ listOf(video) }, { flow { throw java.io.IOException() } })
        assertEquals(null, failed.lookup(card))
        val cancelled = BookshelfCovers({ listOf(video) }, { flow { throw CancellationException() } })
        check(runCatching { cancelled.lookup(card) }.exceptionOrNull() is CancellationException)
    }
}
