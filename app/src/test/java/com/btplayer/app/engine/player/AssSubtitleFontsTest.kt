package com.btplayer.app.engine.player

import com.btplayer.app.engine.assertEquals
import java.io.File
import java.io.IOException
import java.nio.file.Files

class AssSubtitleFontsTest {
    private val asset = listOf(File("app"), File("."))
        .map { File(it, "src/main/assets/" + AssSubtitleFonts.ASSET_PATH) }
        .first(File::isFile)

    fun bundledFontCoversChineseAndMatchesMpvFamily() = withRoot { root ->
        check(asset.length() in 1..5_000_000L)
        val config = AssSubtitleFonts.prepare(root, emptyList(), asset::inputStream)
        val file = checkNotNull(config.directory).listFiles()!!.single()
        // EngineJvmChecks runs on the host JDK. Android's compile classpath omits AWT.
        val type = Class.forName("java.awt.Font")
        val format = type.getField("TRUETYPE_FONT").getInt(null)
        val font = type.getMethod("createFont", Int::class.javaPrimitiveType, File::class.java)
            .invoke(null, format, file)
        assertEquals(config.family, type.getMethod("getFamily").invoke(font))
        val sample = "简体中文 · 你好，世界！繁體中文 · 臺灣與香港「行内切换」ASS 123"
        assertEquals(-1, type.getMethod("canDisplayUpTo", String::class.java).invoke(font, sample))
    }

    fun missingSystemFontReusesAndRepairsThePrivateCopy() = withRoot { root ->
        val missing = listOf(File(root, "unavailable.ttc"))
        val first = AssSubtitleFonts.prepare(root, missing, asset::inputStream)
        val file = checkNotNull(first.directory).listFiles()!!.single()
        assertEquals(first, AssSubtitleFonts.prepare(root, missing) { error("Reopened asset") })
        file.writeText("truncated")
        assertEquals(first, AssSubtitleFonts.prepare(root, missing, asset::inputStream))
        check(asset.readBytes().contentEquals(file.readBytes()))
    }

    fun failedLinkFallsBackAndCopyFailuresKeepPlaybackAvailable() = withRoot { root ->
        File(root, "ass-system-v1").writeText("directory unavailable")
        val font = AssSubtitleFonts.prepare(root, listOf(asset), asset::inputStream)
        assertEquals("BT Subtitle Han", font.family)
        val unavailable = File(root, "unavailable").apply { mkdir() }
        val expected = AssFontConfig("Noto Sans CJK SC")
        assertEquals(expected, AssSubtitleFonts.prepare(unavailable, emptyList()) { throw IOException() })
        assertEquals(expected, AssSubtitleFonts.prepare(unavailable, emptyList()) { "partial".byteInputStream() })
        check(unavailable.walk().none { it.isFile })
    }

    private fun withRoot(test: (File) -> Unit) {
        val root = Files.createTempDirectory("ass-fonts").toFile()
        try {
            test(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
