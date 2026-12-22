package com.btplayer.app.engine.player

import android.net.Uri
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.TorrentFileRef
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keep the original bytes in memory only while previewing or applying an import. */
internal class SubtitleDraft(
    val session: SubtitleSession,
    val uri: Uri,
    val source: SubtitleSource,
    replacing: SubtitleSession.Track?,
    private val helper: SubtitleCharsetHelper,
    val btFile: TorrentFileRef? = replacing?.btFile,
) {
    // Editing a specific track keeps its identity across previews. Fresh imports match
    // each entry independently, so previewing an existing language never pins the next one.
    val editing = replacing
    val replacing = editing ?: session.importedTrack(uri, source.name)
    // The track being edited stays the same, but another ZIP entry may use a different charset.
    val initialEncoding = this.replacing?.takeIf {
        source.archiveEntries.isEmpty() || it.entryName == source.name
    }?.encoding ?: SubtitleEncoding.AUTO

    // Snapshot under the controller lock. Fresh imports can still refresh an existing entry.
    val entriesOnOtherTracks: Set<String> = if (editing == null || source.archiveEntries.isEmpty()) {
        emptySet()
    } else {
        session.tracks.filter { it !== editing && it.uri == uri }.mapTo(mutableSetOf()) { it.entryName }
    }

    suspend fun decode(encoding: SubtitleEncoding): DecodedSubtitle = withContext(Dispatchers.Default) {
        helper.decodeWithCharset(source.bytes, encoding.charsetOrNull())
    }
}

/** One list per video, serialized by the controller. Only successful imports are replayed after a seek. */
internal class SubtitleSession {
    class Track(val file: File, val uri: Uri, val entryName: String, val encoding: SubtitleEncoding, val btFile: TorrentFileRef?) {
        var cachedSource: File? = null
        var downloadId: String? = null

        // A restored track reads its private copy. Only an explicit download may reconnect
        // it to a live file, and only within this video's own directory.
        fun matchesRestoredDownload(request: Uri?): Boolean =
            downloadId != null && downloadId == managedId(managedName(request))

        private fun managedName(request: Uri?): String? {
            val directory = cachedSource?.parentFile ?: return null
            val name = File(request?.path ?: return null).name
            return name.takeIf { request == Uri.fromFile(File(File(directory, "online"), name)) }
        }

        private fun managedId(name: String?): String? {
            if (name == null) return null
            val id = name.substringBefore('-')
            return id.takeIf { downloadPrefix.matches(id) && name == "$id-$entryName" }
        }

        fun savedChoice(): SavedSubtitle? {
            btFile?.let { return SavedSubtitle.Bt(it.fileIndex, encoding) }
            val copy = cachedSource ?: return null
            val managed = managedName(uri)
            if (managed != null && downloadedZipName.matches(managed)) {
                return SavedSubtitle.Imported(copy.name, entryName, encoding, archiveName = managed)
            }
            val name = entryName.substringAfterLast('/').substringAfterLast('\\').takeLast(512)
            return SavedSubtitle.Imported(copy.name, name, encoding, downloadId ?: managedId(managed))
        }

        private companion object {
            val downloadPrefix = Regex("[0-9a-f]{24}")
        }
    }

    private val imports = mutableListOf<Track>()
    val tracks: List<Track> get() = imports

    // The same filename can occur in different documents or in different folders of a ZIP.
    // Sources without a document URI have no shared identity.
    fun importedTrack(uri: Uri, path: String): Track? {
        if (uri == Uri.EMPTY) return null
        return imports.firstOrNull { it.uri == uri && it.entryName == path }
    }

    suspend fun install(
        draft: SubtitleDraft,
        encoding: SubtitleEncoding,
        decoded: DecodedSubtitle,
        directory: File,
        helper: SubtitleCharsetHelper,
        attach: suspend (File) -> Unit,
    ): File {
        if (draft.session !== this) throw IOException("Playback session changed")
        val old = draft.replacing
        val index = if (old != null) imports.indexOf(old) else -1
        if (old != null && index < 0) throw IOException("Subtitle changed")
        // A different import may have claimed this document or entry since preview.
        val owner = importedTrack(draft.uri, draft.source.name)
        if (owner != null && owner !== old) throw IOException("Subtitle entry already loaded")
        val file = withContext(Dispatchers.IO) {
            helper.writeConverted(draft.source.name, directory, decoded.text)
        }
        try {
            attach(file)
        } catch (failure: Exception) {
            DiagnosticLog.w("BtSubtitle", "External subtitle attach failed replace=${old != null} " +
                "selected=${encoding.name} detected=${decoded.charset.name()} ${DiagnosticLog.errorSummary(failure)}")
            withContext(Dispatchers.IO) { file.delete() }
            throw failure
        }
        val track = Track(file, draft.uri, draft.source.name, encoding, draft.btFile)
        if (old == null) imports.add(track) else {
            imports[index] = track
            withContext(Dispatchers.IO) { old.file.delete() }
        }
        DiagnosticLog.i("BtSubtitle", "External subtitle installed replace=${old != null} " +
            "selected=${encoding.name} detected=${decoded.charset.name()} tracks=${imports.size}")
        return file
    }
}
