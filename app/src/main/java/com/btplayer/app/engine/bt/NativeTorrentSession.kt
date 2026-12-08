package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.TorrentHashAlias
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Hex
import org.libtorrent4j.InfoHash
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha256Hash
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileErrorAlert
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

internal sealed interface NativeEvent {
    val handleId: Long
    data class Read(override val handleId: Long, val piece: Int, val size: Int) : NativeEvent
    data class Resume(override val handleId: Long, val bytes: ByteArray?) : NativeEvent
    data class Conflict(override val handleId: Long, val otherId: Long, val bytes: ByteArray?) : NativeEvent
    data class Removed(val generation: Long) : NativeEvent {
        override val handleId = 0L
    }
    data class Signal(override val handleId: Long, val type: AlertType, val detail: String? = null) : NativeEvent
}

internal class NativeTorrentSession(
    private val pool: PiecePool,
    post: (NativeEvent) -> Unit,
) {
    private val manager = SessionManager()
    private val pendingPieceFinished = ConcurrentHashMap.newKeySet<Long>()
    private val privateHandles = mutableSetOf<Long>()
    private var networkAllowed = false
    private val listener = object : AlertListener {
        override fun types(): IntArray = alertTypes.map { it.swig() }.toIntArray()

        override fun alert(alert: Alert<*>) {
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
                    val params = alert.params()
                    if (!params.hasResumePieces()) return@runCatching null
                    val buffer = libtorrent.write_resume_data_buf_ex(params.swig())
                    try {
                        buffer.takeIf { it.size <= ResumeDataStore.MAX_BYTES }?.let(Vectors::byte_vector2bytes)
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
                    AlertType.SAVE_RESUME_DATA_FAILED -> NativeEvent.Resume(id, null)
                    AlertType.PIECE_FINISHED -> {
                        if (!pendingPieceFinished.add(id)) return
                        NativeEvent.Signal(id, AlertType.PIECE_FINISHED)
                    }
                    AlertType.FILE_ERROR -> (alert as FileErrorAlert).error().let {
                        NativeEvent.Signal(id, AlertType.FILE_ERROR, "${it.value}: ${it.message}")
                    }
                    AlertType.TORRENT_ERROR -> (alert as TorrentErrorAlert).error().let {
                        NativeEvent.Signal(id, AlertType.TORRENT_ERROR, "${it.value}: ${it.message}")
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
        val pack = networkSettings(false, 0, 0)
        val mask = libtorrent.getStatus().or_(libtorrent.getStorage()).or_(libtorrent.getError())
            .or_(libtorrent.getTracker()).or_(libtorrent.getStats()).or_(Alert.PIECE_PROGRESS_NOTIFICATION)
        pack.setInteger(settings_pack.int_types.alert_mask.swigValue(), mask.to_int())
        pack.alertQueueSize(4096)
        pack.stopTrackerTimeout(1)
        pack.setMaxMetadataSize(MAX_TORRENT_BYTES)
        // PE/MSE is enabled in both directions and still permits compatible plaintext peers.
        pack.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), 1)
        pack.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), 1)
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
        manager.stop()
        manager.removeListener(listener)
        pendingPieceFinished.clear()
        privateHandles.clear()
        networkAllowed = false
    }

    fun acknowledgeFinishedPiece(handleId: Long) {
        pendingPieceFinished.remove(handleId)
    }

    fun add(params: AddTorrentParams, isPrivate: Boolean): TorrentHandle {
        val suspendParallel = isPrivate && privateHandles.isEmpty() && networkAllowed
        if (suspendParallel) setParallelTrackerAnnouncements(false)
        val error = error_code()
        try {
            val native = manager.swig().add_torrent(params.swig(), error)
            if (error.value() != 0 || !native.is_valid) throw IOException("libtorrent rejected the task")
            if (isPrivate) privateHandles.add(native.id())
            return TorrentHandle(native)
        } finally {
            error.delete()
            if (suspendParallel && privateHandles.isEmpty()) setParallelTrackerAnnouncements(true)
        }
    }

    fun markPrivate(handle: TorrentHandle) {
        if (privateHandles.add(handle.swig().id()) && privateHandles.size == 1 && networkAllowed) {
            setParallelTrackerAnnouncements(false)
        }
    }

    fun remove(handle: TorrentHandle) {
        val id = handle.swig().id()
        manager.remove(handle)
        if (privateHandles.remove(id) && privateHandles.isEmpty() && networkAllowed) {
            setParallelTrackerAnnouncements(true)
        }
    }

    fun configure(allowed: Boolean, upload: Int, download: Int) {
        if (!manager.isRunning) return
        if (!allowed && !manager.isPaused) manager.pause()
        networkAllowed = allowed
        manager.applySettings(networkSettings(allowed, upload, download))
        if (allowed && manager.isPaused) manager.resume()
    }

    fun dhtNodes(): Int? = manager.dhtNodes().takeIf { manager.isRunning && it >= 0 }
        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

    fun dhtSnapshot(): ByteArray = Vectors.byte_vector2bytes(session_params.write_session_params_buf(
        manager.swig().session_state(SessionHandle.SAVE_DHT_STATE), SessionHandle.SAVE_DHT_STATE,
    ))

    private fun networkSettings(allowed: Boolean, upload: Int, download: Int) =
        SettingsPack().apply {
            listenInterfaces(if (allowed) "0.0.0.0:0,[::]:0" else LOOPBACK)
            setString(settings_pack.string_types.outgoing_interfaces.swigValue(), if (allowed) "" else "127.0.0.1")
            setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), if (allowed) DHT_BOOTSTRAP_NODES else "")
            // These settings are session-wide. Private torrents require single-tracker announces.
            parallelTrackerAnnouncements(allowed && privateHandles.isEmpty())
            uploadRateLimit(upload)
            downloadRateLimit(download)
            for (key in listOf(
                settings_pack.bool_types.enable_outgoing_utp, settings_pack.bool_types.enable_incoming_utp,
                settings_pack.bool_types.enable_outgoing_tcp, settings_pack.bool_types.enable_incoming_tcp,
                settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp,
                settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
            )) setBoolean(key.swigValue(), allowed)
            setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
            setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(), true)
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
        private const val DHT_BOOTSTRAP_NODES =
            "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
        val STATUS_FLAGS = status_flags_t()
        private val alertTypes = listOf(
            AlertType.READ_PIECE, AlertType.SAVE_RESUME_DATA, AlertType.SAVE_RESUME_DATA_FAILED,
            AlertType.METADATA_RECEIVED, AlertType.TRACKER_REPLY, AlertType.TRACKER_ERROR,
            AlertType.TORRENT_REMOVED, AlertType.FILE_PRIO, AlertType.PIECE_FINISHED, AlertType.TORRENT_FINISHED,
            AlertType.TORRENT_ERROR, AlertType.FILE_ERROR, AlertType.TORRENT_CONFLICT,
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
