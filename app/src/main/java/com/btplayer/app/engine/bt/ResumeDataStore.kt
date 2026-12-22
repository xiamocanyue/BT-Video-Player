package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.data.storage.AtomicSnapshot
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ResumeDataStore(private val snapshots: AtomicSnapshot, private val sessionState: File) {
    internal class Snapshot(val bytes: ByteArray, val peerSampleMs: Long)

    suspend fun read(identity: TorrentStorageIdentity, meta: File): ByteArray? = readSnapshot(identity, meta)?.bytes

    internal suspend fun readSnapshot(identity: TorrentStorageIdentity, meta: File): Snapshot? = withContext(Dispatchers.IO) {
        val prefix = prefix(identity)
        snapshots.read(File(meta, "session.fastresume"), MAX_BYTES) { matches(it, prefix) }?.let { data ->
            val body = prefix.size + HASH_BYTES
            // V1 may contain unranked native peers. Only restore progress from those snapshots.
            if (data[VERSION_INDEX] == V1) Snapshot(data.copyOfRange(body, data.size), 0L)
            else Snapshot(data.copyOfRange(body + Long.SIZE_BYTES, data.size), ByteBuffer.wrap(data).getLong(body))
        }
    }

    suspend fun write(
        identity: TorrentStorageIdentity, meta: File, bytes: ByteArray, peerSampleMs: Long = 0L,
    ) = withContext(Dispatchers.IO) {
        val prefix = prefix(identity)
        require(bytes.size in 1..maxPayloadBytes(identity))
        val stamp = if (peerSampleMs > 0) {
            prefix[VERSION_INDEX] = V2
            ByteBuffer.allocate(Long.SIZE_BYTES).putLong(peerSampleMs).array()
        } else byteArrayOf()
        val digest = MessageDigest.getInstance("SHA-256").apply {
            if (stamp.isNotEmpty()) update(prefix)
            update(stamp)
        }.digest(bytes)
        val data = ByteBuffer.allocate(prefix.size + HASH_BYTES + stamp.size + bytes.size)
            .put(prefix).put(digest).put(stamp).put(bytes).array()
        snapshots.write(File(meta, "session.fastresume"), data, MAX_BYTES) { matches(it, prefix) }
    }

    suspend fun readDht(isValid: (ByteArray) -> Boolean): ByteArray? = withContext(Dispatchers.IO) {
        snapshots.read(sessionState, MAX_BYTES, isValid)
    }

    suspend fun writeDht(bytes: ByteArray, isValid: (ByteArray) -> Boolean) = withContext(Dispatchers.IO) {
        snapshots.write(sessionState, bytes, MAX_BYTES, isValid)
    }

    fun maxPayloadBytes(identity: TorrentStorageIdentity): Int = MAX_BYTES - prefix(identity).size - HASH_BYTES - Long.SIZE_BYTES

    private val listenPortFile get() = File(sessionState.parentFile, "listen_port")

    suspend fun readListenPort(): Int? = withContext(Dispatchers.IO) {
        snapshots.read(listenPortFile, 5) { decodeListenPort(it) != null }?.let(::decodeListenPort)
    }

    suspend fun writeListenPort(port: Int) = withContext(Dispatchers.IO) {
        require(port in LISTEN_PORT_RANGE)
        snapshots.write(listenPortFile, port.toString().encodeToByteArray(), 5) { decodeListenPort(it) != null }
    }

    private fun decodeListenPort(bytes: ByteArray) =
        bytes.decodeToString().toIntOrNull()?.takeIf { it in LISTEN_PORT_RANGE }

    private fun prefix(identity: TorrentStorageIdentity) =
        "BTRESUME1\n${identity.torrentId}\n${identity.storageGeneration}\n".encodeToByteArray()

    private fun matches(data: ByteArray, prefix: ByteArray): Boolean {
        val body = prefix.size + HASH_BYTES
        if (data.size <= body || prefix.indices.any { it != VERSION_INDEX && data[it] != prefix[it] }) return false
        when (data[VERSION_INDEX]) {
            V1 -> Unit
            V2 -> if (data.size <= body + Long.SIZE_BYTES) return false
            else -> return false
        }
        val digest = MessageDigest.getInstance("SHA-256")
        // Preserve V1 checksums, but bind the V2 format marker to the timestamped body.
        if (data[VERSION_INDEX] == V2) digest.update(data, 0, prefix.size)
        digest.update(data, body, data.size - body)
        val expected = data.copyOfRange(prefix.size, body)
        return MessageDigest.isEqual(expected, digest.digest())
    }

    companion object {
        private val VERSION_INDEX = "BTRESUME".length
        private val V1 = '1'.code.toByte()
        private val V2 = '2'.code.toByte()
        private const val HASH_BYTES = 32
        const val MAX_BYTES = 32 * 1024 * 1024
        internal val LISTEN_PORT_RANGE = 20_000..60_000
    }
}
