package one.meshcore.chat.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.icu.text.DateFormat
import android.icu.util.TimeZone
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import one.meshcore.chat.pathdetail.MessagePathArrival
import one.meshcore.chat.pathdetail.MessagePathDisplay
import one.meshcore.chat.pathdetail.arrivalCapsuleTitle
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.chat.translation.MessageTranslationPhase
import one.meshcore.core.resources.R
import one.meshcore.map.SnrQuality
import one.meshcore.model.Uuid
import one.meshcore.theme.AppTheme
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.EmptyMessageColumn
import one.meshcore.ui.findLifecycleOwner
import one.meshcore.ui.icons.AppIcons
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

fun chatClockLabel(epochSeconds: Double, formatter: TimestampFormatter): String =
    epochSeconds.toTimestampEpochSecondOrNull()?.let(formatter::clock) ?: formatter.unavailable

fun chatClockLabel(epochSeconds: Long, formatter: TimestampFormatter): String =
    formatter.clock(epochSeconds) ?: formatter.unavailable

@OptIn(ExperimentalTime::class)
fun chatDayLabel(
    epochSeconds: Double,
    formatter: TimestampFormatter,
    nowSeconds: Long = Clock.System.now().epochSeconds,
): ChatDayLabel {
    val seconds = epochSeconds.toTimestampEpochSecondOrNull()
    val day = seconds?.let(formatter::localEpochDay)
    val absolute = seconds?.let(formatter::date)
    val today = formatter.localEpochDay(nowSeconds)
    val kind = when {
        day == null || today == null || absolute == null -> ChatDayLabel.Kind.OTHER
        day == today -> ChatDayLabel.Kind.TODAY
        day == today - PREVIOUS_CALENDAR_DAY -> ChatDayLabel.Kind.YESTERDAY
        else -> ChatDayLabel.Kind.OTHER
    }
    return ChatDayLabel(kind, absolute?.takeIf { day != null } ?: formatter.unavailable)
}

data class ChatDayLabel(val kind: Kind, val absolute: String) {
    enum class Kind { TODAY, YESTERDAY, OTHER }
}

sealed class ConversationListTime {
    data class Clock(val text: String) : ConversationListTime()
    data object Yesterday : ConversationListTime()
    data class MonthDay(val text: String) : ConversationListTime()
}

fun conversationListTime(epochSeconds: Double, nowSeconds: Long, formatter: TimestampFormatter): ConversationListTime {
    val seconds = epochSeconds.toTimestampEpochSecondOrNull()
        ?: return ConversationListTime.MonthDay(formatter.unavailable)
    return conversationListTime(seconds, nowSeconds, formatter)
}

fun conversationListTime(epochSeconds: Long, nowSeconds: Long, formatter: TimestampFormatter): ConversationListTime {
    val day = formatter.localEpochDay(epochSeconds)
    val today = formatter.localEpochDay(nowSeconds)
    return when {
        day == null -> ConversationListTime.MonthDay(formatter.unavailable)
        today == null -> ConversationListTime.MonthDay(chatMonthDayLabel(epochSeconds, formatter))
        day == today -> formatter.clock(epochSeconds)?.let { ConversationListTime.Clock(it) }
            ?: ConversationListTime.MonthDay(formatter.unavailable)
        day == today - PREVIOUS_CALENDAR_DAY -> ConversationListTime.Yesterday
        else -> ConversationListTime.MonthDay(chatMonthDayLabel(epochSeconds, formatter))
    }
}

fun chatMonthDayLabel(epochSeconds: Long, formatter: TimestampFormatter): String =
    formatter.monthDay(epochSeconds) ?: formatter.unavailable

fun chatMonthDayLabel(epochSeconds: Double, formatter: TimestampFormatter): String =
    epochSeconds.toTimestampEpochSecondOrNull()?.let(formatter::monthDay) ?: formatter.unavailable

fun chartLocalEpochDay(epochSeconds: Long, formatter: TimestampFormatter): Long? = formatter.localEpochDay(epochSeconds)

fun chartLocalEpochDay(epochSeconds: Double, formatter: TimestampFormatter): Long? =
    epochSeconds.toTimestampEpochSecondOrNull()?.let(formatter::localEpochDay)

fun chatMonthDayClockLabel(epochSeconds: Long, formatter: TimestampFormatter): String =
    formatter.monthDayClock(epochSeconds) ?: formatter.unavailable

@Composable
fun rememberTimestampFormatter(): TimestampFormatter {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val lifecycleOwner = context.findLifecycleOwner()
    return rememberAndroidTimestampFormatter(
        context,
        lifecycleOwner,
        configuration,
        readSettings = ::readTimestampSettings,
        subscribe = ::subscribeTimestampSettings,
        unavailableLabel = stringResource(R.string.android_timestamp_unavailable),
    )
}

