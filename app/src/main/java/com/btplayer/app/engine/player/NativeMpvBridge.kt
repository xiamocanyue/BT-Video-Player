package com.btplayer.app.engine.player

import android.content.Context
import android.view.Surface

internal interface NativeMpvBridge {
    fun create(appContext: Context, surface: Surface, hardware: Boolean): Long
    fun command(handle: Long, args: Array<String>): Int
    fun set(handle: Long, key: String, value: String): Int
    fun get(handle: Long, key: String): String?
    fun event(handle: Long): Int
    fun close(handle: Long)

    companion object {
        fun load(): NativeMpvBridge? = JniMpvBridge.takeIf { it.available }
    }
}

internal object JniMpvBridge : NativeMpvBridge {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("btmpv")
            true
        } catch (_: LinkageError) {
            false
        }
    }

    override fun create(appContext: Context, surface: Surface, hardware: Boolean): Long {
        val font = AssSubtitleFonts.resolve(appContext)
        return createPlayer(appContext, surface, hardware, font.family, font.directory?.absolutePath)
    }

    private external fun createPlayer(
        appContext: Context,
        surface: Surface,
        hardware: Boolean,
        fontFamily: String,
        fontDirectory: String?,
    ): Long

    override external fun command(handle: Long, args: Array<String>): Int
    override external fun set(handle: Long, key: String, value: String): Int
    override external fun get(handle: Long, key: String): String?
    override external fun event(handle: Long): Int
    override external fun close(handle: Long)
}
