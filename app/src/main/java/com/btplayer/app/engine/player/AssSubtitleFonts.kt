package com.btplayer.app.engine.player

import android.content.Context
import com.btplayer.app.core.diagnostics.DiagnosticLog
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal data class AssFontConfig(val family: String, val directory: File? = null)

internal object AssSubtitleFonts {
    private const val SYSTEM_FAMILY = "Noto Sans CJK SC"
    private const val BUNDLED_FAMILY = "BT Subtitle Han"
    private const val BUNDLED_FILE = "BTSubtitleHan-Regular.otf"
    private const val BUNDLED_SIZE = 4_822_872L
    const val ASSET_PATH = "subtitle-fonts/$BUNDLED_FILE"

    private val systemFonts = listOf("/system/fonts", "/product/fonts", "/system_ext/fonts").flatMap {
        listOf(File(it, "NotoSansCJK-Regular.ttc"), File(it, "NotoSansCJKsc-Regular.otf"))
    }

    // Called on the playback I/O dispatcher before mpv_initialize.
    fun resolve(context: Context): AssFontConfig = prepare(context.noBackupFilesDir, systemFonts) {
        context.assets.open(ASSET_PATH)
    }

    @Synchronized
    internal fun prepare(root: File, candidates: List<File>, openAsset: () -> InputStream): AssFontConfig {
        // mpv loads every file in sub-fonts-dir. Expose only the CJK font, without
        // duplicating the full system collection in the app's private storage.
        for (source in candidates) {
            val font = tryFont {
                if (!source.isFile || !source.canRead() || source.length() == 0L) return@tryFont null
                val dir = File(root, "ass-system-v1")
                Files.createDirectories(dir.toPath())
                val link = File(dir, "cjk." + source.extension).toPath()
                if (!Files.isSymbolicLink(link) || Files.readSymbolicLink(link) != source.toPath()) {
                    Files.deleteIfExists(link)
                    Files.createSymbolicLink(link, source.toPath())
                }
                if (Files.isReadable(link)) AssFontConfig(SYSTEM_FAMILY, dir) else null
            }
            if (font != null) {
                DiagnosticLog.i("BtSubtitle", "ASS font mode=system-link family=$SYSTEM_FAMILY")
                return font
            }
        }

        // Keep partial copies and license files out of the directory scanned by libass.
        val bundled = tryFont {
            val dir = File(root, "ass-bundled-v1")
            Files.createDirectories(dir.toPath())
            val target = File(dir, BUNDLED_FILE)
            if (!target.isFile || target.length() != BUNDLED_SIZE) {
                val temp = Files.createTempFile(root.toPath(), "ass-", ".tmp")
                try {
                    val size = openAsset().use { input ->
                        Files.newOutputStream(temp).use { output -> input.copyTo(output) }
                    }
                    if (size != BUNDLED_SIZE) throw IOException("Incomplete subtitle font")
                    Files.move(temp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            AssFontConfig(BUNDLED_FAMILY, dir)
        }
        return if (bundled != null) {
            DiagnosticLog.i("BtSubtitle", "ASS font mode=bundled family=$BUNDLED_FAMILY bytes=$BUNDLED_SIZE")
            bundled
        } else {
            DiagnosticLog.w("BtSubtitle", "ASS font mode=fallback-system-default family=$SYSTEM_FAMILY")
            AssFontConfig(SYSTEM_FAMILY)
        }
    }

    // Read-only storage, denied links or a missing asset must not prevent playback.
    private inline fun tryFont(block: () -> AssFontConfig?): AssFontConfig? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    }
}
