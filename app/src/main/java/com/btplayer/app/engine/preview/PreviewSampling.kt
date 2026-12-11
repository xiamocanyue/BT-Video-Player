package com.btplayer.app.engine.preview

internal fun previewSamplePoint(length: Long, index: Int, count: Int) =
    (length / count) * index + (length % count) * index / count

internal data class PreviewSampleBuffer(
    val ready: Set<Long>,
    val budgetExhausted: Boolean,
    val waitingForPlan: Boolean,
)

/** Returns whether every sample was attempted. A false result means the byte budget ended sampling. */
internal suspend fun takePreviewSamples(
    count: Int,
    fileSize: Long?,
    durationUs: Long?,
    plan: suspend (List<Long>) -> Unit,
    readBuffer: suspend (Collection<Long>, Boolean) -> PreviewSampleBuffer,
    onReady: () -> Unit,
    awaitMore: suspend () -> Unit,
    decode: suspend (index: Int, requestUs: Long, offset: Long?) -> Unit,
): Boolean {
    suspend fun take(index: Int, offset: Long?) {
        val request = durationUs?.let { previewSamplePoint(it, index, count) } ?: index * 1_000_000L
        decode(index, request, offset)
    }
    if (fileSize == null || durationUs == null) {
        for (index in 0 until count) take(index, fileSize?.let { previewSamplePoint(it, index, count) })
        return true
    }
    val pending = (0 until count).associateWith { previewSamplePoint(fileSize, it, count) }.toMutableMap()
    suspend fun decodeReady(ready: Set<Long>) {
        for ((index, offset) in pending.toList()) {
            if (offset in ready) {
                pending.remove(index)
                take(index, offset)
            }
        }
    }
    plan(pending.values.toList())
    decodeReady(readBuffer(pending.values, false).ready)
    while (pending.isNotEmpty()) {
        val buffer = readBuffer(pending.values, true)
        if (buffer.ready.isNotEmpty()) {
            onReady()
            decodeReady(buffer.ready)
        } else if (buffer.budgetExhausted && !buffer.waitingForPlan) {
            return false
        } else {
            awaitMore()
        }
    }
    return true
}

internal fun previewSamplesComplete(
    frames: Int, target: Int, allAttempted: Boolean, frameFailed: Boolean, missed: Int, readFailed: Boolean,
) = frames == target || (allAttempted && frames > 0 && !frameFailed && missed == 0 && !readFailed)

internal class PreviewFrameSelection {
    private val timestamps = mutableSetOf<Long>()
    private val signatures = mutableSetOf<Long>()

    fun accept(timestamp: Long, signature: () -> Long): Boolean =
        timestamps.add(timestamp) && signatures.add(signature())
}
