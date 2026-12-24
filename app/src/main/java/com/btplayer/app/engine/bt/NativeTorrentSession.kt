package com.btplayer.app.engine.bt

import android.system.OsConstants
import com.btplayer.app.core.diagnostics.DiagnosticLog
import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.TorrentHashAlias
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Hex
import org.libtorrent4j.InfoHash
import org.libtorrent4j.Operation
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha256Hash
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileErrorAlert
import org.libtorrent4j.alerts.IncomingConnectionAlert
import org.libtorrent4j.alerts.ListenFailedAlert
import org.libtorrent4j.alerts.ReadPieceAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.alerts.TorrentConflictAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.alerts.TorrentRemovedAlert
import org.libtorrent4j.swig.bdecode_node
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.byte_vector
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.session_params
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.status_flags_t
import org.libtorrent4j.swig.torrent_handle

internal sealed interface NativeEvent {
    val handleId: Long
    data class Read(override val handleId: Long, val piece: Int, val size: Int) : NativeEvent
    data class Resume(override val handleId: Long, val bytes: ByteArray?) : NativeEvent
    data class Conflict(override val handleId: Long, val otherId: Long, val bytes: ByteArray?) : NativeEvent
    data class Removed(val generation: Long) : NativeEvent {
        override val handleId = 0L
    }
    data class ListenPortBusy(val port: Int) : NativeEvent {
        override val handleId = 0L
    }
    data class Signal(
        override val handleId: Long,
        val type: AlertType,
        val detail: String? = null,
        val errorValue: Int? = null,
        val filename: String? = null,
    ) : NativeEvent
}

/**
 * V7-27: the libtorrent session keys this file writes explicitly, collected in one place.
 *
 * Keys not listed here (and not written by [NativeTorrentSession.networkSettings]) stay at libtorrent defaults.
 * Defaults quoted below come from src/settings_pack.cpp at libtorrent commit 24a3adf, the submodule pin of
 * libtorrent4j v2.1.0-39 (libtorrent 2.1 development line, not RC_2_0).
 *
 * Keys whose value depends on state are still written by NativeTorrentSession itself and are not tunable here:
 * listen_interfaces, outgoing_interfaces, dht_bootstrap_nodes, announce_to_all_trackers, announce_to_all_tiers,
 * upload_rate_limit, download_rate_limit, enable_outgoing_utp, enable_incoming_utp, enable_outgoing_tcp,
 * enable_incoming_tcp, enable_upnp, enable_natpmp, enable_dht, enable_lsd, alert_mask,
 * max_metadata_size (MAX_TORRENT_BYTES). The upload default stays NativeTorrentSession.DEFAULT_UPLOAD_KBPS.
 */
internal object SessionTuning {
    /**
     * Master switch for the candidate values in [applyCandidates]. 【待测速】
     * false: none of the candidate keys is written and libtorrent keeps its defaults, so the generated
     * settings_pack is identical to the one before V7-27.
     */
    const val APPLY_V7_27_TUNING = false

    // ---- Keys written today; the values are unchanged by V7-27. ----

    /** settings_pack `alert_queue_size`, currently 4096 (SettingsPack.alertQueueSize). */
    const val ALERT_QUEUE_SIZE = 4096

    /** settings_pack `stop_tracker_timeout`, currently 1 second (SettingsPack.stopTrackerTimeout). */
    const val STOP_TRACKER_TIMEOUT_SECONDS = 1

    /** settings_pack `in_enc_policy` and `out_enc_policy`, currently 1 (pe_enabled: encrypt when possible, plaintext still allowed). */
    const val ENCRYPTION_POLICY = 1

    /** settings_pack `max_retry_port_bind`, currently 0. */
    const val MAX_RETRY_PORT_BIND = 0

    /** settings_pack `listen_system_port_fallback`, currently false. */
    const val LISTEN_SYSTEM_PORT_FALLBACK = false

    /** settings_pack `enable_ip_notifier`, currently false. */
    const val ENABLE_IP_NOTIFIER = false

    /** settings_pack `ssrf_mitigation`, currently true. */
    const val SSRF_MITIGATION = true

    // ---- Candidate values, only written when APPLY_V7_27_TUNING is true. All 【待测速】. ----

