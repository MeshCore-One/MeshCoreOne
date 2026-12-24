@file:Suppress("MatchingDeclarationName")

package one.meshcore.chat.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.isAuthorized
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.quickreplies.QuickRepliesState
import one.meshcore.quickreplies.QuickReplyContext
import one.meshcore.quickreplies.QuickReplyEnvironment
import one.meshcore.quickreplies.QuickReplyResolver
import one.meshcore.quickreplies.QuickReplyRouting
import one.meshcore.quickreplies.ui.ActionsQuickReplySection
import one.meshcore.quickreplies.ui.QuickReplyDisplay
import one.meshcore.quickreplies.ui.QuickReplyStripItem
import one.meshcore.ui.menu.McActionSheetDivider
import one.meshcore.ui.rememberAccessibilityAnnouncer
import java.time.Instant

internal data class QuickReplyOverlayEnvironmentInputs(
    val isRadioConnected: Boolean,
    val battery: BatteryInfo?,
    val batteryOcvArray: List<Int>,
    val regionName: String?,
    val nodeCoordinate: () -> LatLng?,
    val locationService: LocationService?,
)

@Composable
internal fun QuickReplyOverlayStrip(
    quickRepliesState: QuickRepliesState,
    routing: QuickReplyRouting,
    environmentInputs: QuickReplyOverlayEnvironmentInputs,
    selectedArrivalIndex: Int?,
    onSelect: (String) -> Unit,
    onCustomize: () -> Unit,
) {
    val locationService = environmentInputs.locationService
    val phoneLocation by (locationService?.currentLocation ?: idleQuickReplyLocation).collectAsStateWithLifecycle()
    val phoneAltitude by (locationService?.currentAltitudeMeters ?: idleQuickReplyAltitude)
        .collectAsStateWithLifecycle()
    val requiredTokens = quickRepliesState.messageReplyTokens
    val shouldRequestLocation = requiredTokens.any { it.requiresLocation } &&
        locationService?.isAuthorized == true &&
        phoneLocation == null
    LaunchedEffect(shouldRequestLocation, locationService) {
        if (shouldRequestLocation) {
            locationService?.requestLocation()
        }
    }
    val needsClock = requiredTokens.any { it.usesCurrentTime }
    val minuteTick by produceState(initialValue = Instant.now(), needsClock) {
        value = Instant.now()
        if (needsClock) {
            while (true) {
                val nowMs = System.currentTimeMillis()
                val sleepMs = QUICK_REPLY_MINUTE_MILLIS - (nowMs % QUICK_REPLY_MINUTE_MILLIS)
                delay(sleepMs.coerceAtLeast(1L))
                value = Instant.now()
            }
        }
    }
    val announcer = rememberAccessibilityAnnouncer()
    val insertedAnnouncement = stringResource(R.string.chats_quick_reply_inserted_announcement)
    val context = remember(
        routing,
        environmentInputs,
        requiredTokens,
        phoneLocation,
        phoneAltitude,
        minuteTick,
    ) {
        val radio = QuickReplyDisplay.resolveRadioSnapshot(
            isRadioConnected = environmentInputs.isRadioConnected,
            battery = environmentInputs.battery,
            batteryOcvArray = environmentInputs.batteryOcvArray,
            requiredTokens = requiredTokens,
        )
        val location = QuickReplyDisplay.resolveLocationSnapshot(
            nodeCoordinate = environmentInputs.nodeCoordinate(),
            locationService = locationService,
            requiredTokens = requiredTokens,
        )
        QuickReplyContext.fromRouting(
            routing = routing,
            environment = QuickReplyEnvironment(
                hasConnectedRadio = radio.hasConnectedRadio,
                batteryPercent = radio.batteryPercent,
                batteryVoltage = radio.batteryVoltage,
                region = environmentInputs.regionName,
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = location.altitudeMeters,
                now = minuteTick,
            ),
        )
    }
    val stripItems = remember(quickRepliesState, context) {
        quickRepliesState.messageReplyTemplates.mapNotNull { template ->
            QuickReplyResolver.resolve(template, context, quickRepliesState.pathFormat)
                ?.let { text -> QuickReplyStripItem(id = template.id, text = text) }
        }
    }
    if (stripItems.isNotEmpty()) {
        ActionsQuickReplySection(
            items = stripItems,
            selectedArrivalIndex = selectedArrivalIndex,
            onSelect = { text ->
                announcer.announce(insertedAnnouncement)
                onSelect(text)
            },
            onCustomize = onCustomize,
        )
        McActionSheetDivider()
    }
}

private const val QUICK_REPLY_MINUTE_MILLIS = 60_000L
private val idleQuickReplyLocation = MutableStateFlow<LatLng?>(null)
private val idleQuickReplyAltitude = MutableStateFlow<Double?>(null)