@Composable
internal fun rememberAndroidTimestampFormatter(
    context: Context,
    lifecycleOwner: LifecycleOwner?,
    configuration: Configuration,
    readSettings: (Context) -> TimestampSettings,
    subscribe: (Context, LifecycleOwner?, () -> Unit) -> (() -> Unit),
    unavailableLabel: String,
): TimestampFormatter {
    var revision by remember { mutableIntStateOf(0) }
    val refresh by rememberUpdatedState { revision += 1 }
    DisposableEffect(context, lifecycleOwner, subscribe) {
        val unsubscribe = subscribe(context, lifecycleOwner, refresh)
        onDispose { unsubscribe() }
    }
    val settings = remember(context, configuration, revision, readSettings) { readSettings(context) }
    return remember(settings, unavailableLabel) {
        AndroidTimestampFormatter(settings.locale, settings.is24Hour, settings.zone, unavailableLabel)
    }
}

internal fun readTimestampSettings(context: Context): TimestampSettings = TimestampSettings(
    context.resources.configuration.locales[0],
    android.text.format.DateFormat.is24HourFormat(context),
    ZoneId.systemDefault(),
)

internal fun subscribeTimestampSettings(
    context: Context,
    lifecycleOwner: LifecycleOwner?,
    refresh: () -> Unit,
): () -> Unit {
    val callbacks = TimestampSettingsCallbacks(refresh)
    val resolver = context.contentResolver
    resolver.registerContentObserver(callbacks.settingUri, false, callbacks.observer)
    val receiver = callbacks.receiver
    val filter = callbacks.timezoneFilter
    val receiverFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.RECEIVER_NOT_EXPORTED
    } else {
        ContextCompat.RECEIVER_EXPORTED
    }
    ContextCompat.registerReceiver(context, receiver, filter, receiverFlags)
    val resumeObserver = callbacks.resumeObserver
    lifecycleOwner?.lifecycle?.addObserver(resumeObserver)
    return {
        resolver.unregisterContentObserver(callbacks.observer)
        runCatching { context.unregisterReceiver(receiver) }
        lifecycleOwner?.lifecycle?.removeObserver(resumeObserver)
    }
}

internal data class TimestampSettings(val locale: Locale, val is24Hour: Boolean, val zone: ZoneId)

internal class TimestampSettingsCallbacks(refresh: () -> Unit) {
    val settingUri: Uri = Settings.System.getUriFor(Settings.System.TIME_12_24)
    val timezoneFilter = IntentFilter(Intent.ACTION_TIMEZONE_CHANGED)
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
        override fun onChange(selfChange: Boolean, uri: Uri?) = refresh()
    }
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = refresh()
    }
    val resumeObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) refresh()
    }
}

private const val PREVIOUS_CALENDAR_DAY = 1L

enum class MessageDetailClock {
    SHORT,
    WITH_SECONDS,
}

fun formatMessageDetailDateTime(
    epochSeconds: Double,
    formatter: TimestampFormatter,
    clock: MessageDetailClock = MessageDetailClock.SHORT,
): String {
    val epoch = epochSeconds.toTimestampEpochSecondOrNull() ?: return formatter.unavailable
    val date = formatter.date(epoch) ?: return formatter.unavailable
    val time = when (clock) {
        MessageDetailClock.SHORT -> formatter.clock(epoch)
        MessageDetailClock.WITH_SECONDS -> formatter.clockWithSeconds(epoch)
    }
    return if (time == null) formatter.unavailable else "$date, $time"
}

