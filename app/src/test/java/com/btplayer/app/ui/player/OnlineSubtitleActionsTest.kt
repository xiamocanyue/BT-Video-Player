package com.btplayer.app.ui.player

import com.btplayer.app.domain.DownloadedSubtitle
import com.btplayer.app.engine.assertEquals
import java.io.File

internal fun onlineActionsFollowTheCurrentSubtitleBackend() {
    fun saved(ext: String, bytes: Long = 128) = DownloadedSubtitle(File("movie.$ext"), bytes, 0L)

    for (format in listOf("ass", "SSA", "VtT", " webvtt ", ".ass")) {
        check(subtitleDownloadOnly(format, srtOnly = true))
        check(!subtitleDownloadOnly(format, srtOnly = false))
    }
    for (format in listOf("srt", "ZIP", null, "", "unknown")) {
        check(!subtitleDownloadOnly(format, srtOnly = true))
    }
    for (ext in listOf("ass", "ssa", "vtt")) {
        assertEquals("系统播放器不支持", saved(ext).loadIssue(srtOnly = true))
        assertEquals(null, saved(ext).loadIssue(srtOnly = false))
    }
    for (srtOnly in listOf(false, true)) {
        assertEquals(null, saved("srt").loadIssue(srtOnly))
        assertEquals(null, saved("zip").loadIssue(srtOnly))
        assertEquals("空文件，请重新下载", saved("ass", 0).loadIssue(srtOnly))
        assertEquals("文件过大，请换一份字幕", saved("vtt", 4_194_305).loadIssue(srtOnly))
    }
}
