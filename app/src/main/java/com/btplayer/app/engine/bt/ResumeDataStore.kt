package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentStorageIdentity
import com.btplayer.app.data.storage.AtomicSnapshot
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ResumeDataStore(private val snapshots: AtomicSnapshot, private val sessionState: File) {
    suspend fun read(identity: TorrentStorageIdentity, meta: File): ByteArray? = withContext(Dispatchers.IO) {
        val prefix = prefix(identity)
        snapshots.read(File(meta, "session.fastresume"), MAX_BYTES) { matches(it, prefix) }
            ?.let { it.copyOfRange(prefix.size + HASH_BYTES, it.size) }
    }

    suspend fun write(identity: TorrentStorageIdentity, meta: File, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val prefix = prefix(identity)
        require(bytes.size in 1..maxPayloadBytes(identity))
        val data = ByteBuffer.allocate(prefix.size + HASH_BYTES + bytes.size)
            .put(prefix).put(MessageDigest.getInstance("SHA-256").digest(bytes)).put(bytes).array()
        snapshots.write(File(meta, "session.fastresume"), data, MAX_BYTES) { matches(it, prefix) }
    }

    suspend fun readDht(isValid: (ByteArray) -> Boolean): ByteArray? = withContext(Dispatchers.IO) {
        snapshots.read(sessionState, MAX_BYTES, isValid)
    }

    suspend fun writeDht(bytes: ByteArray, isValid: (ByteArray) -> Boolean) = withContext(Dispatchers.IO) {
        snapshots.write(sessionState, bytes, MAX_BYTES, isValid)
    }

    fun maxPayloadBytes(identity: TorrentStorageIdentity): Int = MAX_BYTES - prefix(identity).size - HASH_BYTES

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
        if (data.size <= body || !prefix.indices.all { data[it] == prefix[it] }) return false
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(data, body, data.size - body)
        val expected = data.copyOfRange(prefix.size, body)
        return MessageDigest.isEqual(expected, digest.digest())
    }

    companion object {
        private const val HASH_BYTES = 32
        const val MAX_BYTES = 32 * 1024 * 1024
        internal val LISTEN_PORT_RANGE = 20_000..60_000
    }
}
