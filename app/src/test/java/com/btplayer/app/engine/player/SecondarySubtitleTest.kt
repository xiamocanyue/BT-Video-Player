package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.engine.assertEquals
import java.io.File
import java.io.IOException

class SecondarySubtitleTest {
    private val primary = SubtitleTrackInfo(1, isSelected = true)
    private val second = SubtitleTrackInfo(2, isSecondary = true)
    private val imported = SubtitleTrackInfo(3, isExternal = true)

    fun sharedDelayFollowsBothTracksAndResetsToZero() {
        val settings = mutableMapOf<String, String>()
        fun apply(ms: Long, dual: Boolean) = applySubtitleDelay(ms, dual) { key, value -> settings[key] = value }
        apply(-125, false)
        assertEquals(mapOf("sub-delay" to "-0.125"), settings)
        apply(-125, true)
        assertEquals("-0.125", settings["secondary-sub-delay"])
        apply(1500, true)
        assertEquals(mapOf("sub-delay" to "1.5", "secondary-sub-delay" to "1.5"), settings)
        apply(0, true)
        assertEquals(mapOf("sub-delay" to "0.0", "secondary-sub-delay" to "0.0"), settings)
    }

    fun indexedCueRecoveryBoundsLocalReadsAndSkipsStreams() {
        check(indexedSubtitleWindowSeconds(null) == null)
        check(indexedSubtitleWindowSeconds(-1) == null)
        check(indexedSubtitleWindowSeconds(0) == null)
        val budget = 32L * 1024 * 1024
        assertEquals(300, indexedSubtitleWindowSeconds(budget))
        assertEquals(60, indexedSubtitleWindowSeconds(budget + 1))
        assertEquals(60, indexedSubtitleWindowSeconds(Long.MAX_VALUE))
    }

    fun secondaryPositionClearsTheToolbarAndResetsWhenHidden() {
        assertEquals(15, secondarySubtitlePosition(1184, 0))
        assertEquals(15, secondarySubtitlePosition(0, 188))
        assertEquals(31, secondarySubtitlePosition(1184, 188))
        assertEquals(42, secondarySubtitlePosition(720, 188))
        assertEquals(45, secondarySubtitlePosition(480, 240))
        assertEquals(15, secondarySubtitlePosition(720, 0))
    }

    fun refreshingAnExternalTrackOnlyClearsTheRemovedSecondary() {
        val active = SecondarySubtitle(2L, File("second.srt"))
        for (id in listOf(1L, 2L, 3L)) {
            val removed = mutableListOf<Long>()
            val next = MpvSubtitleVisibility().installSubtitleTrack(id, active, true,
                currentSid = { "1" }, add = {},
                remove = { removed += it }, addedId = { error("unexpected lookup") },
                set = { _, _ -> error("unexpected rollback") })
            assertEquals(listOf(id), removed)
            assertEquals(if (id == active.id) null else active, next)
        }
    }

    fun failedImportKeepsTheHiddenPairAttached() {
        val active = SecondarySubtitle(2L, File("second.srt"))
        for (target in listOf(null, 1L, 2L)) {
            val visibility = MpvSubtitleVisibility()
            visibility.change(true, true) { _, _ -> }
            val rejected = IOException("invalid subtitle")
            val error = runCatching {
                visibility.installSubtitleTrack(target, active, true,
                    currentSid = { "1" }, add = { throw rejected },
                    remove = { error("removed a track") }, addedId = { error("no new track") },
                    set = { _, _ -> error("changed hidden selection") })
            }.exceptionOrNull()
            check(error === rejected && visibility.hidden)
        }
    }

    fun hiddenImportRestoresBothLayersOnFailureAndOnlyRevealsSelectedFiles() {
        val active = SecondarySubtitle(2L, File("second.srt"))
        for (failure in listOf("secondary-sub-visibility", "remove", null)) {
            val visibility = MpvSubtitleVisibility()
            val properties = mutableMapOf("sid" to "1", "secondary-sid" to "2")
            visibility.change(true, true) { key, value -> properties[key] = value }
            val before = properties.toMap()
            val removed = mutableListOf<Long>()
            var secondary: SecondarySubtitle? = active
            fun install(select: Boolean) {
                secondary = visibility.installSubtitleTrack(if (select) 1L else null, secondary, select,
                    currentSid = { properties.getValue("sid") },
                    add = { if (select) properties["sid"] = "3" },
                    remove = {
                        if (it == 1L && failure == "remove") throw IOException("stale")
                        removed += it
                    },
                    addedId = { 3L },
                    set = { key, value ->
                        if (key == failure) throw IOException("visibility")
                        properties[key] = value
                    })
            }
            install(false) // An automatic companion can arrive while CC is off.
            check(visibility.hidden && secondary == active && properties == before)
            val error = runCatching { install(true) }.exceptionOrNull()
            if (failure != null) {
                check(error is IOException && visibility.hidden && secondary == active)
                assertEquals(before, properties)
                assertEquals(listOf(3L), removed)
            } else {
                check(error == null && !visibility.hidden && secondary == null)
                assertEquals(listOf(1L), removed)
                assertEquals(mapOf("sid" to "3", "secondary-sid" to "no",
                    "sub-visibility" to "yes", "secondary-sub-visibility" to "yes"), properties)
            }
        }
    }

