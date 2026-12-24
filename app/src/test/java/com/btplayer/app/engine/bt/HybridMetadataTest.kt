package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.TorrentHashAlias

class HybridMetadataTest {
    private class Magnet(vararg hashes: TorrentHashAlias) {
        val aliases = hashes.toList()
    }

    private fun hash(kind: HashKind, value: Byte) = TorrentHashAlias(kind, ByteArray(kind.byteCount) { value })

    fun hybridImportFindsTheOtherPendingHandleInEitherOrder() {
        val v1 = Magnet(hash(HashKind.V1, 1))
        val v2 = Magnet(hash(HashKind.V2, 2))
        val unrelated = Magnet(hash(HashKind.V2, 3))
        val verified = listOf(hash(HashKind.V1, 1), hash(HashKind.V2, 2))
        val tasks = listOf(unrelated, v2, v1)
        check(hybridReplacementPeer(verified, v1, tasks, Magnet::aliases) === v2)
        check(hybridReplacementPeer(verified, v2, tasks.reversed(), Magnet::aliases) === v1)
        check(hybridReplacementPeer(verified, v1, listOf(unrelated, v1), Magnet::aliases) == null)
        check(hybridReplacementPeer(v1.aliases, v1, tasks, Magnet::aliases) == null)
    }

    fun hybridImportRejectsPartialAndAmbiguousHandleMatches() {
        val v1 = Magnet(hash(HashKind.V1, 1))
        val v2 = Magnet(hash(HashKind.V2, 2))
        val verified = v1.aliases + v2.aliases
        val mismatch = Magnet(hash(HashKind.V1, 3), hash(HashKind.V2, 2))
        fun rejects(current: Magnet, vararg others: Magnet) {
            val failure = runCatching {
                hybridReplacementPeer(verified, current, listOf(current, *others), Magnet::aliases)
            }.exceptionOrNull()
            check(failure is IllegalArgumentException)
        }
        rejects(mismatch, v1)
        rejects(v1, mismatch)
        rejects(v1, v2, Magnet(hash(HashKind.V2, 2)))
    }
}
