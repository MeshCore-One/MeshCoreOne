package one.meshcore.quickreplies.ui

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import one.meshcore.battery.BatteryDisplay
import one.meshcore.battery.OCVPreset
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.isAuthorized
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.Uuid
import one.meshcore.quickreplies.QuickReplyContext
import one.meshcore.quickreplies.QuickReplyEnvironment
import one.meshcore.quickreplies.QuickReplySegment
import one.meshcore.quickreplies.QuickReplyTemplateKind
import one.meshcore.quickreplies.QuickReplyToken
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

@StringRes
fun QuickReplyToken.displayNameRes(): Int = when (this) {
    QuickReplyToken.PATH -> R.string.settings_quick_replies_token_path
    QuickReplyToken.SENDER -> R.string.settings_quick_replies_token_sender
    QuickReplyToken.HOPS -> R.string.settings_quick_replies_token_hops
    QuickReplyToken.SNR -> R.string.settings_quick_replies_token_snr
    QuickReplyToken.RSSI -> R.string.settings_quick_replies_token_rssi
    QuickReplyToken.LAST_HOP -> R.string.settings_quick_replies_token_last_hop
    QuickReplyToken.LAST_HOP_NAME -> R.string.settings_quick_replies_token_last_hop_name
    QuickReplyToken.FIRST_HOP -> R.string.settings_quick_replies_token_first_hop
    QuickReplyToken.FIRST_HOP_NAME -> R.string.settings_quick_replies_token_first_hop_name
    QuickReplyToken.MSG_TIME -> R.string.settings_quick_replies_token_msg_time
    QuickReplyToken.ARRIVALS -> R.string.settings_quick_replies_token_arrivals
    QuickReplyToken.TIME -> R.string.settings_quick_replies_token_time
    QuickReplyToken.UTC -> R.string.settings_quick_replies_token_utc
    QuickReplyToken.DATE -> R.string.settings_quick_replies_token_date
    QuickReplyToken.BATTERY -> R.string.settings_quick_replies_token_battery
    QuickReplyToken.VOLTAGE -> R.string.settings_quick_replies_token_voltage
    QuickReplyToken.REGION -> R.string.settings_quick_replies_token_region
    QuickReplyToken.GRID -> R.string.settings_quick_replies_token_grid
    QuickReplyToken.COORDS -> R.string.settings_quick_replies_token_coords
    QuickReplyToken.ALTITUDE -> R.string.settings_quick_replies_token_altitude
}

@androidx.compose.runtime.Immutable
data class QuickReplyStripItem(val id: Uuid, val text: String)

object QuickReplyDisplay {
    private const val SAMPLE_LATITUDE = 37.7749
    private const val SAMPLE_LONGITUDE = -122.4194
    private const val SAMPLE_ALTITUDE_METERS = 420.0
    private const val SAMPLE_SNR = 8.5
    private const val SAMPLE_RSSI = -94
    private const val SAMPLE_ARRIVAL_COUNT = 3
    private const val SAMPLE_BATTERY_PERCENT = 84
    private const val SAMPLE_BATTERY_VOLTAGE = 4.05
    private const val SAMPLE_YEAR = 2026
    private const val SAMPLE_MONTH = 6
    private const val SAMPLE_DAY = 15
    private const val SAMPLE_HOUR = 14
    private const val SAMPLE_NOW_MINUTE = 30
    private const val SAMPLE_RECEIVED_MINUTE = 28
    private const val MILLIVOLTS_PER_VOLT = 1000.0

    private val sampleNow: Instant
        get() = ZonedDateTime.of(
            SAMPLE_YEAR,
            SAMPLE_MONTH,
            SAMPLE_DAY,
            SAMPLE_HOUR,
            SAMPLE_NOW_MINUTE,
            0,
            0,
            ZoneId.systemDefault(),
        ).toInstant()