    fun failedReplacementRestoresTheOriginalPrimaryEvenIfCleanupFails() {
        val active = SecondarySubtitle(2L, File("second.srt"))
        for (prior in listOf("1", "no")) for (cleanupFails in listOf(false, true)) {
            var secondary = active.takeIf { prior != "no" }
            var primary = "4"
            val failed = IOException("stale track")
            val removed = mutableListOf<Long>()
            val thrown = runCatching {
                secondary = MpvSubtitleVisibility().installSubtitleTrack(2L, secondary, true,
                    currentSid = { prior }, add = {},
                    remove = { id ->
                        removed += id
                        if (id == 2L) throw failed
                        if (cleanupFails) throw IOException("cleanup")
                    },
                    addedId = { 4L },
                    set = { key, value -> check(key == "sid"); primary = value },
                )
            }.exceptionOrNull()
            check(thrown === failed)
            assertEquals(listOf(2L, 4L), removed)
            assertEquals(prior, primary)
            assertEquals(active.takeIf { prior != "no" }, secondary)
            assertEquals(if (cleanupFails) 1 else 0, failed.suppressed.size)
        }
    }

    fun onlyDistinctTracksCanBeSecondary() {
        check(listOf(primary).secondaryChoices().isEmpty())
        check(listOf(second, imported).secondaryChoices().isEmpty())
        assertEquals(listOf(second, imported), listOf(primary, second, imported).secondaryChoices())
        val embedded = SecondarySubtitle(2, null)
        assertEquals(2L, embedded.resolve(listOf(primary, second), emptyMap()))
        check(embedded.resolve(listOf(primary, imported), emptyMap()) == null)
        check(embedded.resolve(listOf(primary, imported.copy(trackId = 2)), emptyMap()) == null)
        check(embedded.resolve(listOf(primary.copy(trackId = 2), imported), emptyMap()) == null)
    }

    fun streamRetriesKeepTheOriginalSecondaryUntilTracksAreReady() {
        val restore = SecondarySubtitleRestore()
        val english = File("subtitles/en.srt")
        val other = File("subtitles/other.srt")
        restore.capture(SecondarySubtitle(4, english))
        check(restore.takeIfReady(false) == null)
        restore.capture(null)
        restore.capture(SecondarySubtitle(4, other))
        val saved = checkNotNull(restore.takeIfReady(true))
        val tracks = listOf(primary, imported.copy(trackId = 2), imported.copy(trackId = 4))
        assertEquals(2L, saved.resolve(tracks, mapOf(2L to english, 4L to other)))
        check(restore.takeIfReady(true) == null)
    }

    fun resetWaitsForTracksAndDiscardsTheOutgoingSecondary() {
        val restore = SecondarySubtitleRestore()
        val english = SecondarySubtitle(4, File("subtitles/en.srt"))
        restore.capture(english)
        restore.requestReset()
        check(!restore.takeResetIfReady(false))
        restore.capture(english)
        check(restore.takeResetIfReady(true))
        check(restore.takeIfReady(true) == null)
        check(!restore.takeResetIfReady(true))

        restore.capture(english)
        assertEquals(english, restore.takeIfReady(true))
    }

    fun turningSubtitlesOffCancelsADeferredReset() {
        val restore = SecondarySubtitleRestore()
        restore.requestReset()
        restore.clear()
        check(!restore.takeResetIfReady(true))
        check(restore.takeIfReady(true) == null)
    }

    fun disablingSubtitlesCancelsPendingSecondaryRestore() {
        val restore = SecondarySubtitleRestore()
        restore.capture(SecondarySubtitle(2, null))
        restore.clear()
        restore.capture(null)
        check(restore.takeIfReady(true) == null)
        val next = SecondarySubtitle(3, null)
        restore.capture(next)
        assertEquals(next, restore.takeIfReady(true))
    }

    fun externalSecondaryFollowsFileAcrossTrackRenumbering() {
        val file = File("first/sub.srt")
        val other = File("second/sub.srt")
        val saved = SecondarySubtitle(2, file)
        val tracks = listOf(primary, imported.copy(trackId = 2), imported)
        assertEquals(3L, saved.resolve(tracks, mapOf(2L to other, 3L to file)))
        check(saved.resolve(tracks, mapOf(2L to other)) == null)
        check(saved.resolve(tracks, mapOf(2L to file, 3L to file)) == null)
        check(saved.resolve(listOf(primary.copy(isExternal = true), imported), mapOf(1L to file)) == null)
    }
}
