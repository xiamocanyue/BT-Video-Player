package com.btplayer.app.engine.player

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.FIRST_PLATFORM_SRT_ID
import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleRenderStyle
import java.io.File
import java.io.IOException
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/** The video and the SRT timer must use the same rate, including a return to normal speed. */
internal class PlatformPlaybackSpeed {
    var target = 1f

    fun sync(actual: Float, apply: (Float) -> Unit) {
        if (actual != target) apply(target)
    }

    fun subtitleWaitMs(remainingMediaMs: Long): Long =
        (remainingMediaMs / target).roundToLong().coerceAtLeast(10)

    fun nextSubtitleCheckMs(remainingMediaMs: Long): Long {
        val waitMs = subtitleWaitMs(remainingMediaMs)
        // The audio clock can jump by several hundred ms just after a rate change.
        // Recheck long waits once near the boundary, without continuously polling in gaps.
        return if (waitMs > 1_000L) waitMs - 500L else waitMs
    }
}

internal sealed interface MediaInput {
    class Local(val uri: Uri) : MediaInput
    class LocalFile(val file: File) : MediaInput
    class Http(val url: String, val headers: Map<String, String> = emptyMap()) : MediaInput
}

internal data class BackendSnapshot(
    val positionMs: Long,
    val durationMs: Long?,
    val loaded: Boolean,
    val buffering: Boolean,
    val ended: Boolean,
    val failed: Boolean,
    val title: String? = null,
    val streamPosition: Long? = null,
    val seekCompleted: Boolean = false,
    val reopening: Boolean = false,
    val nativeError: Int? = null,
    val selectedAudioTrackId: Int? = null,
    val selectedAudioTrackOrdinal: Int = 0,
    val audioTrackConfirmed: Boolean = false,
    val demuxerCacheDurationMs: Long? = null,
)

internal interface PlaybackBackend {
    suspend fun poll(): BackendSnapshot
    suspend fun pause(paused: Boolean)
    suspend fun seek(positionMs: Long)
    suspend fun options(speed: Float, aspect: AspectMode, subtitleDelayMs: Long, subtitleScale: Float)
    suspend fun subtitle(file: File, replaceId: Long? = null, select: Boolean = true)
    suspend fun externalSubtitles(): Map<Long, File>
    suspend fun subtitleTracks(): List<SubtitleTrackInfo>
    suspend fun selectSubtitle(id: Long?)
    suspend fun close()
}

// Compose reports the space occupied by controls as a percentage of the entire
// surface. With sub-use-margins=no, mpv expects positions within the picture.
internal data class MpvSubtitleArea(val height: Int, val top: Int, val bottom: Int) {
    private val picture = height.toLong() - top - bottom

    private fun overlap(percent: Int, margin: Int): Int {
        if (height <= 0 || top < 0 || bottom < 0 || picture <= 0) return percent
        val covered = (percent.toLong() * height - 100L * margin).coerceAtLeast(0L)
        return ((covered + picture - 1) / picture).coerceAtMost(percent.toLong()).toInt()
    }

    fun primary(style: SubtitleRenderStyle): Int = minOf(
        style.preferredPositionPercent, 100 - overlap(100 - style.positionPercent, bottom),
    )

    fun secondary(position: Int): Int =
        SECONDARY_POSITION + overlap(position - SECONDARY_POSITION, top)
}

// Keep native ASS styling and font selection intact. These are defaults for plain text subtitles.
internal fun SubtitleRenderStyle.mpvStyleOptions(area: MpvSubtitleArea? = null) = mapOf(
    "sub-color" to "#" + color.argb.toString(16).takeLast(6),
    // Let mpv track the displayed video rectangle through rotation, including the second track.
    // Scaling against the entire window also enlarges the text margins in portrait.
    "sub-use-margins" to "no",
    "sub-scale-with-window" to "no",
    "sub-pos" to (area?.primary(this) ?: positionPercent).toString(),
    "sub-border-style" to if (darkBackground) "background-box" else "outline-and-shadow",
    "sub-back-color" to "#B8000000",
    "sub-shadow-offset" to if (darkBackground) "5" else "0",
)