@Composable
fun MessagePathArrivalCapsules(
    arrivals: List<ArrivalPathDisplay>,
    selectedID: Uuid?,
    onSelect: (Uuid) -> Unit,
    modifier: Modifier = Modifier,
    showsHopCount: Boolean = true,
) {
    if (arrivals.size < 2) return
    val firstReceivedAt = arrivals.first().arrival.receivedAt
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        arrivals.forEach { item ->
            val arrival = item.arrival
            val hopCount = if (showsHopCount) arrival.hopCount else null
            val hopLabel = hopCount?.let {
                pluralStringResource(R.plurals.android_chats_repeats_hop, it, it)
            }.orEmpty()
            val snrText = arrival.snr?.let {
                "${formatSnrDb(it)} ${stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit)}"
            }
            val title = arrivalCapsuleTitle(
                hopCount = hopCount,
                snrText = snrText,
                singularHop = hopLabel,
                pluralHop = hopLabel,
                unavailable = stringResource(R.string.chats_path_unavailable_title),
            )
            val subtitle: String
            val spoken: String
            if (arrival.id == arrivals.first().arrival.id) {
                subtitle = stringResource(R.string.chats_path_arrival_first)
                spoken = "$title, $subtitle"
            } else {
                val offset = "${maxOf(0, (arrival.receivedAt - firstReceivedAt).toInt())}s"
                subtitle = stringResource(R.string.chats_path_arrival_offset, offset)
                spoken = stringResource(R.string.chats_path_arrival_offset_accessibility, title, offset)
            }
            FilterChip(
                selected = arrival.id == selectedID,
                onClick = { onSelect(arrival.id) },
                modifier = Modifier.semantics { contentDescription = spoken },
                label = {
                    Column {
                        Text(title)
                        Text(subtitle, style = MaterialTheme.typography.labelSmall)
                    }
                },
            )
        }
    }
}

@Immutable
data class MessagePathPresentation(
    val initialDisplay: MessagePathDisplay,
    val arrivals: List<ArrivalPathDisplay>,
    val initialSelectionID: Uuid? = null,
    val extrasLoadFailed: Boolean = false,
) {
    fun displayFor(arrivalID: Uuid?): MessagePathDisplay =
        arrivals.firstOrNull { it.arrival.id == arrivalID }?.display ?: initialDisplay
}

@Immutable
data class ArrivalPathDisplay(val arrival: MessagePathArrival, val display: MessagePathDisplay)

@Composable
fun snrQualityLabel(quality: SnrQuality): String = when (quality) {
    SnrQuality.EXCELLENT -> stringResource(R.string.chats_signal_excellent)
    SnrQuality.GOOD -> stringResource(R.string.chats_signal_good)
    SnrQuality.FAIR -> stringResource(R.string.chats_signal_fair)
    SnrQuality.POOR -> stringResource(R.string.chats_signal_poor)
    SnrQuality.UNKNOWN -> stringResource(R.string.chats_path_hop_signal_unknown)
}

@Composable
fun ThreadErrorDialog(
    message: String,
    onDismiss: () -> Unit,
    dialogTitle: String? = null,
    onRetry: (() -> Unit)? = null,
) {
    val title = dialogTitle ?: stringResource(R.string.settings_alert_error_title)
    if (onRetry == null) {
        AcknowledgedAlertDialog(
            title = title,
            message = message,
            confirmLabel = stringResource(R.string.chats_common_ok),
            onDismiss = onDismiss,
        )
        return
    }
    ConfirmAlertDialog(
        title = title,
        message = message,
        confirmLabel = stringResource(R.string.localizable_common_try_again),
        dismissLabel = stringResource(R.string.chats_common_ok),
        onConfirm = {
            onDismiss()
            onRetry()
        },
        onDismiss = onDismiss,
    )
}

val LocalTimestampFormatter = compositionLocalOf<TimestampFormatter> {
    error("TimestampFormatting is required at the composition root")
}

@Composable
fun TimestampFormatting(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalTimestampFormatter provides rememberTimestampFormatter(), content = content)
}

