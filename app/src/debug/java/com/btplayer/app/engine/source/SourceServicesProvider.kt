package com.btplayer.app.engine.source

import android.content.Context
import java.io.File

internal object SourceServicesProvider {
    fun create(context: Context): SourceServices = create(context.filesDir)

    internal fun create(filesDir: File): SourceServices {
        if (!File(filesDir, "fake_sources").isFile) return SourceServices.noOp
        val fake = FakeSourceServices()
        return SourceServices(fake, fake, fake)
    }
}