    /** `connections_limit`: libtorrent default 200. 300 is a phone-sized step; the high_performance_seed preset uses 8000 for seed boxes. */
    private const val CANDIDATE_CONNECTIONS_LIMIT = 300

    /** `unchoke_slots_limit`: libtorrent default 8. */
    private const val CANDIDATE_UNCHOKE_SLOTS_LIMIT = 16

    /** `max_out_request_queue`: libtorrent default 500. 1500 is the value in libtorrent's high_performance_seed preset. */
    private const val CANDIDATE_MAX_OUT_REQUEST_QUEUE = 1_500

    // V7-34 A13: `active_downloads` and `active_limit` are intentionally not candidates. They only limit
    // auto_managed torrents, and the tasks added by TorrentCoordinator are not auto_managed, so they do nothing.

    /**
     * `max_queued_disk_bytes`: libtorrent default 1 MiB, 7 MiB in the high_performance_seed preset.
     * With the posix disk I/O used by start() (async_write writes synchronously and returns false) this is expected
     * to have little effect. 【待验证】
     */
    private const val CANDIDATE_MAX_QUEUED_DISK_BYTES = 7 * 1024 * 1024

    /**
     * `recv_socket_buffer_size`: libtorrent default 0 (leave the OS value). A non-zero value stops kernel auto-tuning
     * for those sockets and is capped by the system limit. 不建议开启：会关闭内核自动调优。【待验证】
     */
    private const val CANDIDATE_RECV_SOCKET_BUFFER_BYTES = 1024 * 1024

    /** `send_socket_buffer_size`: libtorrent default 0 (leave the OS value). 不建议开启：会关闭内核自动调优。【待验证】 */
    private const val CANDIDATE_SEND_SOCKET_BUFFER_BYTES = 512 * 1024

    /**
     * Writes the candidate keys into the initial session pack. They are session-wide and are never rewritten by
     * NativeTorrentSession.configure, which only applies the network keys, so they persist for the session.
     */
    fun applyCandidates(pack: SettingsPack) {
        pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), CANDIDATE_CONNECTIONS_LIMIT)
        pack.setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), CANDIDATE_UNCHOKE_SLOTS_LIMIT)
        pack.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), CANDIDATE_MAX_OUT_REQUEST_QUEUE)
        pack.setInteger(settings_pack.int_types.max_queued_disk_bytes.swigValue(), CANDIDATE_MAX_QUEUED_DISK_BYTES)
        pack.setInteger(settings_pack.int_types.recv_socket_buffer_size.swigValue(), CANDIDATE_RECV_SOCKET_BUFFER_BYTES)
        pack.setInteger(settings_pack.int_types.send_socket_buffer_size.swigValue(), CANDIDATE_SEND_SOCKET_BUFFER_BYTES)
    }
}

