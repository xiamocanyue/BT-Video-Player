package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.data.storage.AtomicSnapshot
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale
import java.util.MissingResourceException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class SubtitleSettings(
    val delayMs: Long = 0,
    val scale: Float = 1f,
    val choice: SavedSubtitle? = null,
) {
    init {
        require(delayMs in -60_000L..60_000L && scale in 0.6f..1.8f)
    }
}

// null means automatic. Never persist a backend's transient ID for an external track.
@Serializable
internal sealed interface SavedSubtitle {
    @Serializable data object Off : SavedSubtitle
    @Serializable data class Embedded(
        val id: Long,
        val language: String? = null, // null for old ID-only records, empty for an untagged track
        val languageIndex: Int = 0,
        val languageCount: Int = 1,
    ) : SavedSubtitle
    @Serializable data class Bt(val index: Int, val encoding: SubtitleEncoding) : SavedSubtitle
    @Serializable data class Imported(
        val source: String,
        val name: String,
        val encoding: SubtitleEncoding,
        val downloadId: String? = null,
        val archiveName: String? = null,
    ) : SavedSubtitle
}

// MediaPlayer numbers all streams together. mpv numbers subtitles separately.
// Use the order within a language only while both backends expose the same number of matches.
internal fun rememberEmbedded(tracks: List<SubtitleTrackInfo>, id: Long): SavedSubtitle.Embedded? {
    val track = tracks.firstOrNull { !it.isExternal && it.trackId == id } ?: return null
    val language = track.embeddedLanguage()
    val matches = tracks.filter { !it.isExternal && it.embeddedLanguage() == language }
    return SavedSubtitle.Embedded(id, language, matches.indexOf(track), matches.size)
}

internal fun SavedSubtitle.Embedded.resolveId(tracks: List<SubtitleTrackInfo>): Long? {
    if (language == null) return tracks.firstOrNull { !it.isExternal && it.trackId == id }?.trackId
    val matches = tracks.filter { !it.isExternal && it.embeddedLanguage() == language }
    if (matches.size != languageCount) return null
    return matches.getOrNull(languageIndex)?.trackId
}

private fun SubtitleTrackInfo.embeddedLanguage(): String {
    val tag = language.orEmpty().trim().take(64).lowercase().replace('_', '-')
    val code = tag.substringBefore('-')
    if (code == "und" || code.isEmpty()) return ""
    val normalized = when {
        code == "chi" -> "zho"
        code.length == 2 -> try {
            Locale.forLanguageTag(code).getISO3Language()
        } catch (_: MissingResourceException) {
            code
        }
        else -> code
    }
    return normalized + tag.removePrefix(code)
}

// Only file names generated for this video's downloaded archives. An entry path is
// used solely to look up a member, never to construct a file system path.
internal val downloadedZipName = Regex("""[0-9a-f]{24}-[\p{L}\p{N} ._()\[\]-]{1,61}\.zip""")

/** Blocking I/O in the video's private subtitle directory. No document URI or archive is persisted. */
internal class SubtitleMemory(private val directory: File, private val snapshots: AtomicSnapshot) {
    private val target = File(directory, "selection.json")

