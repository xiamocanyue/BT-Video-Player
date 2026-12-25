package com.btplayer.app.engine.preview

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.bt.PieceUnavailable
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException

class PreviewFailureTest {
    fun guidesPlaybackWhenPlatformDecoderRejectsLimitedContainers() {
        val rejected = RuntimeException("setDataSource failed: status = 0x80000000")
        for (extension in listOf("mpg", "mpeg", "rm", "asf", "mxf", "avi", "flv", "rmvb", "wmv", "vob")) {
            assertEquals(true, isPreviewFormatFailure("打开解码器", rejected, extension, false))
        }
        assertEquals(false, isPreviewFormatFailure("抽帧", IOException("write failed"), "mpeg", false))
        for (extension in listOf("avi", "flv", "rmvb", "wmv", "vob")) {
            assertEquals(true, isPreviewFormatFailure("抽帧", IOException("Decoder returned null frame"), extension, false))
        }
        assertEquals(true, isPreviewFormatFailure("抽帧", UnsupportedPreviewFormat("10-bit HEVC"), "mp4", false))
        assertEquals(false, isPreviewFormatFailure("打开解码器", rejected, "3gp", false))
        assertEquals(false, isPreviewFormatFailure("缓冲头尾索引", rejected, "mpeg", false))
    }

    fun keepsPreviewReadAndTimeoutFailuresRetryable() {
        // A platform decoder may wrap a failed range read in a generic exception.
        assertEquals(false, isPreviewFormatFailure("打开解码器", RuntimeException(), "mpg", true))
        assertEquals(false, isPreviewFormatFailure("抽帧", UnsupportedPreviewFormat("no track"), "rm", true))
        for (cause in listOf(
            PieceUnavailable("waiting"), PreviewSlotYieldException(listOf(2), "yield"),
            FileNotFoundException(), SecurityException(), SocketTimeoutException(), CancellationException(),
        )) {
            assertEquals(false, isPreviewFormatFailure("打开解码器", cause, "asf", false))
        }
    }
}
