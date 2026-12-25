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

    data class Online(val host: String, val code: String) : PlaybackMediaKey {
        init {
            require(host.length <= 253 && host.matches(Regex("[a-z0-9][a-z0-9.-]*[a-z0-9]")))
            require(validCode(code))
        }
        companion object {
            private val codePattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
            fun validCode(code: String) = codePattern.matches(code)
        }
        override val encoded: String get() = "ONLINE:$host:$code"
    }

    data class Local(val importId: String) : PlaybackMediaKey {
        init {
            require(importId.isNotBlank())
        }

        override val encoded: String get() = "LOCAL:$importId"
    }

    companion object {
        fun parse(encoded: String): PlaybackMediaKey? {
            val body = encoded.substringAfter(':', "")
            val key = try {
                when (encoded.substringBefore(':')) {
                    "BT" -> Bt(
                        body.substringBefore(':'),
                        body.substringAfter(':', "").toIntOrNull() ?: return null,
                    )
                    "ONLINE" -> Online(body.substringBefore(':'), body.substringAfter(':', ""))
                    "LOCAL" -> Local(body)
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

    data class Online(
        override val mediaKey: PlaybackMediaKey.Online, val title: String, val cover: CoverRef? = null,
    ) : PlaybackTarget {
        override fun toString() = "PlaybackTarget.Online"
    }

    data class Local(val importId: String, val uri: Uri) : PlaybackTarget {
        override val mediaKey = PlaybackMediaKey.Local(importId)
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

// Keep automatic BT selection in sync with the subtitle reader's per-file limit.
internal const val MAX_TEXT_SUBTITLE_BYTES = 4 * 1024 * 1024
internal val textSubtitleExtensions = setOf("srt", "ass", "ssa", "vtt")

// MediaPlayer uses Int indices. The platform backend reserves the higher range for
// external SRTs whose timing the app controls, including when native tracks change.
internal const val FIRST_PLATFORM_SRT_ID = Int.MAX_VALUE + 1L

internal val SubtitleTrackInfo.isPlatformSrt: Boolean
    get() = isExternal && trackId >= FIRST_PLATFORM_SRT_ID

data class SubtitleTrackInfo(
    val trackId: Long,
    val title: String? = null,
    val language: String? = null,
    val isExternal: Boolean = false,
    val isSecondary: Boolean = false,
    val isSelected: Boolean = false,
    val isBtCompanion: Boolean = false,
)
