package one.meshcore.chat.ui

fun Double.toTimestampEpochSecondOrNull(): Long? =
    takeIf { it.isFinite() && it >= MIN_TIMESTAMP_EPOCH_SECOND && it < MAX_TIMESTAMP_EPOCH_SECOND_EXCLUSIVE }
        ?.toLong()

private val MIN_TIMESTAMP_EPOCH_SECOND = Long.MIN_VALUE.toDouble()
private val MAX_TIMESTAMP_EPOCH_SECOND_EXCLUSIVE = Long.MAX_VALUE.toDouble()

interface TimestampFormatter {
    val unavailable: String

    fun clock(epochSeconds: Long): String?
    fun clockWithSeconds(epochSeconds: Long): String?
    fun date(epochSeconds: Long): String?
    fun monthDay(epochSeconds: Long): String?
    fun monthDayClock(epochSeconds: Long): String?
    fun localEpochDay(epochSeconds: Long): Long?
}
