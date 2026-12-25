package com.btplayer.app.ui.home

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.engine.bt.videoExtensions
import com.btplayer.app.ui.detail.isDetailVideo

internal fun torrentVideoTypesMatchTheEngineAndKeepCompanions() {
    for (extension in videoExtensions) {
        val path = "Season/Orbit.02." + extension.uppercase()
        check(isVideo(path) && isDetailVideo(path)) { "Missing video entry for $path" }
        val files = listOf(
            TorrentFileLayout(0, path, 1024),
            TorrentFileLayout(1, "Season/cover.jpg", 256),
            TorrentFileLayout(2, "Season/Orbit.02.zh-CN.srt", 512),
            TorrentFileLayout(3, "Season/notes.txt", 256),
        )
        check(defaultSelectFiles(files) == setOf(0, 1, 2)) { "Missing default selection for $path" }
    }
    for (path in listOf("clip.3gp.srt", "clip.vob/cover.jpg", "sample.mxf.tmp", "rmvb", "notes")) {
        check(!isVideo(path) && !isDetailVideo(path)) { "Unexpected video entry for $path" }
    }
}

internal fun torrentDefaultSelectionStillSkipsTrailersAndPadding() {
    val files = listOf(
        TorrentFileLayout(0, "Show.RMVB", 40L * 1024 * 1024),
        TorrentFileLayout(1, "Trailer.mp4", 1024),
        TorrentFileLayout(2, "Padding.VOB", 40L * 1024 * 1024, isPadding = true),
        TorrentFileLayout(3, "Show.ass", 512),
        TorrentFileLayout(4, "cover.png", 256),
    )
    check(defaultSelectFiles(files) == setOf(0, 3, 4))
    check(defaultSelectFiles(files.drop(2)) == setOf(4))
}