internal class MpvBackend private constructor(
    private val bridge: NativeMpvBridge,
    private val handle: Long,
    private val descriptor: ParcelFileDescriptor?,
    private val isHttp: Boolean,
    private var position: Long,
    private val subtitleWindow: Int?,
    private val videoOutput: VideoOutputTrace,
) : PlaybackBackend {
    private var loaded = false
    private var seekingBeforeLoad = position
    private var paused = true
    private var redrawAfterResize = false
    private var subtitleArea: MpvSubtitleArea? = null
    private val visibility = MpvSubtitleVisibility()
    val subtitlesHidden get() = visibility.hidden
    var activeSubtitleFiles: Map<Long, File> = emptyMap()
        private set
    private var measuredAspect: AspectMode? = null
    private var secondaryPosition = SECONDARY_POSITION
    private var failed = false
    private var nativeError: Int? = null
    private var ended = false
    private var seekInProgress = false
    private var replacement: Replacement? = null
    private val seekSubtitle = SeekSubtitlePath()
    private val optionState = MpvOptionState()
    private var requestedOptions = MpvOptions()
    private var subtitleAppearance = SubtitleAppearance().renderStyle()

    private class Replacement(val audio: String?, val subtitle: String?, val external: String?, val files: List<File>) {
        var started = false
    }

    override suspend fun poll(): BackendSnapshot = withContext(Dispatchers.IO) {
        // A paused surface can retain the old subtitle layer after rotation. Request one
        // redraw on the next poll, once the new size has settled, without seeking the stream.
        if (redrawAfterResize) {
            redrawAfterResize = false
            if (paused && loaded) bridge.command(handle, arrayOf("show-text", " ", "1"))
        }
        var seekCompleted = false
        for (index in 0 until 32) {
            val event = bridge.event(handle)
            val replacing = replacement
            when (event) {
                0 -> break
                6 -> replacing?.started = true
                in Int.MIN_VALUE..-1, 1 -> {
                    if (event < 0 && replacing?.started == false) continue
                    loaded = false
                    seekInProgress = false
                    failed = !ended
                    if (event < 0) nativeError = event
                    if (failed) DiagnosticLog.w("BtMpv", "Playback failed event=$event")
                }
                7 -> {
                    if (replacing?.started == false) continue
                    loaded = false
                    seekInProgress = false
                    if (replacing != null) failed = true else ended = true
                }
                8 -> {
                    if (replacing?.started == false) continue
                    loaded = true
                    measuredAspect = null
                    DiagnosticLog.i("BtMpv", "File loaded")
                    // A long cue can fill the time buffer before other simultaneous cues arrive.
                    // Keep the existing byte cap and only extend read-ahead for embedded subtitles.
                    if (subtitleWindow != null && bridge.get(handle, "current-demuxer") == "mkv" &&
                        subtitleTrackPrefix { bridge.get(handle, it + "external") != "yes" } != null
                    ) {
                        bridge.set(handle, "demuxer-readahead-secs", subtitleWindow.toString())
                    }
                    optionState.apply(requestedOptions, secondary != null, reload = true, set = ::setting)
                    applySubtitleAppearance()
                    if (replacing != null) restoreTracks(replacing)
                    if (seekingBeforeLoad > 0) {
                        seekLoaded(seekingBeforeLoad)
                    }
                    seekingBeforeLoad = 0L
                    setting("pause", if (paused) "yes" else "no")
                }
                17 -> measuredAspect = null // MPV_EVENT_VIDEO_RECONFIG
                20 -> seekInProgress = true
                21 -> {
                    if (replacing != null && !loaded) continue
                    seekCompleted = seekInProgress || replacing != null
                    seekInProgress = false
                    replacement = null
                }
            }
        }
        if (loaded && !failed && !ended && !videoOutput.frameObserved) {
            videoOutput.pollMpv(SystemClock.elapsedRealtime()) { bridge.get(handle, it) }?.let {
                DiagnosticLog.i("BtMpv", "First video frame observed $it")
            }
        }
        if (loaded) optionState.takeLog(SystemClock.elapsedRealtime())?.let { options ->
            val actual = bridge.get(handle, "speed")
            DiagnosticLog.i("BtMpv", "Playback options speed=${options.speed} actualSpeed=$actual aspect=${options.aspect}")
        }
        if (replacement == null && !seekInProgress) position = readTime("time-pos") ?: position
        if (loaded && measuredAspect != requestedOptions.aspect) refreshSubtitleArea()
        val (audioId, audioOrdinal, audioConfirmed) = if (loaded) readSelectedAudioTrack() else Triple(null, 0, false)
        BackendSnapshot(
            position, readTime("duration"), loaded,
            seekInProgress || bridge.get(handle, "paused-for-cache") == "yes", ended, failed,
            bridge.get(handle, "media-title")?.takeUnless { it.contains("://") || it.startsWith('/') },
            streamPosition = if (seekInProgress || seekCompleted) null else bridge.get(handle, "stream-pos")?.toLongOrNull(),
            seekCompleted = seekCompleted,
            reopening = replacement != null,
            nativeError = nativeError,
            selectedAudioTrackId = audioId,
            selectedAudioTrackOrdinal = audioOrdinal,
            audioTrackConfirmed = audioConfirmed,
            demuxerCacheDurationMs = if (loaded) readTime("demuxer-cache-duration") else null,
        )
    }

    private fun readSelectedAudioTrack(): Triple<Int?, Int, Boolean> {
        val count = bridge.get(handle, "track-list/count")?.toIntOrNull()?.coerceIn(0, 256) ?: 0
        var audioOrdinal = 0
        for (index in 0 until count) {
            val prefix = "track-list/$index/"
            if (bridge.get(handle, prefix + "type") != "audio") continue
            if (bridge.get(handle, prefix + "selected") == "yes") {
                val demuxerId = bridge.get(handle, prefix + "demuxer-id")?.toIntOrNull()
                return Triple(demuxerId, audioOrdinal, true)
            }
            audioOrdinal++
        }
        return Triple(null, 0, false)
    }

    override suspend fun pause(paused: Boolean) = withContext(Dispatchers.IO) {
        this@MpvBackend.paused = paused
        if (loaded) setting("pause", if (paused) "yes" else "no")
    }

    override suspend fun seek(positionMs: Long) = withContext(Dispatchers.IO) {
        when {
            ended || failed -> throw IOException("libmpv stream is not active for seek")
            loaded -> seekLoaded(positionMs)
            else -> seekingBeforeLoad = positionMs
        }
        position = positionMs
        ended = false
    }

    suspend fun reopenForSeek(
        url: String, positionMs: Long, externalSubtitles: List<File>, retry: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        if (!isHttp || !url.startsWith("http://127.0.0.1:") || (replacement != null && !retry)) {
            throw IOException("libmpv stream cannot be reopened")
        }
        // A replacement may assign different IDs. Reopen as off and let HiddenSubtitles
        // resolve the original pair by file or embedded metadata on the next tap.
        clearHiddenSelection()
        val subtitle = trackChoice("sid")
        val selectedExternal = seekSubtitle.forReopen(subtitle, ::externalSubtitlePath)
        val options = "start=${positionMs / 1000.0}"
        val tracks = Replacement(replacement?.audio ?: trackChoice("aid"), replacement?.subtitle ?: subtitle,
            replacement?.external ?: selectedExternal, externalSubtitles)
        command("loadfile", url, "replace", "-1", options)
        seekSubtitle.clear()
        replacement = tracks
        position = positionMs
        seekingBeforeLoad = 0L
        seekInProgress = false
        loaded = false
        ended = false
        failed = false
        nativeError = null
    }

    private fun trackChoice(property: String): String? = bridge.get(handle, property)
        ?.takeIf { it == "no" || it.toLongOrNull()?.let { id -> id >= 0 } == true }

    private fun externalSubtitlePath(id: Long): String? =
        subtitleTrackPrefix { bridge.get(handle, it + "id")?.toLongOrNull() == id }
            ?.let { bridge.get(handle, it + "external-filename") }

    private fun subtitleTrackPrefix(matches: (String) -> Boolean): String? {
        val count = bridge.get(handle, "track-list/count")?.toIntOrNull()?.coerceIn(0, 256) ?: 0
        return (0 until count).asSequence().map { "track-list/$it/" }
            .firstOrNull { bridge.get(handle, it + "type") == "sub" && matches(it) }
    }

    private fun restoreTracks(replacing: Replacement) {
        val subtitle = restoreStreamSubtitles(
            replacing.files, replacing.subtitle, replacing.external,
            add = { command("sub-add", it.absolutePath, "auto") },
            findId = { path ->
                subtitleTrackPrefix { bridge.get(handle, it + "external-filename") == path }
                    ?.let { bridge.get(handle, it + "id") }
            },
        )
        replacing.audio?.let { setting("aid", it) }
        subtitle?.let { setting("sid", it) }
    }

    override suspend fun options(speed: Float, aspect: AspectMode, subtitleDelayMs: Long, subtitleScale: Float) =
        withContext(Dispatchers.IO) {
            requestedOptions = MpvOptions(speed, aspect, subtitleDelayMs, subtitleScale)
            if (loaded) optionState.apply(requestedOptions, secondary != null, reload = false, set = ::setting)
        }

    suspend fun setSubtitleAppearance(value: SubtitleRenderStyle) = withContext(Dispatchers.IO) {
        val previous = subtitleAppearance
        subtitleAppearance = value
        if (loaded) applySubtitleAppearance(previous)
    }

    private fun refreshSubtitleArea() {
        measuredAspect = requestedOptions.aspect
        fun dimension(key: String) = bridge.get(handle, "osd-dimensions/$key")?.toIntOrNull() ?: -1
        val next = MpvSubtitleArea(dimension("h"), dimension("mt"), dimension("mb"))
        val previous = subtitleArea
        if (next == previous) return
        subtitleArea = next
        applySubtitleAppearance(subtitleAppearance, previous)
        val position = next.secondary(secondaryPosition)
        if (secondary != null && position != (previous?.secondary(secondaryPosition) ?: secondaryPosition)) {
            bridge.set(handle, "secondary-sub-pos", position.toString())
        }
    }

    private fun applySubtitleAppearance(
        previous: SubtitleRenderStyle? = null,
        previousArea: MpvSubtitleArea? = subtitleArea,
    ) {
        val applied = previous?.mpvStyleOptions(previousArea)
        for ((option, value) in subtitleAppearance.mpvStyleOptions(subtitleArea)) {
            if (applied?.get(option) == value) continue
            // An unsupported visual option must not interrupt decoding or the other style options.
            if (bridge.set(handle, option, value) < 0) DiagnosticLog.w("BtMpv", "Unsupported subtitle style $option")
        }
    }

    private fun seekLoaded(positionMs: Long) {
        if (isHttp) seekSubtitle.capture(trackChoice("sid"), ::externalSubtitlePath)
        // V7-36: keyframe seeks over HTTP land 0.2-3.3 s before the target. EXACT_HTTP_SEEK=false restores them.
        val flags = if (isHttp && !EXACT_HTTP_SEEK) "absolute+keyframes" else "absolute+exact"
        command("seek", (positionMs / 1000.0).toString(), flags)
        seekInProgress = true
    }

    override suspend fun externalSubtitles(): Map<Long, File> = withContext(Dispatchers.IO) {
        val count = bridge.get(handle, "track-list/count")?.toIntOrNull()?.coerceIn(0, 256) ?: 0
        buildMap {
            for (index in 0 until count) {
                val prefix = "track-list/$index/"
                if (bridge.get(handle, prefix + "type") != "sub") continue
                val id = bridge.get(handle, prefix + "id")?.toLongOrNull() ?: continue
                val path = bridge.get(handle, prefix + "external-filename") ?: continue
                put(id, File(path))
            }
        }
    }

    override suspend fun subtitle(file: File, replaceId: Long?, select: Boolean) = withContext(Dispatchers.IO) {
        secondary = visibility.installSubtitleTrack(
            replaceId, secondary, select,
            currentSid = { bridge.get(handle, "sid") ?: "no" },
            add = { command("sub-add", file.absolutePath, if (select) "select" else "auto") },
            remove = { command("sub-remove", it.toString()) },
            addedId = { externalSubtitles().entries.firstOrNull { it.value == file }?.key },
            set = ::setting,
        )
    }

    override suspend fun subtitleTracks(): List<SubtitleTrackInfo> = withContext(Dispatchers.IO) {
        val count = bridge.get(handle, "track-list/count")?.toIntOrNull()?.coerceIn(0, 256) ?: 0
        val second = bridge.get(handle, "secondary-sid")?.toLongOrNull()
        val files = mutableMapOf<Long, File>()
        val tracks = (0 until count).mapNotNull { index ->
            val prefix = "track-list/$index/"
            if (bridge.get(handle, prefix + "type") != "sub") return@mapNotNull null
            val id = bridge.get(handle, prefix + "id")?.toLongOrNull() ?: return@mapNotNull null
            val external = bridge.get(handle, prefix + "external") == "yes"
            val selected = id != second && bridge.get(handle, prefix + "selected") == "yes"
            // Capture just the active pair during the normal poll, not another scan on every tap.
            if (external && (selected || id == second)) {
                bridge.get(handle, prefix + "external-filename")?.let { files[id] = File(it) }
            }
            SubtitleTrackInfo(
                id, bridge.get(handle, prefix + "title"), bridge.get(handle, prefix + "lang"),
                isExternal = external, isSecondary = id == second, isSelected = selected,
            )
        }
        activeSubtitleFiles = files
        tracks
    }

    suspend fun toggleVisibility(pair: SubtitleSelection): Boolean = withContext(Dispatchers.IO) {
        // The UI snapshot may predate a track change. Never reveal a different pair.
        if (trackChoice("sid")?.toLongOrNull() != pair.primary ||
            trackChoice("secondary-sid")?.toLongOrNull() != pair.secondary
        ) return@withContext false
        visibility.change(!visibility.hidden, pair.secondary != null, ::setting)
        true
    }

    // Explicit selection and stream replacement discard hidden tracks. Imports commit separately.
    private fun clearHiddenSelection() {
        if (!visibility.hidden) return
        if (secondary != null) setting("secondary-sid", "no")
        setting("sid", "no")
        visibility.change(false, secondary != null, ::setting)
        secondary = null
    }

    var secondary: SecondarySubtitle? = null
        private set

    suspend fun positionSecondary(percent: Int) = withContext(Dispatchers.IO) {
        val next = subtitleArea?.secondary(percent) ?: percent
        if (secondary != null && next != (subtitleArea?.secondary(secondaryPosition) ?: secondaryPosition)) {
            setting("secondary-sub-pos", next.toString())
        }
        secondaryPosition = percent
    }

    suspend fun selectSecondary(id: Long?, position: Int) = withContext(Dispatchers.IO) {
        val choice = id?.let {
            val track = subtitleTracks().secondaryChoices().firstOrNull { it.trackId == id }
                ?: throw IOException("Subtitle track changed")
            val file = if (track.isExternal) {
                externalSubtitles()[id] ?: throw IOException("Missing external subtitle")
            } else null
            SecondarySubtitle(id, file)
        }
        if (id != null) {
            secondaryPosition = position
            setting("secondary-sub-pos", (subtitleArea?.secondary(position) ?: position).toString())
            // A delay can already be active before the user picks a second track.
            applySubtitleDelay(requestedOptions.delayMs, includeSecondary = true, ::setting)
        }
        setting("secondary-sid", id?.toString() ?: "no")
        secondary = choice
    }

    override suspend fun selectSubtitle(id: Long?) = withContext(Dispatchers.IO) {
        clearHiddenSelection()
        val second = secondary?.takeIf { id == null || id == it.id }
        if (second != null) setting("secondary-sid", "no")
        try {
            setting("sid", id?.toString() ?: "no")
            if (second != null) secondary = null
        } catch (failure: IOException) {
            if (second != null) runCatching { setting("secondary-sid", second.id.toString()) }
            throw failure
        }
    }

    suspend fun resizeSurface(width: Int, height: Int) = withContext(Dispatchers.IO) {
        bridge.set(handle, "android-surface-size", "${width}x$height")
        measuredAspect = null
        redrawAfterResize = paused && loaded
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        DiagnosticLog.i("BtMpv", "Closing backend; provider descriptor owned=${descriptor != null} frameObserved=${videoOutput.frameObserved}")
        try { bridge.close(handle) } finally { descriptor?.close() }
    }

    private fun readTime(key: String): Long? = bridge.get(handle, key)?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).roundToLong() }

    private fun setting(key: String, value: String) {
        if (bridge.set(handle, key, value) < 0) throw IOException("libmpv could not apply $key")
    }

    private fun command(vararg args: String) {
        if (bridge.command(handle, arrayOf(*args)) < 0) throw IOException("libmpv command failed")
    }

    companion object {
        // V7-36 [pending device verification]: single switch to revert HTTP seeks to keyframe-only landing.
        private const val EXACT_HTTP_SEEK = true

        suspend fun open(
            context: Context,
            bridge: NativeMpvBridge,
            input: MediaInput,
            surface: Surface,
            hardware: Boolean,
            position: Long,
            videoOutput: VideoOutputTrace,
        ): MpvBackend = withContext(Dispatchers.IO) {
            var descriptor: ParcelFileDescriptor? = null
            DiagnosticLog.i("BtMpv", "Opening backend hwCopy=$hardware local=${input !is MediaInput.Http}")
            val handle = bridge.create(context.applicationContext, surface, hardware)
            try {
                DiagnosticLog.i("BtMpv", "wid attached ${videoOutput.stamp(SystemClock.elapsedRealtime())}")
                val path = when (input) {
                    is MediaInput.Local -> {
                        descriptor = context.contentResolver.openFileDescriptor(input.uri, "r")
                            ?: throw IOException("Local media permission is unavailable")
                        // mpv opens a separate descriptor through procfs. The PFD remains ours until destroy.
                        "/proc/self/fd/${descriptor.fd}"
                    }
                    is MediaInput.LocalFile -> input.file.absolutePath
                    is MediaInput.Http -> input.url
                }
                val localBytes = when (input) {
                    is MediaInput.Local -> descriptor?.statSize
                    is MediaInput.LocalFile -> input.file.length()
                    is MediaInput.Http -> null
                }
                val window = indexedSubtitleWindowSeconds(localBytes)
                // The Matroska demuxer reads this at open. Only indexed, overlapping cues
                // qualify for the longer preroll. Unsupported options must not block playback.
                if (window != null) bridge.set(handle, "demuxer-mkv-subtitle-preroll-secs-index", window.toString())
                val backend = MpvBackend(bridge, handle, descriptor, input is MediaInput.Http, position, window, videoOutput)
                if (input is MediaInput.Http && path.startsWith("http://127.0.0.1:") &&
                    Uri.parse(path).path?.startsWith("/bt/") == true
                ) {
                    // A committed EOF can trigger the outer read retry even when 410 itself is not retryable.
                    backend.setting("stream-lavf-o",
                        "reconnect=1,reconnect_streamed=1,reconnect_on_http_error=503,reconnect_delay_max=2,reconnect_max_retries=1")
                }
                if (input is MediaInput.Http && input.headers.isNotEmpty()) {
                    val fields = input.headers.entries.joinToString(",") { (key, value) ->
                        "$key: ${value.replace("\\", "\\\\").replace(",", "\\,")}"
                    }
                    backend.setting("http-header-fields", fields)
                }
                // A completed BT video may still have partially downloaded neighbours.
                // Use the same verified sidecars as streaming instead of mpv's directory scan.
                if (input is MediaInput.LocalFile) backend.setting("sub-auto", "no")
                backend.command("loadfile", path, "replace")
                backend
            } catch (failure: Throwable) {
                DiagnosticLog.w("BtMpv", "Backend open failed · ${DiagnosticLog.errorSummary(failure)}")
                try { bridge.close(handle) } finally { descriptor?.close() }
                throw failure
            }
        }
    }
}