    private val sampleReceivedAt: Instant
        get() = ZonedDateTime.of(
            SAMPLE_YEAR,
            SAMPLE_MONTH,
            SAMPLE_DAY,
            SAMPLE_HOUR,
            SAMPLE_RECEIVED_MINUTE,
            0,
            0,
            ZoneId.systemDefault(),
        ).toInstant()

    fun sampleContext(kind: QuickReplyTemplateKind): QuickReplyContext = when (kind) {
        QuickReplyTemplateKind.QUICK_MESSAGE -> QuickReplyContext.standalone(
            QuickReplyEnvironment(
                hasConnectedRadio = true,
                batteryPercent = SAMPLE_BATTERY_PERCENT,
                batteryVoltage = SAMPLE_BATTERY_VOLTAGE,
                region = "#us-west",
                latitude = SAMPLE_LATITUDE,
                longitude = SAMPLE_LONGITUDE,
                altitudeMeters = SAMPLE_ALTITUDE_METERS,
                now = sampleNow,
            ),
        )
        QuickReplyTemplateKind.MESSAGE_REPLY -> QuickReplyContext(
            hasMessageContext = true,
            senderName = "Alex",
            pathHops = listOf("2B", "2E", "8B", "A2"),
            isZeroHop = false,
            isPathUnavailable = false,
            snr = SAMPLE_SNR,
            rssi = SAMPLE_RSSI,
            messageReceivedAt = sampleReceivedAt,
            arrivalCount = SAMPLE_ARRIVAL_COUNT,
            firstHopName = "Ridge",
            lastHopName = "Summit",
            environment = QuickReplyEnvironment(
                hasConnectedRadio = true,
                batteryPercent = SAMPLE_BATTERY_PERCENT,
                batteryVoltage = SAMPLE_BATTERY_VOLTAGE,
                region = "#us-west",
                latitude = SAMPLE_LATITUDE,
                longitude = SAMPLE_LONGITUDE,
                altitudeMeters = SAMPLE_ALTITUDE_METERS,
                now = sampleNow,
            ),
        )
    }

    fun tokenGroups(kind: QuickReplyTemplateKind): List<List<QuickReplyToken>> {
        val timeGroup = listOf(QuickReplyToken.TIME, QuickReplyToken.UTC, QuickReplyToken.DATE)
        val radioGroup = listOf(QuickReplyToken.BATTERY, QuickReplyToken.VOLTAGE, QuickReplyToken.REGION)
        val locationGroup = listOf(QuickReplyToken.GRID, QuickReplyToken.COORDS, QuickReplyToken.ALTITUDE)
        return when (kind) {
            QuickReplyTemplateKind.QUICK_MESSAGE -> listOf(timeGroup, radioGroup, locationGroup)
            QuickReplyTemplateKind.MESSAGE_REPLY -> {
                val messageGroup = listOf(
                    QuickReplyToken.PATH,
                    QuickReplyToken.SENDER,
                    QuickReplyToken.HOPS,
                    QuickReplyToken.SNR,
                    QuickReplyToken.RSSI,
                    QuickReplyToken.LAST_HOP,
                    QuickReplyToken.LAST_HOP_NAME,
                    QuickReplyToken.FIRST_HOP,
                    QuickReplyToken.FIRST_HOP_NAME,
                    QuickReplyToken.MSG_TIME,
                    QuickReplyToken.ARRIVALS,
                )
                listOf(messageGroup, timeGroup, radioGroup, locationGroup)
            }
        }
    }