internal class AndroidTimestampFormatter(
    locale: Locale,
    is24Hour: Boolean,
    private val zone: ZoneId,
    override val unavailable: String,
) : TimestampFormatter {
    private val clockSkeleton = if (is24Hour) CLOCK_24 else CLOCK_12
    private val secondsSkeleton = if (is24Hour) SECONDS_24 else SECONDS_12
    private val clock = skeleton(clockSkeleton, locale)
    private val secondsClock = skeleton(secondsSkeleton, locale)
    private val date = DateFormat.getDateInstance(DateFormat.MEDIUM, locale).inZone()
    private val monthDay = skeleton(MONTH_DAY, locale)
    private val monthDayClock = skeleton(MONTH_DAY + clockSkeleton, locale)

    override fun clock(epochSeconds: Long): String? = format(epochSeconds, clock)
    override fun clockWithSeconds(epochSeconds: Long): String? = format(epochSeconds, secondsClock)
    override fun date(epochSeconds: Long): String? = format(epochSeconds, date)
    override fun monthDay(epochSeconds: Long): String? = format(epochSeconds, monthDay)
    override fun monthDayClock(epochSeconds: Long): String? = format(epochSeconds, monthDayClock)

    override fun localEpochDay(epochSeconds: Long): Long? = synchronized(date) {
        try {
            val instant = Instant.ofEpochSecond(epochSeconds)
            date.calendar.time = Date.from(instant)
            instant.atZone(zone).toLocalDate().toEpochDay()
        } catch (_: DateTimeException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun skeleton(fields: String, locale: Locale): DateFormat =
        DateFormat.getInstanceForSkeleton(fields, locale).inZone()

    private fun DateFormat.inZone(): DateFormat = apply {
        timeZone = TimeZone.getTimeZone(zone.id)
        setCalendarLenient(false)
    }

    private fun format(epochSeconds: Long, formatter: DateFormat): String? = synchronized(formatter) {
        try {
            formatter.format(Date.from(Instant.ofEpochSecond(epochSeconds)))
        } catch (_: DateTimeException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

private const val CLOCK_24 = "Hm"
private const val CLOCK_12 = "hm"
private const val SECONDS_24 = "Hms"
private const val SECONDS_12 = "hms"
private const val MONTH_DAY = "MMMd"

private val BUBBLE_TRANSLATE_ICON_SIZE = 14.dp
private val BUBBLE_TRANSLATE_ICON_GAP = 4.dp

@Composable
fun BubbleTranslationControl(phase: MessageTranslationPhase, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val label = when (phase) {
        MessageTranslationPhase.Offer -> stringResource(R.string.chats_message_action_translate)
    }
    val tint = MaterialTheme.colorScheme.primary
    Row(
        modifier = modifier.clickable(onClick = onTap),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BUBBLE_TRANSLATE_ICON_GAP),
    ) {
        Icon(
            painter = painterResource(AppIcons.Translate),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(BUBBLE_TRANSLATE_ICON_SIZE),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
        )
    }
}

@Composable
fun ChatDetailEmptyPane(title: String, description: String, @DrawableRes icon: Int, modifier: Modifier = Modifier) {
    EmptyMessageColumn(
        title = title,
        icon = icon,
        description = description,
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    )
}

object ChatKeyboardLift {
    fun resolvedLift(current: Float, proposed: Float, isInteractivePopActive: Boolean): Float {
        if (isInteractivePopActive && proposed < current) return current
        return proposed
    }

    class LayoutNotifications(initialLift: Int, private val requestLayout: () -> Unit) {
        private var notifiedLift = initialLift

        fun onPlaced(lift: Int) {
            if (lift == notifiedLift) return
            notifiedLift = lift
            requestLayout()
        }
    }
}

fun navigationInsetOutsideIme(imeBottom: Int, navigationBottom: Int): Int = if (imeBottom > 0) 0 else navigationBottom

fun imeLiftInsideNavigationBounds(imeBottom: Int, navigationBottom: Int): Int =
    (imeBottom - navigationBottom).coerceAtLeast(0)

@DrawableRes
fun mentionPickerEmptyIcon(isSelfMention: Boolean): Int =
    if (isSelfMention) AppIcons.AccountCircle else AppIcons.PersonOff

val SEND_DM_NO_MATCHES_ICON: Int get() = mentionPickerEmptyIcon(isSelfMention = false)

fun chatReplyMentionName(
    isChannel: Boolean,
    senderNodeName: String?,
    contactName: String?,
    unknownLabel: String,
): String = if (isChannel) {
    senderNodeName?.takeIf { it.isNotEmpty() } ?: unknownLabel
} else {
    contactName?.takeIf { it.isNotEmpty() } ?: unknownLabel
}

fun chatReplyText(mentionName: String, messageText: String, currentDraft: String, replyWithQuote: Boolean): String =
    if (replyWithQuote) {
        MentionUtilities.buildReplyText(mentionName, messageText)
    } else {
        MentionUtilities.appendMention(mentionName, currentDraft)
    }

@Immutable
data class ChatSpanPalette(
    val outgoing: Boolean,
    val theme: AppTheme,
    val useDark: Boolean,
    val highContrast: Boolean,
    val baseColor: Color,
)

fun conversationTimestampText(stamp: ConversationListTime, yesterday: String): String = when (stamp) {
    is ConversationListTime.Clock -> stamp.text
    ConversationListTime.Yesterday -> yesterday
    is ConversationListTime.MonthDay -> stamp.text
}

@Composable
fun conversationTimestampLabel(epochSeconds: Double, nowSeconds: Long): String = conversationTimestampText(
    conversationListTime(epochSeconds, nowSeconds, formatter = LocalTimestampFormatter.current),
    stringResource(R.string.android_chats_timestamp_yesterday),
)

@Composable
fun conversationTimestampLabel(epochSeconds: Long, nowSeconds: Long): String = conversationTimestampText(
    conversationListTime(epochSeconds, nowSeconds, formatter = LocalTimestampFormatter.current),
    stringResource(R.string.android_chats_timestamp_yesterday),
)
