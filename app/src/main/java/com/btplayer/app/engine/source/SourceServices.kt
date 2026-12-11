package com.btplayer.app.engine.source

import com.btplayer.app.domain.DiscoverApi
import com.btplayer.app.domain.SourceCatalogApi
import com.btplayer.app.domain.SubtitleSearchApi

internal data class SourceServices(
    val catalog: SourceCatalogApi,
    val discover: DiscoverApi,
    val subtitles: SubtitleSearchApi,
) {
    companion object {
        val noOp = SourceServices(NoOpSourceServices, NoOpSourceServices, NoOpSourceServices)
    }
}