    @StringRes
    fun unavailableReasonRes(
        missingToken: QuickReplyToken?,
        hasConnectedRadio: Boolean,
        isRequestingLocation: Boolean,
    ): Int = when (missingToken) {
        QuickReplyToken.BATTERY, QuickReplyToken.VOLTAGE ->
            if (hasConnectedRadio) {
                R.string.chats_quick_reply_unavailable_battery
            } else {
                R.string.chats_quick_reply_unavailable_radio_not_connected
            }
        QuickReplyToken.REGION ->
            if (hasConnectedRadio) {
                R.string.chats_quick_reply_unavailable_region
            } else {
                R.string.chats_quick_reply_unavailable_radio_not_connected
            }
        QuickReplyToken.GRID, QuickReplyToken.COORDS ->
            if (isRequestingLocation) {
                R.string.chats_quick_reply_unavailable_waiting_for_location
            } else {
                R.string.chats_quick_reply_unavailable_location
            }
        QuickReplyToken.ALTITUDE ->
            if (isRequestingLocation) {
                R.string.chats_quick_reply_unavailable_waiting_for_location
            } else {
                R.string.chats_quick_reply_unavailable_altitude
            }
        QuickReplyToken.PATH,
        QuickReplyToken.SENDER,
        QuickReplyToken.HOPS,
        QuickReplyToken.SNR,
        QuickReplyToken.RSSI,
        QuickReplyToken.LAST_HOP,
        QuickReplyToken.LAST_HOP_NAME,
        QuickReplyToken.FIRST_HOP,
        QuickReplyToken.FIRST_HOP_NAME,
        QuickReplyToken.MSG_TIME,
        QuickReplyToken.ARRIVALS,
        QuickReplyToken.TIME,
        QuickReplyToken.UTC,
        QuickReplyToken.DATE,
        null,
        -> R.string.chats_quick_reply_unavailable_replies_only
    }

