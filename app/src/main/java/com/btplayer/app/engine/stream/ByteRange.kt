package com.btplayer.app.engine.stream

internal sealed interface ByteRange {
    data object Full : ByteRange
    data object Unsatisfiable : ByteRange
    data class Partial(val first: Long, val last: Long) : ByteRange {
        val length: Long get() = last - first + 1
    }

    companion object {
        /** Ignore unrecognized units and valid range sets that require multipart output. */
        fun parse(header: String?, size: Long): ByteRange {
            require(size >= 0)
            if (header == null || !header.startsWith("bytes=", ignoreCase = true)) return Full
            val value = header.substring(6).trim()
            if (',' in value) return Full
            val dash = value.indexOf('-')
            if (dash < 0 || size == 0L) return Unsatisfiable
            val first = value.substring(0, dash)
            val last = value.substring(dash + 1)
            if (first.isEmpty()) {
                val suffix = decimal(last) ?: return Unsatisfiable
                if (suffix == 0L) return Unsatisfiable
                return Partial(size - minOf(suffix, size), size - 1)
            }
            val start = decimal(first) ?: return Unsatisfiable
            val end = if (last.isEmpty()) size - 1 else decimal(last) ?: return Unsatisfiable
            if (start >= size || end < start) return Unsatisfiable
            return Partial(start, minOf(end, size - 1))
        }

        private fun decimal(value: String): Long? {
            if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
            return value.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE
        }
    }
}