    private fun decode(bytes: ByteArray): SubtitleSettings? = try {
        Json.decodeFromString(SubtitleSettings.serializer(), bytes.decodeToString()).also {
            val imported = it.choice as? SavedSubtitle.Imported
            if (imported != null) {
                require(sourceName.matches(imported.source))
                require(imported.name.length in 1..512 && '\\' !in imported.name)
                if (imported.archiveName == null) {
                    require('/' !in imported.name)
                } else {
                    require(imported.downloadId == null && downloadedZipName.matches(imported.archiveName))
                    require(imported.name.none { c -> c == ':' || c == '\u0000' })
                    require(imported.name.split('/').none { part -> part.isEmpty() || part == "." || part == ".." })
                }
                require(imported.name.substringAfterLast('.').lowercase() in SubtitleCharsetHelper.extensions)
            }
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    fun read(): SubtitleSettings {
        val bytes = snapshots.read(target, LIMIT) { decode(it) != null }
        return bytes?.let(::decode) ?: SubtitleSettings()
    }

    fun write(settings: SubtitleSettings) {
        Files.createDirectories(directory.toPath())
        val bytes = Json.encodeToString(SubtitleSettings.serializer(), settings).encodeToByteArray()
        snapshots.write(target, bytes, LIMIT) { decode(it) != null }
    }

    fun copySource(source: SubtitleSource, previous: File? = null): File {
        require(source.bytes.size in 1..SubtitleCharsetHelper.MAX_FILE)
        // A reopened document may have changed, or the user may have picked a different ZIP entry.
        // Keep the old copy intact until the new selection has been committed.
        if (previous != null && previous.parentFile == directory && sourceName.matches(previous.name)) {
            val cached = snapshots.read(previous, SubtitleCharsetHelper.MAX_FILE) { it.isNotEmpty() }
            if (cached != null && cached.contentEquals(source.bytes)) return previous
        }
        val path = Files.createTempFile(directory.toPath(), "selected-", ".bin")
        try {
            Files.newOutputStream(path, NOFOLLOW_LINKS).use { it.write(source.bytes) }
            return path.toFile()
        } catch (failure: Exception) {
            Files.deleteIfExists(path)
            throw failure
        }
    }

    fun original(saved: SavedSubtitle.Imported): Pair<File, SubtitleSource> {
        require(sourceName.matches(saved.source))
        val file = File(directory, saved.source)
        val bytes = snapshots.read(file, SubtitleCharsetHelper.MAX_FILE) { it.isNotEmpty() }
            ?: throw IOException("Subtitle source unavailable")
        return file to SubtitleSource(saved.name, bytes)
    }

    // Playback starts from the remembered bytes. Keep the managed path across a missing
    // download so reloading the same archive can still refresh its original track.
    fun downloadedArchive(saved: SavedSubtitle.Imported): File? {
        val name = saved.archiveName?.takeIf(downloadedZipName::matches) ?: return null
        val folder = File(directory, "online").toPath()
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS) && !Files.notExists(folder, NOFOLLOW_LINKS)) return null
        val file = folder.resolve(name)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) && !Files.notExists(file, NOFOLLOW_LINKS)) return null
        return file.toFile()
    }

    /** Editing still prefers the live document, including its current ZIP entry list. */
    suspend fun readForEncoding(
        track: SubtitleSession.Track,
        srtOnly: Boolean,
        readDocument: suspend () -> SubtitleSource,
    ): SubtitleSource = try {
        readDocument()
    } catch (failure: Exception) {
        // A missing document or expired provider grant need not force a player restart.
        // Never mask malformed archives, size limits, cancellation or a missing ZIP entry.
        if (failure !is FileNotFoundException && failure !is SecurityException) throw failure
        if (track.cachedSource?.parentFile != directory || (srtOnly && !track.entryName.endsWith(".srt", true))) {
            throw failure
        }
        val choice = track.savedChoice() as? SavedSubtitle.Imported ?: throw failure
        val (_, source) = original(choice)
        // Keep the full entry path for a later retry, but only the selected bytes are available.
        SubtitleSource(track.entryName, source.bytes)
    }

    // Only the current choice survives playback. Never delete downloaded files or torrent payloads.
    fun prune() {
        // The previous selection can name a source we are about to delete. If updating
        // the backup fails, leave the sources intact so either snapshot still works.
        val bytes = snapshots.checkpoint(target, LIMIT) { decode(it) != null }
        val keep = (bytes?.let(::decode)?.choice as? SavedSubtitle.Imported)?.source
        directory.listFiles()?.filter { it.name != keep && sourceName.matches(it.name) }?.forEach { it.delete() }
    }

    private companion object {
        const val LIMIT = 8192
        val sourceName = Regex("""selected--?\d+\.bin""")
    }
}
