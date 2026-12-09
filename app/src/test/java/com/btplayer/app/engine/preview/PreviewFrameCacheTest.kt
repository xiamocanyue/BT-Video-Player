package com.btplayer.app.engine.preview

import com.btplayer.app.engine.assertEquals
import java.io.File
import java.nio.file.Files

class PreviewFrameCacheTest {
    fun deletesOnlyFrameImagesMissingFromTheManifest() {
        val directory = Files.createTempDirectory("preview-frame-cache").toFile()
        try {
            listOf("frame-1.jpg", "frame-22.jpg", "frame-333.jpg").forEach { File(directory, it).writeText("x") }
            File(directory, "frames.tsv").writeText("complete\n0\tframe-1.jpg\n")
            File(directory, "notes.txt").writeText("keep")
            File(directory, "frame-abc.jpg").writeText("keep")
            assertEquals(2, PreviewFrameCache.deleteOrphanFrames(directory, setOf("frame-1.jpg")))
            assertEquals(
                listOf("frame-1.jpg", "frame-abc.jpg", "frames.tsv", "notes.txt"),
                directory.list().orEmpty().sorted(),
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    fun keepsListedFramesAndToleratesAnUnreadableDirectory() {
        val directory = Files.createTempDirectory("preview-frame-cache").toFile()
        try {
            listOf("frame-1.jpg", "frame-2.jpg").forEach { File(directory, it).writeText("x") }
            assertEquals(0, PreviewFrameCache.deleteOrphanFrames(directory, setOf("frame-1.jpg", "frame-2.jpg")))
            assertEquals(2, directory.list().orEmpty().size)
            assertEquals(0, PreviewFrameCache.deleteOrphanFrames(File(directory, "missing"), emptySet()))
        } finally {
            directory.deleteRecursively()
        }
    }
}
