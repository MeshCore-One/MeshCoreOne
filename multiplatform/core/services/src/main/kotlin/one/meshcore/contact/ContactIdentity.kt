package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import one.meshcore.backup.ContactDto
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapPoint
import one.meshcore.map.PinStyle
import one.meshcore.map.formatRounded5
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.settings.PersistentLogger
import one.meshcore.suspendRunCatchingException
import kotlin.math.abs

private const val TIMESTAMP_TOLERANCE_FUTURE_SECONDS: Long = 5L * 60L

internal class ContactHeardRecorder(
    private val store: ContactStore,
    private val logger: PersistentLogger?,
    private val now: () -> Long,
) {
    fun clampedPhoneClockTimestamp(stamp: Long): Long {
        val upperBound = now() + TIMESTAMP_TOLERANCE_FUTURE_SECONDS
        return minOf(stamp, upperBound).coerceAtLeast(0L)
    }

    suspend fun markHeard(radioID: Uuid, publicKey: ByteArray) {
        suspendRunCatchingException {
            stampHeardOnAir(radioID, publicKey, clampedPhoneClockTimestamp(now()))
        }.onFailure { error ->
            logger?.error("Ping lastHeard stamp failed: ${error.message ?: error}")
        }
    }

    suspend fun stampHeardOnAir(radioID: Uuid, publicKey: ByteArray, atEpochSeconds: Long): Boolean =
        store.touchContactHeard(radioID, publicKey, atEpochSeconds)
}

internal class ContactIdentityGuard(private val selfPublicKey: suspend (Uuid) -> ByteArray?) {
    suspend fun isProtectedVContact(radioID: Uuid, publicKey: ByteArray): Boolean {
        val selfKey = runExceptionFallback({ null }) { selfPublicKey(radioID) } ?: return false
        return VContactIdentity.isVContact(publicKey, selfKey)
    }

    suspend fun excludingProtectedVContact(radioID: Uuid, contacts: List<ContactDto>): List<ContactDto> =
        contacts.filterNot { it.isVirtualLocalCli || isProtectedVContact(radioID, it.publicKey) }
}

const val MAX_USABLE_NAME_BYTES: Int = 31

fun importContactFrame(name: String, publicKey: ByteArray, type: ContactType, nowSeconds: Long): ContactFrame =
    ContactFrame(
        publicKey = publicKey,
        type = type,
        flags = 0,
        outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
        outPath = ByteArray(0),
        name = name,
        lastAdvertTimestamp = 0,
        latitude = 0.0,
        longitude = 0.0,
        lastModified = nowSeconds,
    )

internal class ContactMessageClearer(
    private val store: ContactStore,
    private val cleanupCoordinator: ContactCleanupHandling?,
    private val syncCoordinator: ContactSyncCoordinator?,
    private val eventsFlow: MutableSharedFlow<ContactServiceEvent>,
) {
    suspend fun clear(contactID: Uuid) {
        val contact = store.fetchContact(contactID) ?: throw ContactServiceError.ContactNotFound()
        store.deleteMessagesForContact(contactID)
        store.clearUnreadCount(contactID)
        store.clearUnreadMentionCount(contactID)
        cleanupCoordinator?.handleCleanup(contactID, ContactCleanupReason.CLEARED, contact.publicKey)
        syncCoordinator?.notifyConversationsChanged()
        eventsFlow.emit(ContactServiceEvent.MessagesCleared(contactID))
    }
}

internal class ContactNodeStorage(
    private val eventsFlow: MutableSharedFlow<ContactServiceEvent>,
    private val logger: PersistentLogger?,
) {
    private val mutableIsFull = MutableStateFlow(false)
    val isFull: StateFlow<Boolean> = mutableIsFull.asStateFlow()

    suspend fun publishStorageFull(isFull: Boolean) {
        mutableIsFull.value = isFull
    }

    suspend fun publishNodeDeleted() {
        mutableIsFull.value = false
        eventsFlow.emit(ContactServiceEvent.NodeDeleted)
    }

    suspend fun notifyStorageFull() {
        logger?.warning(
            "Device node storage is full - if overwrite oldest is enabled, the next new node will " +
                "trigger auto-deletion of the oldest non-favorite contact",
        )
        publishStorageFull(isFull = true)
    }

    suspend fun clearStorageFull() {
        publishStorageFull(isFull = false)
    }
}

interface ContactNotificationCleanup {
    suspend fun removeDeliveredNotifications(contactID: Uuid)

    suspend fun removeContactShortcut(contactID: Uuid) = Unit

    suspend fun removeDeliveredRoomNotifications(sessionID: Uuid) = Unit

    suspend fun removeRoomShortcut(sessionID: Uuid) = Unit

    suspend fun updateBadgeCount()
}

object ContactDetailLogic {
    const val MINI_MAP_SPAN_DEG = 0.02

    private const val ZERO_EPSILON = 1e-9
    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0

    data class ActionFlags(
        val joinRoom: Boolean,
        val sendMessage: Boolean,
        val management: Boolean,
        val block: Boolean,
        val clearMessages: Boolean,
    )

    data class ActionBusyState(
        val isPinging: Boolean = false,
        val pathBusy: Boolean = false,
        val isDiscoveringPath: Boolean = false,
        val isFloodRouted: Boolean = false,
        val shareAdvertBusy: Boolean = false,
        val shareAdvertSuccess: Boolean = false,
    )

