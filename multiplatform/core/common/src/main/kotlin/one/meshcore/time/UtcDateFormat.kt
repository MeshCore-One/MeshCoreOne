package one.meshcore.time

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val LOG_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
private val ISO_8601_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)

fun formatUtcLogTimestampPlatform(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis.coerceAtLeast(0L)).atOffset(ZoneOffset.UTC).format(LOG_TIMESTAMP_FORMATTER)

fun formatUtcIso8601Platform(epochSeconds: Long): String {
    val clamped = epochSeconds.coerceIn(0L, Instant.MAX.epochSecond)
    return Instant.ofEpochSecond(clamped).atOffset(ZoneOffset.UTC).format(ISO_8601_FORMATTER)
}

fun formatUtcCliClockPlatform(epochSeconds: Long): String {
    val utc = Instant.ofEpochSecond(epochSeconds).atOffset(ZoneOffset.UTC)
    val hour = utc.hour.toString().padStart(2, '0')
    val minute = utc.minute.toString().padStart(2, '0')
    return "$hour:$minute - ${utc.dayOfMonth}/${utc.monthValue}/${utc.year} UTC"
}

fun parseUtcCliClockEpochSeconds(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long? = try {
    LocalDateTime.of(year, month, day, hour, minute).toEpochSecond(ZoneOffset.UTC)
} catch (_: DateTimeException) {
    null
}