// After a failed seek mpv may retain sid but discard the track list before we reopen.
// A numeric ID is only meaningful inside the current loadfile, especially after sub-remove.
internal class SeekSubtitlePath {
    private var track: Long? = null
    private var path: String? = null

    fun capture(sid: String?, lookup: (Long) -> String?) {
        val id = sid?.toLongOrNull()
        if (id == track && path != null) return
        track = id
        path = id?.let(lookup)
    }

    fun forReopen(sid: String?, lookup: (Long) -> String?): String? {
        val id = sid?.toLongOrNull() ?: return null
        return lookup(id) ?: path.takeIf { id == track }
    }

    fun clear() {
        track = null
        path = null
    }
}

internal fun restoreStreamSubtitles(
    files: List<File>,
    previousId: String?,
    selectedPath: String?,
    add: (File) -> Unit,
    findId: (String) -> String?,
): String? {
    for (file in files) {
        try {
            add(file)
        } catch (_: IOException) {
            // A missing sidecar must not abort the video or prevent loading the remaining tracks.
            DiagnosticLog.w("BtMpv", "Cannot restore external subtitle")
        }
    }
    // A surviving track can inherit the missing file's ID after loadfile.
    return if (selectedPath == null) previousId else findId(selectedPath) ?: "no"
}

