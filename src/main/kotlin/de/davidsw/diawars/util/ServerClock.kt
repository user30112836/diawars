package de.davidsw.diawars.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * Snapshot of the server's real (wall-clock) time for `/admin realtime` and
 * the admin mod's realtime section. This is the same clock event start/end
 * times use: epoch seconds, formatted in the server's default zone
 * (`dd.MM.yyyy HH:mm`, see [DateTimeParser.parseToString]).
 */
object ServerClock {

    data class Info(
        val epochMillis: Long,
        val epochSeconds: Long,
        /** `dd.MM.yyyy HH:mm:ss` in the server zone. */
        val dateTime: String,
        /** `dd.MM.yyyy HH:mm` — the exact format event times are shown in. */
        val dateTimeShort: String,
        /** `dd.MM.yyyy` */
        val date: String,
        /** `HH:mm:ss` */
        val time: String,
        /** German weekday name, e.g. `Donnerstag`. */
        val weekday: String,
        val zoneId: String,
    )

    private val DATE_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
    private val DATE_TIME_SHORT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
    private val DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy")
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun now(): Info {
        val zone = ZoneId.systemDefault()
        val instant = Instant.now()
        val zoned = instant.atZone(zone)
        return Info(
            epochMillis = instant.toEpochMilli(),
            epochSeconds = instant.epochSecond,
            dateTime = DATE_TIME.format(zoned),
            dateTimeShort = DATE_TIME_SHORT.format(zoned),
            date = DATE.format(zoned),
            time = TIME.format(zoned),
            weekday = zoned.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.GERMAN),
            zoneId = zone.id,
        )
    }
}
