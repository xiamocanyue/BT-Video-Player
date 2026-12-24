package com.btplayer.app.ui

import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.data.db.TorrentFileEntity
import com.btplayer.app.engine.assertEquals

class PreviewPlaybackTest {
    private val file = TorrentFileRef("series", 7)
    private val episode = TorrentFileEntity("series", 7, "Season 2/Episode 07.MKV", 500L, false, true)

    fun previewUsesOriginalIndexAndFileNameEvenInSparseLists() {
        val files = listOf(
            episode.copy(torrentId = "other", relativePath = "Other.mp4"),
            episode.copy(fileIndex = 0, relativePath = "Trailer.mp4"),
            episode.copy(fileIndex = 3, relativePath = "Episode 07.srt"),
            episode,
        )
        assertEquals("Episode 07.MKV", file.previewVideoTitle(files))
        assertEquals("Trailer.mp4", file.copy(fileIndex = 0).previewVideoTitle(files))
        assertEquals(null, file.copy(fileIndex = 1).previewVideoTitle(files))
    }

    fun missingOrInvalidPreviewDoesNotFallBackToAnotherFile() {
        for (invalid in listOf(
            episode.copy(torrentId = "other"),
            episode.copy(isPadding = true),
            episode.copy(sizeBytes = 0),
            episode.copy(relativePath = "Episode 07.mkv.srt"),
        )) {
            assertEquals(null, file.previewVideoTitle(listOf(invalid, episode.copy(fileIndex = 0))))
        }
        assertEquals(null, file.previewVideoTitle(emptyList()))
    }
}
