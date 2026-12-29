package one.meshcore.contact

import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.telemetryBatteryMillivolts
import one.meshcore.remotenode.ui.NodeStatusFormat

object WatchlistDirectory {
    val displayOrder: Comparator<ContactDto> = Comparator { lhs, rhs ->
        val name = lhs.displayName.lowercase().compareTo(rhs.displayName.lowercase())
        if (name != 0) name else lhs.id.value.compareTo(rhs.id.value)
    }

    data class Sections(val repeaters: List<ContactDto>, val companions: List<ContactDto>) {
        val allRows: List<ContactDto> get() = repeaters + companions
        val isEmpty: Boolean get() = repeaters.isEmpty() && companions.isEmpty()
    }

    fun isEligible(contact: ContactDto, selfPublicKey: ByteArray?): Boolean {
        if (!contact.supportsWatchlist() || contact.isVirtualLocalCli) return false
        if (contact.typeRawValue == ContactType.CHAT.raw) {
            val vContactKey = selfPublicKey?.let(VContactIdentity::publicKey)
            if (vContactKey != null && contact.publicKey.contentEquals(vContactKey)) return false
        }
        return true
    }

    fun sections(
        contacts: List<ContactDto>,
        radioID: Uuid,
        selfPublicKey: ByteArray?,
        pendingRemovalIds: Set<Uuid>,
    ): Sections {
        val vContactKey = selfPublicKey?.let(VContactIdentity::publicKey)
        val repeaters = mutableListOf<ContactDto>()
        val companions = mutableListOf<ContactDto>()
        for (contact in contacts) {
            val isRowActive = contact.radioID == radioID && contact.isMyNode && contact.id !in pendingRemovalIds
            if (!isRowActive) continue
            when (contact.typeRawValue) {
                ContactType.REPEATER.raw -> repeaters.add(contact)
                ContactType.CHAT.raw -> {
                    val isVContact = contact.isVirtualLocalCli ||
                        (vContactKey != null && contact.publicKey.contentEquals(vContactKey))
                    if (!isVContact) companions.add(contact)
                }
            }
        }
        repeaters.sortWith(displayOrder)
        companions.sortWith(displayOrder)
        return Sections(repeaters = repeaters, companions = companions)
    }

    fun markedRepeaters(contacts: List<ContactDto>, radioID: Uuid, pendingRemovalIds: Set<Uuid>): List<ContactDto> =
        sections(contacts, radioID, selfPublicKey = null, pendingRemovalIds = pendingRemovalIds).repeaters

    fun showsButton(
        searchText: String,
        contacts: List<ContactDto>,
        radioID: Uuid?,
        pendingRemovalIds: Set<Uuid>,
        selfPublicKey: ByteArray? = null,
        vContactKey: ByteArray? = selfPublicKey?.let(VContactIdentity::publicKey),
    ): Boolean {
        if (searchText.isNotEmpty() || radioID == null) return false
        return contacts.any { contact ->
            if (contact.radioID != radioID || contact.id in pendingRemovalIds) return@any false
            if (!contact.supportsWatchlist() || contact.isVirtualLocalCli) return@any false
            if (contact.typeRawValue == ContactType.CHAT.raw &&
                vContactKey != null &&
                contact.publicKey.contentEquals(vContactKey)
            ) {
                return@any false
            }
            true
        }
    }
}

fun ContactType.supportsWatchlist(): Boolean = this == ContactType.REPEATER || this == ContactType.CHAT

fun ContactDto.supportsWatchlist(): Boolean = ContactType.fromRaw(typeRawValue)?.supportsWatchlist() == true

object WatchlistFavoriteExplanation {
    fun locksFavorite(
        supportsWatchlist: Boolean,
        isMyNode: Boolean,
        isFavorite: Boolean,
        isVContact: Boolean = false,
    ): Boolean = supportsWatchlist && isMyNode && isFavorite && !isVContact

    fun shouldShowAddExplanation(supportsWatchlist: Boolean, isMyNode: Boolean, isVContact: Boolean = false): Boolean =
        supportsWatchlist && !isMyNode && !isVContact
}

fun watchlistBatteryText(millivolts: Int, ocvArray: List<Int>): String {
    val voltage = NodeStatusFormat.voltage(millivolts)
    val percent = BatteryOcv.percentage(millivolts, ocvArray)
    return "${voltage}V ($percent%)"
}

fun watchlistDetailLine(
    firmwareVersion: String?,
    heard: String,
    firmware: (String) -> String,
    join: (String, String) -> String,
): String {
    val version = firmwareVersion?.takeIf { it.isNotEmpty() } ?: return heard
    return join(firmware(version), heard)
}

fun watchlistRouteKind(contact: ContactDto): WatchlistRouteKind {
    val decoded = PathEncoding.decodePathLen(contact.outPathLength)
    return when {
        floodPath(contact.outPathLength) || decoded == null -> WatchlistRouteKind.FLOOD
        decoded.hopCount == 0 -> WatchlistRouteKind.DIRECT
        else -> WatchlistRouteKind.PATH
    }
}

enum class WatchlistFailureKind {
    NO_REPLY,
    DEVICE_LOCKED,
    OTHER,
}

data class WatchlistFailure(val kind: WatchlistFailureKind, val failedAtEpochSeconds: Double)

enum class WatchlistScope {
    SKIPPING_FAILED,
    FAILED_ONLY,
    ALL,
}

enum class WatchlistPhase {
    CHECKING_STATUS,
    LOGGING_IN_DIRECT,
    FETCHING_STATUS,
    FETCHING_FIRMWARE,
    FETCHING_TELEMETRY,
}

enum class WatchlistRouteKind {
    FLOOD,
    DIRECT,
    PATH,
}

data class WatchlistProgress(val completed: Int, val total: Int)

data class WatchlistBatteryReading(val millivolts: Int, val savedAtEpochSeconds: Double)

enum class WatchlistPartialMissing {
    BATTERY,
    FIRMWARE,
}

data class WatchlistPartialWarning(val missing: WatchlistPartialMissing, val failedAtEpochSeconds: Double)

data class WatchlistBoardState(
    val refreshing: Boolean = false,
    val activeContactId: Uuid? = null,
    val activePhase: WatchlistPhase? = null,
    val progress: WatchlistProgress? = null,
    val failures: Map<Uuid, WatchlistFailure> = emptyMap(),
    val partialWarnings: Map<Uuid, WatchlistPartialWarning> = emptyMap(),
    val batteryReadings: Map<Uuid, WatchlistBatteryReading> = emptyMap(),
) {
    val failedContactIds: Set<Uuid> get() = failures.keys

    val timedOutContactIds: Set<Uuid>
        get() = failures.filterValues { it.kind == WatchlistFailureKind.NO_REPLY }.keys
}

fun NodeStatusSnapshotDto.toWatchlistBattery(): WatchlistBatteryReading? {
    val millivolts = batteryMillivolts ?: return null
    return WatchlistBatteryReading(millivolts, timestamp)
}

fun NodeStatusSnapshotDto.toWatchlistTelemetryBattery(): WatchlistBatteryReading? {
    val millivolts = telemetryBatteryMillivolts() ?: return null
    return WatchlistBatteryReading(millivolts, timestamp)
}
