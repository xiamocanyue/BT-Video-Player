package com.btplayer.app.ui.home

import androidx.compose.runtime.mutableStateOf
import com.btplayer.app.core.model.ParseDiagnostics
import com.btplayer.app.domain.EngineError
import com.btplayer.app.domain.TorrentParseState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Keep the input in memory only. The factory must not retain an Activity or ViewModel.
internal class ParseSource(val magnet: MagnetInput?, val resolve: () -> Flow<TorrentParseState>)

internal data class ParseRow(val source: ParseSource, val state: TorrentParseState? = null) {
    val screenState get() = state ?: TorrentParseState.Resolving(ParseDiagnostics(0, null, 0, 0, 0, canStop = true))
    val pending get() = state == null || state is TorrentParseState.Resolving
    val readyId get() = (state as? TorrentParseState.Ready)?.torrentId
}

// A selection belongs to the group, not to a particular visit to its screen.
internal class ParseChoices {
    val singleFiles = mutableStateOf(emptySet<Int>())
    val batchFiles = mutableStateOf(emptyMap<String, Set<Int>>())
    val checkedTasks = mutableStateOf(emptyList<String>())
    val expandedTasks = mutableStateOf(emptySet<String>())
}

internal data class ParseGroup(
    val id: Long,
    val batch: Boolean,
    val rows: List<ParseRow>,
    val choices: ParseChoices = ParseChoices(),
) {
    val resolving get() = rows.count { it.pending }
    val ready get() = rows.count { it.readyId != null }
    val activeMagnets get() = rows.count { it.pending && it.source.magnet != null }
    val title: String get() {
        if (batch) return "批量解析 · ${rows.size} 条"
        val row = rows.single()
        val file = (row.state as? TorrentParseState.Ready)?.files?.firstOrNull { !it.isPadding }
        return file?.relativePath?.substringBefore('/') ?: row.source.magnet?.temporaryTitle ?: "解析任务 #$id"
    }
    val status: String get() = when {
        resolving > 0 && batch -> "解析中… $resolving 条 · 已就绪 $ready 条"
        resolving > 0 -> "解析中…"
        ready == 0 -> "解析已停止或失败 · 查看详情"
        batch -> "已就绪 $ready 条 · 选择下载文件"
        else -> "解析完成 · 选择下载文件"
    }
}

/** Main-thread owned, like its UI and service callers. Every entry holds its own coordinator waiter. */
internal class ParseQueue(
    private val scope: CoroutineScope,
    private val requestForeground: () -> Unit,
) {
    private val mutableGroups = MutableStateFlow<List<ParseGroup>>(emptyList())
    val groups = mutableGroups.asStateFlow()
    private val jobs = mutableMapOf<ParseSource, Job>()
    private val permits = Semaphore(4)
    private var nextId = 0L

    fun submit(sources: List<ParseSource>): Long {
        require(sources.isNotEmpty())
        val group = ParseGroup(++nextId, sources.size > 1, sources.map { ParseRow(it) })
        mutableGroups.value = listOf(group) + groups.value
        if (group.activeMagnets > 0) requestForeground()
        sources.forEach { collect(group.id, it) }
        return group.id
    }

    private fun collect(id: Long, source: ParseSource) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                suspend fun resolve() {
                    val terminal = source.resolve().first { state ->
                        if (state is TorrentParseState.Resolving) publish(id, source, state)
                        state !is TorrentParseState.Resolving
                    }
                    publish(id, source, terminal)
                }
                // Local documents can supply the missing metadata even when all network slots are busy.
                if (source.magnet == null) resolve() else permits.withPermit { resolve() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                publish(id, source, failure("PARSE_FAILED", "解析失败，请重试"))
            } finally {
                if (jobs[source] === coroutineContext[Job]) jobs.remove(source)
            }
        }
        jobs[source] = job
        job.start()
    }

    private fun publish(id: Long, source: ParseSource, state: TorrentParseState?) {
        val current = groups.value.firstOrNull { it.id == id } ?: return
        if (!current.batch && state is TorrentParseState.Ready) {
            current.choices.singleFiles.value = defaultSelectFiles(state.files)
        }
        val updated = ParseRow(source, state)
        val duplicate = updated.readyId != null &&
            current.rows.any { it.source !== source && it.readyId == updated.readyId }
        val rows = current.rows.mapNotNull {
            if (it.source !== source) it else if (duplicate) null else updated
        }
        mutableGroups.value = groups.value.map { if (it.id == id) it.copy(rows = rows) else it }
    }

    fun retry(id: Long, source: ParseSource) {
        val row = groups.value.firstOrNull { it.id == id }?.rows?.find { it.source === source } ?: return
        if (row.state !is TorrentParseState.Failed) return
        publish(id, source, null)
        if (source.magnet != null) requestForeground()
        collect(id, source)
    }

    fun stop(id: Long, source: ParseSource) {
        val row = groups.value.firstOrNull { it.id == id }?.rows?.find { it.source === source } ?: return
        if (!row.pending) return
        jobs.remove(source)?.cancel()
        publish(id, source, failure("STOPPED", "已停止解析", (row.state as? TorrentParseState.Resolving)?.diagnostics))
    }

    fun stopAll() {
        groups.value.forEach { group -> group.rows.filter { it.pending }.forEach { stop(group.id, it.source) } }
    }

    fun dismiss(id: Long) {
        val group = groups.value.firstOrNull { it.id == id } ?: return
        mutableGroups.value = groups.value - group
        group.rows.forEach { jobs.remove(it.source)?.cancel() }
    }

    fun pinned(torrentId: String) {
        mutableGroups.value = groups.value.mapNotNull { group ->
            val rows = group.rows.filterNot { it.readyId == torrentId }
            if (rows.isEmpty()) null else group.copy(rows = rows)
        }
    }

    private fun failure(code: String, message: String, diagnostics: ParseDiagnostics? = null) =
        TorrentParseState.Failed(EngineError(code, message), diagnostics ?: ParseDiagnostics(0, null, 0, 0, 0))
}
