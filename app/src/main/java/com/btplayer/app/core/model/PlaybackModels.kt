package com.btplayer.app.core.model

import android.net.Uri

sealed interface PlaybackMediaKey {
    val encoded: String

    data class Bt(val torrentId: String, val fileIndex: Int) : PlaybackMediaKey {
        init {
            requireManagedSegment(torrentId)
            require(fileIndex >= 0)
        }

        override val encoded: String get() = "BT:$torrentId:$fileIndex"
    }

    data class Local(val importId: String) : PlaybackMediaKey {
        init {
            require(importId.isNotBlank())
        }

        override val encoded: String get() = "LOCAL:$importId"
    }

    data class Online(val sourceId: String, val stableMediaId: String) : PlaybackMediaKey {
        init {
            require(sourceId.isNotBlank() && stableMediaId.isNotBlank())
        }

        override val encoded: String get() = "ONLINE:${sourceId.length}:$sourceId:$stableMediaId"
    }

    companion object {
        /** The source length is measured in UTF-16 code units, matching Kotlin String.length. */
        fun parse(encoded: String): PlaybackMediaKey? {
            val body = encoded.substringAfter(':', "")
            val key = try {
                when (encoded.substringBefore(':')) {
                    "BT" -> Bt(
                        body.substringBefore(':'),
                        body.substringAfter(':', "").toIntOrNull() ?: return null,
                    )
                    "LOCAL" -> Local(body)
                    "ONLINE" -> {
                        val length = body.substringBefore(':').toIntOrNull() ?: return null
                        val payload = body.substringAfter(':', "")
                        if (length !in 1 until payload.lastIndex || payload[length] != ':') return null
                        Online(payload.substring(0, length), payload.substring(length + 1))
                    }
                    else -> return null
                }
            } catch (_: IllegalArgumentException) {
                return null
            }
            return key.takeIf { it.encoded == encoded }
        }
    }
}

sealed interface PlaybackTarget {
    val mediaKey: PlaybackMediaKey

    data class Torrent(val file: TorrentFileRef) : PlaybackTarget {
        override val mediaKey get() = PlaybackMediaKey.Bt(file.torrentId, file.fileIndex)
    }

    data class Local(val importId: String, val uri: Uri) : PlaybackTarget {
        override val mediaKey = PlaybackMediaKey.Local(importId)
    }

    /** Resolve a fresh URL from the source rule when opening this target. */
    data class Online(
        val sourceId: String,
        val stableMediaId: String,
        val streamRef: StreamRef? = null,
    ) : PlaybackTarget {
        override val mediaKey = PlaybackMediaKey.Online(sourceId, stableMediaId)
    }
}

data class PlaybackHistoryItem(
    val target: PlaybackTarget,
    val positionMs: Long,
    val durationMs: Long?,
    val title: String,
    val coverPath: String?,
    val updatedAt: Long,
) {
    val mediaKey: PlaybackMediaKey get() = target.mediaKey
}

data class SubtitleTrackInfo(
    val trackId: Long,
    val title: String? = null,
    val language: String? = null,
    val isExternal: Boolean = false,
    val isSelected: Boolean = false,
)
