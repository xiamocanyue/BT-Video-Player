package com.btplayer.app.engine.source

import com.btplayer.app.domain.CollectionKind
import com.btplayer.app.domain.MagnetCandidate
import com.btplayer.app.domain.MediaDetail

internal fun MediaDetail.hasFullProfile(): Boolean =
    title.isNotBlank() && coverRef != null && !releaseDate.isNullOrBlank() &&
        (actorNames.isNotEmpty() || actors.isNotEmpty())

internal fun mergeWorkProfile(first: MediaDetail, later: MediaDetail): MediaDetail = first.copy(
    title = first.title.ifBlank { later.title },
    code = first.code ?: later.code,
    coverRef = first.coverRef ?: later.coverRef,
    releaseDate = first.releaseDate ?: later.releaseDate,
    actorNames = first.actorNames.ifEmpty { later.actorNames },
    actors = first.actors.ifEmpty { later.actors },
    studio = first.studio ?: later.studio,
    label = first.label ?: later.label,
    series = first.series ?: later.series,
    durationMinutes = first.durationMinutes ?: later.durationMinutes,
    tags = first.tags.ifEmpty { later.tags },
    sampleImages = first.sampleImages.ifEmpty { later.sampleImages },
    collections = first.collections + later.collections.filter {
        when (it.kind) {
            CollectionKind.STUDIO -> first.studio == null
            CollectionKind.LABEL -> first.label == null
            CollectionKind.SERIES -> first.series == null
            CollectionKind.GENRE -> first.tags.isEmpty()
        }
    },
)

internal fun sortSourceMagnets(magnets: List<MagnetCandidate>): List<MagnetCandidate> =
    magnets.sortedWith(compareByDescending<MagnetCandidate> { it.seeders }.thenByDescending { it.epochDay })
