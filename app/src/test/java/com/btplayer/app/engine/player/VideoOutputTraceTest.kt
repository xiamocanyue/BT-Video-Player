package com.btplayer.app.engine.player

class VideoOutputTraceTest {
    fun mpvWaitsForFrameMetadataAndStopsPollingAfterTheFirstFrame() {
        for (flag in listOf("no", "yes")) {
            val trace = VideoOutputTrace(7, 100L)
            check(trace.pollMpv(100L) { key ->
                check(key == "video-frame-info/interlaced")
                null
            } == null)
            check(trace.pollMpv(200L) { error("too early") } == null)
            check(trace.pollMpv(350L) { "unavailable" } == null)
            check(!trace.frameObserved)
            check(trace.pollMpv(600L) { flag } == "generation=7 elapsedMs=500")
            check(trace.frameObserved)
            check(trace.pollMpv(60_000L) { error("already observed") } == null)
        }
    }

    fun lateVideoCanStillReportAfterBufferingWithoutRepeatedRapidProbes() {
        val trace = VideoOutputTrace(3, 0L)
        check(trace.pollMpv(6_000L) { null } == null)
        check(trace.pollMpv(7_999L) { error("throttle") } == null)
        check(trace.pollMpv(45_000L) { "no" } == "generation=3 elapsedMs=45000")
    }

    fun platformCallbacksAreScopedToEachBackendAndSurface() {
        val first = VideoOutputTrace(1, 50L)
        val next = VideoOutputTrace(2, 300L)
        check(first.firstFrame(600L) == "generation=1 elapsedMs=550")
        check(first.firstFrame(650L) == null)
        check(!next.frameObserved)
        check(next.firstFrame(700L) == "generation=2 elapsedMs=400")
        val retry = VideoOutputTrace(2, 800L)
        check(retry.firstFrame(900L) == "generation=2 elapsedMs=100")
    }
}
