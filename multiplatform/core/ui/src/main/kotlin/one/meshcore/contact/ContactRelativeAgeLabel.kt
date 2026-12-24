package one.meshcore.contact

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.chatMonthDayLabel
import one.meshcore.core.resources.R
import one.meshcore.ui.formatTemplate

@StringRes fun relativeAgeResource(age: RelativeAge): Int? = when (age) {
    RelativeAge.Now -> R.string.chats_timestamp_now
    is RelativeAge.Minutes -> R.string.android_relative_age_minutes
    is RelativeAge.Hours -> R.string.android_relative_age_hours
    is RelativeAge.Days -> R.string.android_relative_age_days
    RelativeAge.OlderThanAWeek -> null
}

fun relativeAgeCount(age: RelativeAge): Long? = when (age) {
    RelativeAge.Now, RelativeAge.OlderThanAWeek -> null
    is RelativeAge.Minutes -> age.count
    is RelativeAge.Hours -> age.count
    is RelativeAge.Days -> age.count
}

@Composable
fun relativeAgeLabel(timestampSeconds: Long, nowSeconds: Long): String {
    val age = relativeAge(timestampSeconds, nowSeconds)
    return if (age is RelativeAge.OlderThanAWeek) {
        chatMonthDayLabel(timestampSeconds, formatter = LocalTimestampFormatter.current)
    } else {
        val template = stringResource(requireNotNull(relativeAgeResource(age)))
        relativeAgeCount(age)?.let { formatTemplate(template, listOf(it)) } ?: template
    }
}