internal class PlatformPlaybackBackend private constructor(
    private val context: Context,
    input: MediaInput,
    surface: Surface,
    attributes: AudioAttributes,
    resumeAtMs: Long,
    onVideoAspect: (Float) -> Unit,
    private val videoOutput: VideoOutputTrace,
    private val onSubtitle: (String?) -> Unit,
) : PlaybackBackend {
    private val player = MediaPlayer()
    private var prepared = false
    private var buffering = false
    private var error = false
    private var ended = false
    private var paused = true
    private var seekPending = resumeAtMs
    private var seekCompleted = false
    private var position = resumeAtMs
    private val playbackSpeed = PlatformPlaybackSpeed()
    private var srtDelayMs = 0L
    private val external = PlatformSrtTracks()
    private val subtitleTick = Runnable { refreshSrt() }
    private var embeddedEnabled = true
    private var released = false
    private var trackCache: List<SubtitleTrackInfo>? = null

    companion object {
        // Construct on this Looper so framework callbacks also run here, serialized with release.
        private val handler by lazy { Handler(HandlerThread("BtMediaPlayer").apply { start() }.looper) }
        private val worker by lazy { handler.asCoroutineDispatcher() }

        suspend fun open(
            context: Context, input: MediaInput, surface: Surface, attributes: AudioAttributes,
            resumeAtMs: Long, videoOutput: VideoOutputTrace,
            onVideoAspect: (Float) -> Unit, onSubtitle: (String?) -> Unit,
        ) = withContext(worker) {
            PlatformPlaybackBackend(context, input, surface, attributes, resumeAtMs, onVideoAspect, videoOutput, onSubtitle)
        }
    }

    init {
        try {
            DiagnosticLog.i("BtPlatformPlayer", "Preparing MediaPlayer local=${input !is MediaInput.Http}")
            player.setAudioAttributes(attributes)
            player.setSurface(surface)
            DiagnosticLog.i("BtPlatformPlayer", "Surface bound ${videoOutput.stamp(SystemClock.elapsedRealtime())}")
            // MediaPlayer scales to the entire Surface. Let the host fit that Surface
            // to the display dimensions reported by the decoder, including rotation.
            fun reportSize(width: Int, height: Int) {
                if (!released && width > 0 && height > 0) onVideoAspect(width.toFloat() / height)
            }
            player.setOnVideoSizeChangedListener { _, width, height -> reportSize(width, height) }
            player.setOnPreparedListener {
                if (released) return@setOnPreparedListener
                reportSize(it.videoWidth, it.videoHeight)
                DiagnosticLog.i("BtPlatformPlayer", "Prepared")
                prepared = true
                if (seekPending > 0) player.seekTo(seekPending, MediaPlayer.SEEK_CLOSEST)
                else playIfWanted()
            }
            player.setOnSeekCompleteListener {
                if (released) return@setOnSeekCompleteListener
                seekCompleted = true
                playIfWanted()
                refreshSrt()
            }
            player.setOnCompletionListener { ended = true; refreshSrt() }
            player.setOnErrorListener { _, what, extra ->
                DiagnosticLog.w("BtPlatformPlayer", "MediaPlayer error what=$what extra=$extra")
                error = true
                refreshSrt()
                true
            }
            player.setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        if (!released) videoOutput.firstFrame(SystemClock.elapsedRealtime())?.let {
                            DiagnosticLog.i("BtPlatformPlayer", "First video frame submitted $it")
                        }
                        true
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> { buffering = true; true }
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> { buffering = false; refreshSrt(); true }
                    MediaPlayer.MEDIA_INFO_METADATA_UPDATE -> { trackCache = null; true }
                    else -> false
                }
            }
            player.setOnTimedTextListener { _, text -> if (!released && embeddedEnabled) onSubtitle(text?.text) }
            when (input) {
                is MediaInput.Local -> player.setDataSource(context, input.uri)
                is MediaInput.LocalFile -> player.setDataSource(input.file.absolutePath)
                is MediaInput.Http -> player.setDataSource(context, android.net.Uri.parse(input.url), input.headers)
            }
            player.prepareAsync()
        } catch (failure: Throwable) {
            DiagnosticLog.w("BtPlatformPlayer", "Setup failed · ${DiagnosticLog.errorSummary(failure)}")
            player.release()
            throw failure
        }
    }

    override suspend fun poll(): BackendSnapshot = withContext(worker) { snapshot() }

    private fun snapshot(): BackendSnapshot {
        if (prepared && !error) position = player.currentPosition.toLong().coerceAtLeast(0)
        val duration = if (prepared && !error) player.duration.toLong().takeIf { it >= 0 } else null
        val completed = seekCompleted
        seekCompleted = false
        return BackendSnapshot(position, duration, prepared, buffering, ended, error, seekCompleted = completed)
    }

    override suspend fun pause(paused: Boolean) = withContext(worker) {
        this@PlatformPlaybackBackend.paused = paused
        if (!prepared || error) return@withContext
        if (paused && player.isPlaying) player.pause()
        else playIfWanted()
        refreshSrt()
    }

    private fun playIfWanted() {
        if (paused || error || ended) return
        // A pause can retain a non-default rate. Resume directly at the requested speed.
        syncPlaybackSpeed()
        player.start()
    }

    private fun syncPlaybackSpeed() {
        val params = player.playbackParams
        playbackSpeed.sync(params.speed) { player.playbackParams = params.setSpeed(it) }
    }

    override suspend fun seek(positionMs: Long) = withContext(worker) {
        seekCompleted = false
        seekPending = positionMs
        position = positionMs
        ended = false
        if (prepared && !error) player.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST)
    }

    override suspend fun options(speed: Float, aspect: AspectMode, subtitleDelayMs: Long, subtitleScale: Float) = withContext(worker) {
        val speedChanged = playbackSpeed.target != speed
        playbackSpeed.target = speed
        srtDelayMs = subtitleDelayMs
        val mode = when (aspect) {
            AspectMode.FILL -> MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            AspectMode.STRETCH, AspectMode.FIT, AspectMode.RATIO_16_9, AspectMode.RATIO_4_3 ->
                MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
        player.setVideoScalingMode(mode)
        // Setting non-zero playback parameters can start a paused player.
        if (speedChanged && prepared && !paused && !error && !ended) syncPlaybackSpeed()
        refreshSrt()
    }

    override suspend fun externalSubtitles(): Map<Long, File> = withContext(worker) {
        external.files()
    }

    override suspend fun subtitle(file: File, replaceId: Long?, select: Boolean) = withContext(worker) {
        if (!prepared) throw IOException("Playback is still preparing")
        if (!file.extension.equals("srt", true)) throw IOException("Platform fallback accepts external SRT subtitles")
        external.install(file, replaceId, select, ::disableEmbedded)
        trackCache = null
        refreshSrt()
    }

    override suspend fun subtitleTracks(): List<SubtitleTrackInfo> = withContext(worker) {
        if (!prepared || error) return@withContext emptyList()
        trackCache ?: (embeddedTracks() + external.tracks()).also { trackCache = it }
    }

    private fun embeddedTracks() =
        player.trackInfo.mapIndexedNotNull { index, track ->
            if (track.trackType != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE &&
                track.trackType != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
            ) return@mapIndexedNotNull null
            SubtitleTrackInfo(index.toLong(), language = track.language,
                isSelected = player.getSelectedTrack(track.trackType) == index)
        }

    private fun disableEmbedded() {
        for (track in embeddedTracks().filter { it.isSelected }) player.deselectTrack(track.trackId.toInt())
        embeddedEnabled = false
    }

    override suspend fun selectSubtitle(id: Long?) = withContext(worker) {
        if (!prepared) return@withContext
        if (id != null && id >= FIRST_PLATFORM_SRT_ID) {
            external.select(id, ::disableEmbedded)
            refreshSrt()
        } else {
            if (id == null) {
                disableEmbedded()
            } else {
                if (embeddedTracks().any { it.trackId == id && it.isSelected }) return@withContext
                player.selectTrack(Math.toIntExact(id))
                embeddedEnabled = true
            }
            external.clearSelection()
            handler.removeCallbacks(subtitleTick)
            onSubtitle(null)
        }
        trackCache = null
    }

    private fun refreshSrt() {
        val timeline = external.timeline ?: return
        handler.removeCallbacks(subtitleTick)
        if (released) return
        if (error || ended) {
            onSubtitle(null)
            return
        }
        val now = player.currentPosition.toLong().coerceAtLeast(0)
        val frame = timeline.frameAt(now, srtDelayMs)
        onSubtitle(frame.text)
        // Re-read the media clock at each boundary. Never seek the video to force a cue.
        val next = frame.nextChangeMs ?: return
        if (!paused && !buffering) {
            handler.postDelayed(subtitleTick, playbackSpeed.nextSubtitleCheckMs(next - now))
        }
    }

    // Keep the final clock read and release in the same handler turn, even if the main thread is busy.
    suspend fun closeWithProgress(): BackendSnapshot? = withContext(worker) {
        finalPlatformSnapshot(::snapshot, ::release)
    }

    override suspend fun close() = withContext(worker) { release() }

    private fun release() {
        released = true
        handler.removeCallbacks(subtitleTick)
        DiagnosticLog.i("BtPlatformPlayer", "Releasing MediaPlayer frameObserved=${videoOutput.frameObserved}")
        player.release()
    }
}

internal inline fun finalPlatformSnapshot(read: () -> BackendSnapshot, release: () -> Unit): BackendSnapshot? =
    try {
        read().takeIf { it.loaded && !it.failed }
    } catch (_: IllegalStateException) {
        // The decoder may already have lost its output. Retain the last known good position.
        null
    } finally {
        release()
    }
