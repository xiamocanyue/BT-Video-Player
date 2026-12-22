package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.data.storage.AtomicSnapshot
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

class ResumePeersTest {
    fun onlyRecentPublicDownloadsRestorePeers() {
        val now = 8_000_000L
        check(canRestorePeers(false, UserRunIntent.RUN, now - 1, now))
        for (stamp in listOf(0L, now + 1, now - RESUME_PEER_TTL_MS, Long.MIN_VALUE)) {
            check(!canRestorePeers(false, UserRunIntent.RUN, stamp, now))
        }
        check(!canRestorePeers(false, UserRunIntent.PAUSE, now, now))
        check(!canRestorePeers(true, UserRunIntent.RUN, now, now))
        check(!canRestorePeers(null, UserRunIntent.RUN, now, now))
        for (ip in listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "198.18.1.1", "::1", "fe80::1", "fc00::1")) {
            check(!eligiblePeer(InetAddress.getByName(ip), 6881))
        }
        val address = InetAddress.getByName("8.8.8.8")
        check(eligiblePeer(address, 6881))
        for (port in listOf(0, 80, 1023, 65536)) check(!eligiblePeer(address, port))
    }

    fun resumeRequiresSustainedPayloadWithoutFailures() {
        val total = 256 * 1024L
        val speed = 64 * 1024
        check(hasUsefulPayload(total, speed, 0, 0))
        check(!hasUsefulPayload(total - 1, speed, 0, 0))
        check(!hasUsefulPayload(total, speed - 1, 0, 0))
        check(!hasUsefulPayload(total, speed, 1, 0))
        check(!hasUsefulPayload(total, speed, 0, 1))
    }

    fun peerTimestampIsBoundToProgressAndBackup() = runBlocking {
        val dir = Files.createTempDirectory("resume-peers").toFile()
        try {
            val store = ResumeDataStore(AtomicSnapshot(), File(dir, "dht"))
            val identity = TorrentStorageIdentity("test", "demo", 1L)
            val file = File(dir, "session.fastresume")
            val original = byteArrayOf(1, 2, 3)
            val newer = byteArrayOf(4, 5)
            store.write(identity, dir, original)
            val legacy = checkNotNull(store.readSnapshot(identity, dir))
            check(legacy.peerSampleMs == 0L && legacy.bytes.contentEquals(original))
            store.write(identity, dir, newer, 1234567L)
            val saved = checkNotNull(store.readSnapshot(identity, dir))
            check(saved.peerSampleMs == 1234567L && saved.bytes.contentEquals(newer))
            check(store.read(identity.copy(storageGeneration = 2L), dir) == null)
            val data = file.readBytes()
            val wrongVersion = data.copyOf().apply { this["BTRESUME".length] = '1'.code.toByte() }
            file.writeBytes(wrongVersion)
            check(store.read(identity, dir)?.contentEquals(original) == true)
            val offset = data.size - newer.size - 1
            data[offset] = (data[offset].toInt() xor 1).toByte()
            file.writeBytes(data)
            val recovered = checkNotNull(store.readSnapshot(identity, dir))
            check(recovered.peerSampleMs == 0L && recovered.bytes.contentEquals(original))
            store.write(identity, dir, newer, 1234568L)
            store.write(identity, dir, original)
            check(checkNotNull(store.readSnapshot(identity, dir)).peerSampleMs == 0L)
            file.writeBytes(byteArrayOf(1))
            check(checkNotNull(store.readSnapshot(identity, dir)).peerSampleMs == 1234568L)
        } finally {
            dir.deleteRecursively()
        }
    }
}
