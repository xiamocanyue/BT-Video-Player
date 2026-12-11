package com.btplayer.app.engine.source

import android.content.Context
import java.io.File

internal object SourceServicesProvider {
    fun create(context: Context, production: () -> SourceServices): SourceServices = create(context.filesDir, production)

    internal fun create(filesDir: File, production: () -> SourceServices = { SourceServices.noOp }): SourceServices {
        if (!File(filesDir, "fake_sources").isFile) return production()
        val fake = FakeSourceServices()
        return SourceServices(fake, fake, fake)
    }
}
