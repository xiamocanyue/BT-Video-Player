package com.btplayer.app.engine.source

import com.btplayer.app.core.model.CoverRef

internal fun sourceCoverCacheKey(ref: CoverRef, revision: String): String =
    sha256Hex(listOf(ref.sourceId, revision, ref.url).joinToString("\n").encodeToByteArray())