internal class NativeTorrentSession(
    private val pool: PiecePool,
    private val snapshotLimit: (Long) -> BandwidthCoordinator.TemporaryLimit?,
    post: (NativeEvent) -> Unit,
) {
    private val manager = SessionManager()
    private val closeRedundantKey = settings_pack.bool_types.close_redundant_connections.swigValue()
    val playbackSeeds = PlaybackSeedRetention(
        { manager.settings().getBoolean(closeRedundantKey) },
        { enabled -> manager.applySettings(SettingsPack().setBoolean(closeRedundantKey, enabled)) },
    )
    private val incomingConnectionCount = AtomicLong()
    private val pendingPieceFinished = ConcurrentHashMap.newKeySet<Long>()
    private class ResumeRequest(
        val limit: Int,
        val peers: List<TcpEndpoint>,
        val throttle: BandwidthCoordinator.TemporaryLimit?,
    )

    private val resumeRequests = ConcurrentHashMap<Long, ResumeRequest>()
    // Private handles with 2+ trackers. Parallel tracker announces stay on unless this set is non-empty.
    private val sequentialAnnounceHandles = mutableSetOf<Long>()
    private var networkAllowed = false
    private val lastDroppedWarnNs = AtomicLong(System.nanoTime() - DROPPED_WARN_INTERVAL_NS)
    private val listener = object : AlertListener {
        override fun types(): IntArray = alertTypes.map { it.swig() }.toIntArray()

        override fun alert(alert: Alert<*>) {
            if (alert.type() == AlertType.ALERTS_DROPPED) {
                warnAlertsDropped()
                return
            }
            if (alert is IncomingConnectionAlert) {
                incomingConnectionCount.incrementAndGet()
                return
            }
            if (alert is ListenFailedAlert) {
                if (alert.operation() == Operation.SOCK_BIND && alert.error().value == OsConstants.EADDRINUSE) {
                    post(NativeEvent.ListenPortBusy(alert.port()))
                }
                return
            }
            if (alert !is TorrentAlert<*>) return
            if (alert is TorrentRemovedAlert) {
                post(NativeEvent.Removed(alert.swig().getUserdata().get()))
                return
            }
            val id = alert.handle().swig().id()
            val event = when (alert) {
                is ReadPieceAlert -> {
                    val piece = alert.piece()
                    val target = pool.takeAlertTarget(NativeReadKey(id, piece)) ?: return
                    val length = alert.size()
                    val copied = !alert.error().isError && length in 1..target.size &&
                        NativePieceCopy.into(alert.bufferPtr(), target, length)
                    NativeEvent.Read(id, piece, if (copied) length else 0)
                }
                is SaveResumeDataAlert -> NativeEvent.Resume(id, runCatching {
                    val request = resumeRequests.remove(id) ?: return@runCatching null
                    val limit = request.limit
                    val params = alert.params()
                    if (!params.hasResumePieces()) return@runCatching null
                    // Replace libtorrent's unfiltered peer pool, including on private snapshots.
                    params.peers(request.peers)
                    // Update only the snapshot. The live handle must stay throttled during playback.
                    request.throttle?.let { params.downloadLimit = it.originalOrCurrent(params.downloadLimit) }
                    val buffer = libtorrent.write_resume_data_buf_ex(params.swig())
                    try {
                        if (buffer.size !in 1..limit) {
                            DiagnosticLog.w("BtTorrent", "Resume body exceeds snapshot limit: ${buffer.size} / $limit")
                            null
                        } else Vectors.byte_vector2bytes(buffer)
                    } finally {
                        buffer.delete()
                    }
                }.getOrNull())
                is TorrentConflictAlert -> NativeEvent.Conflict(id, alert.conflictingTorrent.swig().id(), runCatching {
                    val params = AddTorrentParams()
                    params.torrentInfo = alert.metadata
                    Vectors.byte_vector2bytes(libtorrent.write_torrent_file_buf_ex(params.swig()))
                        .takeIf { it.size <= MAX_TORRENT_BYTES }
                }.getOrNull())
                else -> when (alert.type()) {
                    AlertType.SAVE_RESUME_DATA_FAILED -> {
                        resumeRequests.remove(id)
                        NativeEvent.Resume(id, null)
                    }
                    AlertType.PIECE_FINISHED -> {
                        if (!pendingPieceFinished.add(id)) return
                        NativeEvent.Signal(id, AlertType.PIECE_FINISHED)
                    }
                    AlertType.FILE_ERROR -> (alert as FileErrorAlert).let { file ->
                        val error = file.error()
                        NativeEvent.Signal(id, AlertType.FILE_ERROR,
                            "${error.value}: ${error.message} operation=${file.operation()}", error.value, file.filename())
                    }
                    AlertType.TORRENT_ERROR -> (alert as TorrentErrorAlert).error().let {
                        NativeEvent.Signal(id, AlertType.TORRENT_ERROR, "${it.value}: ${it.message}", it.value)
                    }
                    else -> NativeEvent.Signal(id, alert.type())
                }
            }
            post(event)
        }
    }

    fun start(dhtBytes: ByteArray?) {
        if (manager.isRunning) return
        val restored = dhtBytes?.let(::decodeDht)
        val pack = networkSettings(false, DEFAULT_UPLOAD_KBPS * 1_000 / 8, 0, 0)
        // getPeer() stays (V7-34 A13): INCOMING_CONNECTION needs it for the inbound-connection diagnostic. It also queues
        // peer connect/disconnect alerts nobody reads, which adds queue pressure; ALERTS_DROPPED now reports overflow.
        val mask = libtorrent.getStatus().or_(libtorrent.getStorage()).or_(libtorrent.getError())
            .or_(libtorrent.getTracker()).or_(libtorrent.getStats()).or_(libtorrent.getPeer())
            .or_(Alert.PIECE_PROGRESS_NOTIFICATION)
        pack.setInteger(settings_pack.int_types.alert_mask.swigValue(), mask.to_int())
        pack.alertQueueSize(SessionTuning.ALERT_QUEUE_SIZE)
        pack.stopTrackerTimeout(SessionTuning.STOP_TRACKER_TIMEOUT_SECONDS)
        pack.setMaxMetadataSize(MAX_TORRENT_BYTES)
        // PE/MSE is enabled in both directions and still permits compatible plaintext peers.
        pack.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), SessionTuning.ENCRYPTION_POLICY)
        pack.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), SessionTuning.ENCRYPTION_POLICY)
        // V7-27 candidates. With the switch false nothing is written and every key keeps its previous value.
        if (SessionTuning.APPLY_V7_27_TUNING) SessionTuning.applyCandidates(pack)
        val params = restored?.let(::SessionParams) ?: SessionParams()
        params.setSettings(pack)
        params.setPosixDiskIO()
        manager.addListener(listener)
        try {
            manager.start(params)
            check(manager.isRunning) { "libtorrent session did not start" }
        } catch (failure: Throwable) {
            manager.removeListener(listener)
            throw failure
        }
    }

    fun stop() {
        playbackSeeds.reset()
        manager.stop()
        manager.removeListener(listener)
        pendingPieceFinished.clear()
        resumeRequests.clear()
        sequentialAnnounceHandles.clear()
        incomingConnectionCount.set(0)
        networkAllowed = false
    }

    fun acknowledgeFinishedPiece(handleId: Long) {
        pendingPieceFinished.remove(handleId)
    }

    /** V7-34 A13: libtorrent overflowed its alert queue, so piece/tracker/read events may be missing. At most once a minute. */
    private fun warnAlertsDropped() {
        val now = System.nanoTime()
        val last = lastDroppedWarnNs.get()
        if (now - last < DROPPED_WARN_INTERVAL_NS || !lastDroppedWarnNs.compareAndSet(last, now)) return
        DiagnosticLog.w("BtTorrent", "libtorrent dropped alerts (queue ${SessionTuning.ALERT_QUEUE_SIZE}); some events may be missing")
    }

    fun add(params: AddTorrentParams, isPrivate: Boolean): TorrentHandle {
        val info = params.torrentInfo?.infoHashes() ?: params.infoHashes
        val session = manager.swig()
        if ((info.hasV1() && exists(session.find_torrent(info.getV1().swig()))) ||
            (info.hasV2() && exists(session.find_torrent(info.swig().getV2())))
        ) throw PieceUnavailable("Matching native torrent already exists without a reusable coordinator task")
        val plannedTrackers = params.trackers.size
        val suspendParallel = requiresSequentialAnnounce(isPrivate, plannedTrackers) &&
            sequentialAnnounceHandles.isEmpty() && networkAllowed
        if (suspendParallel) setParallelTrackerAnnouncements(false)
        val error = error_code()
        try {
            val native = session.add_torrent(params.swig(), error)
            if (error.value() != 0 || !native.is_valid) {
                throw IOException("libtorrent rejected the task (${error.value()}): ${error.message()}")
            }
            val handle = TorrentHandle(native)
            if (requiresSequentialAnnounce(isPrivate, maxOf(plannedTrackers, handle.trackers().size))) {
                trackSequentialAnnounce(native.id())
            }
            return handle
        } finally {
            error.delete()
            if (suspendParallel && sequentialAnnounceHandles.isEmpty()) setParallelTrackerAnnouncements(true)
        }
    }

    private fun exists(handle: torrent_handle): Boolean = try {
        handle.is_valid
    } finally {
        handle.delete()
    }

    /** Call after the handle's tracker list is final; a private handle with 0 or 1 tracker keeps parallel on. */
    fun markPrivate(handle: TorrentHandle) {
        if (requiresSequentialAnnounce(true, handle.trackers().size)) trackSequentialAnnounce(handle.swig().id())
    }

    private fun trackSequentialAnnounce(id: Long) {
        if (sequentialAnnounceHandles.add(id) && sequentialAnnounceHandles.size == 1 && networkAllowed) {
            setParallelTrackerAnnouncements(false)
        }
    }

    fun remove(handle: TorrentHandle) {
        val id = handle.swig().id()
        playbackSeeds.release(id)
        manager.remove(handle)
        resumeRequests.remove(id)
        if (sequentialAnnounceHandles.remove(id) && sequentialAnnounceHandles.isEmpty() && networkAllowed) {
            setParallelTrackerAnnouncements(true)
        }
    }

    fun saveResumeData(
        handle: TorrentHandle,
        maxPayloadBytes: Int,
        flush: Boolean,
        peers: List<TcpEndpoint>,
    ) {
        val id = handle.swig().id()
        // Capture on the coordinator mailbox. The alert thread only sees the immutable request.
        resumeRequests[id] = ResumeRequest(maxPayloadBytes, peers, snapshotLimit(id))
        try {
            if (flush) handle.saveResumeData(TorrentHandle.FLUSH_DISK_CACHE) else handle.saveResumeData()
        } catch (error: Exception) {
            resumeRequests.remove(id)
            throw error
        }
    }

    fun configure(allowed: Boolean, upload: Int, download: Int, listenPort: Int, reopen: Boolean = false) {
        if (!manager.isRunning) return
        if (!allowed) playbackSeeds.reset()
        if (!allowed && !manager.isPaused) manager.pause()
        networkAllowed = allowed
        manager.applySettings(networkSettings(allowed, upload, download, listenPort))
        if (allowed && reopen) manager.swig().reopen_network_sockets()
        if (allowed && manager.isPaused) manager.resume()
    }

    fun dhtNodes(): Int? = manager.dhtNodes().takeIf { manager.isRunning && it >= 0 }
        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

    fun incomingConnections(): Long = incomingConnectionCount.get()

    fun boundListenPort(): Int? =
        if (manager.isRunning && networkAllowed) manager.swig().listen_port().takeIf { it in 1..65535 } else null

    fun dhtSnapshot(): ByteArray = Vectors.byte_vector2bytes(session_params.write_session_params_buf(
        manager.swig().session_state(SessionHandle.SAVE_DHT_STATE), SessionHandle.SAVE_DHT_STATE,
    ))

    private fun networkSettings(allowed: Boolean, upload: Int, download: Int, port: Int) =
        SettingsPack().apply {
            listenInterfaces(if (allowed) "0.0.0.0:$port,[::]:$port" else LOOPBACK)
            setInteger(settings_pack.int_types.max_retry_port_bind.swigValue(), SessionTuning.MAX_RETRY_PORT_BIND)
            setBoolean(
                settings_pack.bool_types.listen_system_port_fallback.swigValue(),
                SessionTuning.LISTEN_SYSTEM_PORT_FALLBACK,
            )
            setString(settings_pack.string_types.outgoing_interfaces.swigValue(), if (allowed) "" else "127.0.0.1")
            setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), if (allowed) DHT_BOOTSTRAP_NODES else "")
            // Session-wide. Only private torrents with several trackers require BEP 12 sequential announces.
            parallelTrackerAnnouncements(allowed && sequentialAnnounceHandles.isEmpty())
            uploadRateLimit(upload)
            downloadRateLimit(download)
            for (key in listOf(
                settings_pack.bool_types.enable_outgoing_utp, settings_pack.bool_types.enable_incoming_utp,
                settings_pack.bool_types.enable_outgoing_tcp, settings_pack.bool_types.enable_incoming_tcp,
                settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp,
                settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
            )) setBoolean(key.swigValue(), allowed)
            setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), SessionTuning.ENABLE_IP_NOTIFIER)
            setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(), SessionTuning.SSRF_MITIGATION)
        }

    private fun setParallelTrackerAnnouncements(enabled: Boolean) {
        manager.applySettings(SettingsPack().apply { parallelTrackerAnnouncements(enabled) })
    }

    private fun SettingsPack.parallelTrackerAnnouncements(enabled: Boolean) {
        setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), enabled)
        setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), enabled)
    }

    companion object {
        const val LOOPBACK = "127.0.0.1:0,[::1]:0"
        const val DEFAULT_UPLOAD_KBPS = 16_000
        private const val DROPPED_WARN_INTERVAL_NS = 60_000_000_000L
        private const val DHT_BOOTSTRAP_NODES =
            "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
        val STATUS_FLAGS = status_flags_t()
        private val alertTypes = listOf(
            AlertType.READ_PIECE, AlertType.SAVE_RESUME_DATA, AlertType.SAVE_RESUME_DATA_FAILED,
            AlertType.METADATA_RECEIVED, AlertType.TRACKER_REPLY, AlertType.TRACKER_ERROR,
            AlertType.TORRENT_REMOVED, AlertType.FILE_PRIO, AlertType.PIECE_FINISHED, AlertType.TORRENT_FINISHED,
            AlertType.TORRENT_CHECKED, AlertType.HASH_FAILED, AlertType.INCOMING_CONNECTION,
            AlertType.TORRENT_ERROR, AlertType.FILE_ERROR, AlertType.TORRENT_CONFLICT, AlertType.LISTEN_FAILED,
            AlertType.ALERTS_DROPPED,
        )

        fun decodeDht(bytes: ByteArray): session_params? {
            val node = bdecode_node()
            val source = byte_vector(bytes)
            return try {
                if (bdecode_node.bdecode(source, node, error_code()) != 0 ||
                    node.type() != bdecode_node.type_t.dict_t || node.dict_size() == 0
                ) null
                else session_params.read_session_params(node, SessionHandle.SAVE_DHT_STATE)
            } finally {
                node.delete()
                source.delete()
            }
        }
    }
}

