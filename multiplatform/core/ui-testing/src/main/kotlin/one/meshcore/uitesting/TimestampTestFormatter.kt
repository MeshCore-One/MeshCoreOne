package one.meshcore.uitesting

import one.meshcore.chat.ui.TimestampFormatter
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import java.time.ZoneId
import java.util.Locale

val timestampTestFormatter: TimestampFormatter =
    JvmTimestampFormatter(Locale.UK, ZoneId.of("UTC"), "Unavailable")
