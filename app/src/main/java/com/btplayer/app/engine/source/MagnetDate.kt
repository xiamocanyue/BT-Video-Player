package com.btplayer.app.engine.source

import java.time.LocalDate
import java.time.DateTimeException

private val yearFirst = Regex("""([0-9]{4})([-/])([0-9]{1,2})\2([0-9]{1,2})""")
private val monthFirst = Regex("""([0-9]{1,2})/([0-9]{1,2})/([0-9]{4})""")

internal fun magnetEpochDay(value: String?): Long? {
    val date = value?.trim() ?: return null
    val ymd = yearFirst.matchEntire(date)?.groupValues
    val mdy = monthFirst.matchEntire(date)?.groupValues
    return try {
        when {
            ymd != null -> LocalDate.of(ymd[1].toInt(), ymd[3].toInt(), ymd[4].toInt()).toEpochDay()
            mdy != null -> LocalDate.of(mdy[3].toInt(), mdy[1].toInt(), mdy[2].toInt()).toEpochDay()
            else -> null
        }
    } catch (_: DateTimeException) {
        null
    }
}