    data class ActionEnablement(
        val sendMessage: Boolean,
        val joinRoom: Boolean,
        val telemetry: Boolean,
        val management: Boolean,
        val ping: Boolean,
        val shareViaAdvert: Boolean,
        val discoverPath: Boolean,
        val editPath: Boolean,
        val resetPath: Boolean,
        val favorite: Boolean,
        val block: Boolean,
        val delete: Boolean,
    )

    fun actionEnablement(isRadioReady: Boolean, busy: ActionBusyState): ActionEnablement = ActionEnablement(
        sendMessage = isRadioReady,
        joinRoom = isRadioReady,
        telemetry = isRadioReady,
        management = isRadioReady,
        ping = isRadioReady && !busy.isPinging,
        shareViaAdvert = isRadioReady && !busy.shareAdvertBusy && !busy.shareAdvertSuccess,
        discoverPath = isRadioReady && !busy.pathBusy,
        editPath = isRadioReady,
        resetPath = isRadioReady && !busy.pathBusy && !busy.isDiscoveringPath && !busy.isFloodRouted,
        favorite = isRadioReady,
        block = isRadioReady,
        delete = isRadioReady,
    )

    sealed interface ActionOutcome {
        data object Succeeded : ActionOutcome

        data object Unavailable : ActionOutcome

        data class Failed(val error: Throwable) : ActionOutcome
    }

    data class ContactReload(val contact: ContactDto?, val loadFailed: Boolean)

    suspend fun reloadContact(current: ContactDto?, fetch: suspend () -> ContactDto?): ContactReload =
        runExceptionFallback({ ContactReload(contact = current, loadFailed = current == null) }) {
            val fetched = fetch()
            ContactReload(contact = fetched, loadFailed = fetched == null)
        }

    fun writeService(service: ContactService?, isRadioConnected: Boolean): ContactService? =
        service.takeIf { isRadioConnected }

    suspend fun shareViaAdvert(
        service: ContactService?,
        isRadioConnected: Boolean,
        publicKey: ByteArray,
    ): ActionOutcome = runContactAction(writeService(service, isRadioConnected)) { live ->
        live.shareContact(publicKey)
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun runContactAction(service: ContactService?, action: suspend (ContactService) -> Unit): ActionOutcome {
        if (service == null) return ActionOutcome.Unavailable
        return try {
            action(service)
            ActionOutcome.Succeeded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ActionOutcome.Failed(error)
        }
    }

    fun pinStyleFor(type: ContactType): PinStyle = when (type) {
        ContactType.REPEATER -> PinStyle.CONTACT_REPEATER
        ContactType.ROOM -> PinStyle.CONTACT_ROOM
        ContactType.SENSOR -> PinStyle.CONTACT_SENSOR
        ContactType.CHAT -> PinStyle.CONTACT_CHAT
    }

    fun actionFlags(type: ContactType, isBlocked: Boolean, showFromDirectChat: Boolean = false): ActionFlags =
        when (type) {
            ContactType.CHAT -> ActionFlags(
                joinRoom = false,
                sendMessage = !isBlocked && !showFromDirectChat,
                management = false,
                block = true,
                clearMessages = true,
            )
            ContactType.REPEATER, ContactType.SENSOR -> ActionFlags(
                joinRoom = false,
                sendMessage = false,
                management = true,
                block = false,
                clearMessages = false,
            )
            ContactType.ROOM -> ActionFlags(
                joinRoom = true,
                sendMessage = false,
                management = true,
                block = false,
                clearMessages = false,
            )
        }

    fun showTelemetryHistoryNeighbors(type: ContactType): Boolean =
        type == ContactType.REPEATER || type == ContactType.ROOM

    fun miniMapCamera(latitude: Double, longitude: Double): MapCameraRegion = MapCameraRegion(
        center = LatLng(latitude, longitude),
        spanLatDeg = MINI_MAP_SPAN_DEG,
        spanLonDeg = MINI_MAP_SPAN_DEG,
    )

    fun miniMapPoint(contact: ContactDto): MapPoint? {
        val latitude = contact.latitude
        val longitude = contact.longitude
        val valid = latitude in MIN_LATITUDE..MAX_LATITUDE &&
            longitude in MIN_LONGITUDE..MAX_LONGITUDE &&
            !(abs(latitude) < ZERO_EPSILON && abs(longitude) < ZERO_EPSILON)
        if (!valid) return null
        return MapPoint(
            id = contact.id.value,
            coordinate = LatLng(latitude, longitude),
            pinStyle = pinStyleFor(contact.contactType),
            label = contact.displayName,
            isClusterable = false,
        )
    }
}

fun mapsGeoUri(latitude: Double, longitude: Double, label: String?): String {
    val lat = formatRounded5(latitude)
    val lon = formatRounded5(longitude)
    val q = if (label.isNullOrBlank()) {
        "$lat,$lon"
    } else {
        "$lat,$lon(${sanitizeMapLabel(label)})"
    }
    return "geo:$lat,$lon?q=$q"
}

private fun sanitizeMapLabel(label: String): String = label.replace('(', ' ').replace(')', ' ').replace(',', ' ').trim()