    @Composable
    fun annotatedTemplate(
        segments: List<QuickReplySegment>,
        tokenForeground: Color = MaterialTheme.colorScheme.onSecondaryContainer,
        tokenBackground: Color = MaterialTheme.colorScheme.secondaryContainer,
    ): AnnotatedString {
        val labels = segments.mapNotNull { (it as? QuickReplySegment.Token)?.value }
            .distinct()
            .associateWith { stringResource(it.displayNameRes()) }
        return buildAnnotatedString {
            for (segment in segments) {
                when (segment) {
                    is QuickReplySegment.Text -> append(segment.value)
                    is QuickReplySegment.Token -> {
                        val start = length
                        append(" ${labels[segment.value].orEmpty()} ")
                        addStyle(
                            style = SpanStyle(
                                color = tokenForeground,
                                background = tokenBackground,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            start = start,
                            end = length,
                        )
                    }
                }
            }
        }
    }

    fun buildStandaloneContext(
        isRadioConnected: Boolean,
        battery: BatteryInfo?,
        batteryOcvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
        effectiveRegionName: String?,
        nodeCoordinate: LatLng?,
        locationService: LocationService?,
        requiredTokens: Set<QuickReplyToken>,
        now: Instant = Instant.now(),
    ): QuickReplyContext {
        val radio = resolveRadioSnapshot(isRadioConnected, battery, batteryOcvArray, requiredTokens)
        val location = resolveLocationSnapshot(nodeCoordinate, locationService, requiredTokens)
        val region = if (QuickReplyToken.REGION in requiredTokens) {
            effectiveRegionName?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return QuickReplyContext.standalone(
            QuickReplyEnvironment(
                hasConnectedRadio = radio.hasConnectedRadio,
                batteryPercent = radio.batteryPercent,
                batteryVoltage = radio.batteryVoltage,
                region = region,
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = location.altitudeMeters,
                now = now,
            ),
        )
    }

    data class RadioSnapshot(val hasConnectedRadio: Boolean, val batteryPercent: Int?, val batteryVoltage: Double?)

    data class LocationSnapshot(val latitude: Double?, val longitude: Double?, val altitudeMeters: Double?)

    fun resolveRadioSnapshot(
        isRadioConnected: Boolean,
        battery: BatteryInfo?,
        batteryOcvArray: List<Int>,
        requiredTokens: Set<QuickReplyToken>,
    ): RadioSnapshot {
        val needsBattery = QuickReplyToken.BATTERY in requiredTokens || QuickReplyToken.VOLTAGE in requiredTokens
        var percent: Int? = null
        var voltage: Double? = null
        val hasBatteryReading = battery != null && BatteryDisplay.isBatteryPresent(battery)
        if (isRadioConnected && needsBattery && hasBatteryReading) {
            percent = BatteryDisplay.percent(battery, batteryOcvArray)
            voltage = battery.level.coerceAtLeast(0) / MILLIVOLTS_PER_VOLT
        }
        return RadioSnapshot(
            hasConnectedRadio = isRadioConnected,
            batteryPercent = percent,
            batteryVoltage = voltage,
        )
    }

    fun resolveLocationSnapshot(
        nodeCoordinate: LatLng?,
        locationService: LocationService?,
        requiredTokens: Set<QuickReplyToken>,
    ): LocationSnapshot {
        val needsCoordinate = QuickReplyToken.GRID in requiredTokens || QuickReplyToken.COORDS in requiredTokens
        val needsAltitude = QuickReplyToken.ALTITUDE in requiredTokens
        if (!needsCoordinate && !needsAltitude) {
            return LocationSnapshot(null, null, null)
        }
        val phoneFix = if (locationService != null && locationService.isAuthorized) {
            locationService.currentLocation.value
        } else {
            null
        }
        var latitude: Double? = null
        var longitude: Double? = null
        if (needsCoordinate) {
            val coord = phoneFix ?: nodeCoordinate
            if (coord != null) {
                latitude = coord.latitude
                longitude = coord.longitude
            }
        }
        val altitude = if (needsAltitude && locationService != null && locationService.isAuthorized) {
            locationService.currentAltitudeMeters.value?.takeIf { it.isFinite() }
        } else {
            null
        }
        return LocationSnapshot(
            latitude = latitude,
            longitude = longitude,
            altitudeMeters = altitude,
        )
    }
}

fun initialQuickReplyTextFieldValue(text: String): TextFieldValue = TextFieldValue(
    text = text,
    selection = TextRange(text.length),
)

fun sanitizeQuickReplyTextFieldValue(value: TextFieldValue): TextFieldValue {
    val text = value.text
    val normalizedSelection = if (value.selection.collapsed) {
        TextRange(snapBoundary(text, value.selection.min, snapForward = false))
    } else {
        val safeStart = snapBoundary(text, value.selection.min, snapForward = false)
        val safeEnd = snapBoundary(text, value.selection.max, snapForward = true)
        if (value.selection.reversed) {
            TextRange(safeEnd, safeStart)
        } else {
            TextRange(safeStart, safeEnd)
        }
    }
    val normalizedComposition = value.composition?.let { comp ->
        val compStart = snapBoundary(text, comp.min, snapForward = false)
        val compEnd = snapBoundary(text, comp.max, snapForward = true)
        if (compStart < compEnd) TextRange(compStart, compEnd) else null
    }
    return value.copy(
        selection = normalizedSelection,
        composition = normalizedComposition,
    )
}

fun insertQuickReplyToken(current: TextFieldValue, placeholder: String): TextFieldValue {
    val text = current.text
    val safeStart = snapBoundary(text, current.selection.min, snapForward = false)
    val safeEnd = if (current.selection.collapsed) {
        safeStart
    } else {
        snapBoundary(text, current.selection.max, snapForward = true).coerceAtLeast(safeStart)
    }
    val updatedText = buildString(text.length - (safeEnd - safeStart) + placeholder.length) {
        append(text, 0, safeStart)
        append(placeholder)
        append(text, safeEnd, text.length)
    }
    val caretOffset = safeStart + placeholder.length
    return TextFieldValue(
        text = updatedText,
        selection = TextRange(caretOffset),
        composition = null,
    )
}

private fun snapBoundary(text: String, rawOffset: Int, snapForward: Boolean): Int {
    val clamped = rawOffset.coerceIn(0, text.length)
    if (clamped == 0 || clamped == text.length) return clamped
    val prev = text[clamped - 1]
    val curr = text[clamped]
    return if (Character.isHighSurrogate(prev) && Character.isLowSurrogate(curr)) {
        if (snapForward) clamped + 1 else clamped - 1
    } else {
        clamped
    }
}
