package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.core.network.isPublicAddress
import java.net.InetAddress
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.swig.peer_info
import org.libtorrent4j.swig.peer_info_vector

internal const val MAX_RESUME_PEERS = 8
internal const val RESUME_PEER_TTL_MS = 30 * 60 * 1000L

internal fun canRestorePeers(isPrivate: Boolean?, intent: UserRunIntent, savedAt: Long, now: Long) =
    isPrivate == false && intent == UserRunIntent.RUN && isRecentSample(savedAt, now)

private fun isRecentSample(savedAt: Long, now: Long) =
    savedAt in 1..now && now - savedAt < RESUME_PEER_TTL_MS

internal class ResumePeerSample<T>(val peers: List<T>, val sampledAtMs: Long)

// No connections yet (null) says nothing about the previous sample. An observed but
// rejected set (empty) must replace it, even if the previous sample is still recent.
internal fun <T> nextPeerSample(
    previous: ResumePeerSample<T>?,
    observed: List<T>?,
    now: Long,
): ResumePeerSample<T>? = when {
    observed == null -> previous?.takeIf { isRecentSample(it.sampledAtMs, now) }
    observed.isEmpty() || now <= 0L -> null
    else -> ResumePeerSample(observed.take(MAX_RESUME_PEERS), now)
}

internal fun eligiblePeer(address: InetAddress, port: Int) =
    port in 1024..65535 && isPublicAddress(address)

internal fun hasUsefulPayload(totalBytes: Long, bytesPerSecond: Int, failures: Int, hashFailures: Int) =
    failures == 0 && hashFailures == 0 && totalBytes >= 256 * 1024L && bytesPerSecond >= 64 * 1024

// Both live and deserialized endpoints are native numeric addresses. Never resolve names from a torrent.
private fun TcpEndpoint.usable() = eligiblePeer(InetAddress.getByName(address().toString()), port())

internal fun AddTorrentParams.recentPeers(): List<TcpEndpoint> {
    if (swig().peers.size !in 1..MAX_RESUME_PEERS) return emptyList()
    // peers() borrows entries from the native params vector, which addTask replaces.
    return peers().filter { it.usable() }.map { it.clone() }
}

internal fun TorrentHandle.sampleResumePeers(): List<TcpEndpoint>? {
    val peers = peer_info_vector()
    return try {
        swig().get_peer_info(peers)
        if (peers.isEmpty()) null else peers.preferredEndpoints()
    } finally {
        peers.delete()
    }
}

// Copy only endpoints, never peer_info objects backed by the temporary native vector.
internal fun peer_info_vector.preferredEndpoints(): List<TcpEndpoint> {
    val outgoing = peer_info.outgoing_connection.to_int()
    val rejected = peer_info.connecting.to_int() or peer_info.handshake.to_int() or
        peer_info.on_parole.to_int() or peer_info.snubbed.to_int()
    return asSequence().filter { peer ->
        val flags = peer.get_flags()
        flags and outgoing != 0 && flags and rejected == 0 &&
            peer.connection_type.eq(peer_info.standard_bittorrent) &&
            hasUsefulPayload(peer.total_download, peer.payload_down_speed, peer.failcount, peer.num_hashfails)
    }.sortedByDescending { it.payload_down_speed }
        .map { TcpEndpoint(it.remote_endpoint()) }
        .filter { it.usable() }
        .distinctBy { it.toString() }
        .take(MAX_RESUME_PEERS)
        .toList()
}
