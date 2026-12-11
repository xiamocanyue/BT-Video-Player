package com.btplayer.app.engine.source

import android.content.Context

internal object SourceServicesProvider {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context, production: () -> SourceServices): SourceServices = production()
}