// verified_pieces is used in seed mode. Regular resume data tracks completed pieces in have_pieces.
internal fun AddTorrentParams.hasResumePieces(): Boolean =
    swig().get_have_pieces().count() > 0 || swig().get_verified_pieces().count() > 0

internal fun InfoHash.aliases(): List<TorrentHashAlias> = buildList {
    if (hasV1()) add(TorrentHashAlias(HashKind.V1, Hex.decode(getV1().toHex())))
    if (hasV2()) add(TorrentHashAlias(HashKind.V2, Hex.decode(Sha256Hash(swig().getV2()).toHex())))
}

internal fun loadTorrent(bytes: ByteArray): AddTorrentParams {
    val error = error_code()
    val buffer = byte_vector(bytes)
    try {
        val params = add_torrent_params.load_torrent_buffer(buffer, error)
        if (error.value() == 0 && params.ti_ptr()?.is_valid() == true) return AddTorrentParams(params)
        params.delete()
        throw IllegalArgumentException("Invalid torrent metadata")
    } finally {
        buffer.delete()
        error.delete()
    }
}

internal fun restoreResume(bytes: ByteArray): AddTorrentParams? {
    val error = error_code()
    val buffer = byte_vector(bytes)
    try {
        val params = libtorrent.read_resume_data_ex(buffer, error)
        if (error.value() == 0) return AddTorrentParams(params)
        params.delete()
        return null
    } finally {
        buffer.delete()
        error.delete()
    }
}

internal object NativePieceCopy {
    private val available by lazy {
        runCatching { System.loadLibrary("btpiececopy") }.isSuccess
    }

    fun into(address: Long, destination: ByteArray, length: Int): Boolean =
        address != 0L && copy(address, destination, length)

    fun requireAvailable() {
        if (!available) throw PieceUnavailable("The BT Piece JNI library could not be loaded")
    }

    private external fun copy(address: Long, destination: ByteArray, length: Int): Boolean
}

/** One entry per native error type, so interleaved FILE_ERROR / TORRENT_ERROR pairs stay quiet. */
internal class NativeErrorLog {
    private data class Entry(val detail: String?, val filename: String?, val timeMs: Long)
    private val recent = mutableMapOf<String, Entry>()

    fun allow(type: String, detail: String?, filename: String?, nowMs: Long): Boolean {
        val last = recent[type]
        if (last != null && last.detail == detail && last.filename == filename &&
            nowMs - last.timeMs in 0L until 5_000L
        ) return false
        recent[type] = Entry(detail, filename, nowMs)
        return true
    }
}
