package one.meshcore.meshcore

import androidx.compose.runtime.Immutable
import one.meshcore.model.TraceHopEntry
import one.meshcore.remotenode.LPPDataPoint

data class SelfInfo(
    val advertisementType: Int,
    val txPower: Int,
    val maxTxPower: Int,
    val publicKey: ByteArray,
    val latitude: Double,
    val longitude: Double,
    val multiAcks: Int,
    val advertisementLocationPolicy: Int,
    val telemetryModeEnvironment: Int,
    val telemetryModeLocation: Int,
    val telemetryModeBase: Int,
    val manualAddContacts: Boolean,
    val radioFrequency: Double,
    val radioBandwidth: Double,
    val radioSpreadingFactor: Int,
    val radioCodingRate: Int,
    val name: String,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is SelfInfo && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> = arrayOf(
        advertisementType, txPower, maxTxPower, publicKey, latitude, longitude, multiAcks,
        advertisementLocationPolicy, telemetryModeEnvironment, telemetryModeLocation, telemetryModeBase,
        manualAddContacts, radioFrequency, radioBandwidth, radioSpreadingFactor, radioCodingRate, name,
    )
}

data class DeviceCapabilities(
    val firmwareVersion: Int,
    val maxContacts: Int,
    val maxChannels: Int,
    val blePin: Long,
    val firmwareBuild: String,
    val model: String,
    val version: String,
    val clientRepeat: Boolean,
    val pathHashMode: Int,
) {
    override fun toString(): String =
        "DeviceCapabilities(firmwareVersion=$firmwareVersion, maxContacts=$maxContacts, maxChannels=$maxChannels, " +
            "blePin=[REDACTED], firmwareBuild=$firmwareBuild, model=$model, version=$version, " +
            "clientRepeat=$clientRepeat, pathHashMode=$pathHashMode)"
}

data class BatteryInfo(val level: Int, val usedStorageKB: Long? = null, val totalStorageKB: Long? = null)

data class TraceSentInfo(val expectedAck: ByteArray, val suggestedTimeoutMs: Long) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is TraceSentInfo &&
                expectedAck.contentEquals(other.expectedAck) &&
                suggestedTimeoutMs == other.suggestedTimeoutMs
            )

    override fun hashCode(): Int = 31 * expectedAck.contentHashCode() + suggestedTimeoutMs.hashCode()
}

data class TraceNode(val hashBytes: ByteArray? = null, val snr: Double) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is TraceNode &&
                (hashBytes?.contentEquals(other.hashBytes) ?: (other.hashBytes == null)) &&
                snr == other.snr
            )

    override fun hashCode(): Int = 31 * (hashBytes?.contentHashCode() ?: 0) + snr.hashCode()
}

data class TraceInfo(
    val tag: Long,
    val authCode: Long,
    val flags: Int,
    val pathLength: Int,
    val path: List<TraceNode>,
) {
    val hopEntries: List<TraceHopEntry>
        get() = path.map { node ->
            val hash = node.hashBytes
            if (hash != null) {
                TraceHopEntry.Intermediate(hash, node.snr)
            } else {
                TraceHopEntry.LocalReceiverSnr(node.snr)
            }
        }
}

sealed interface TraceObservation {
    data class Data(val trace: TraceInfo) : TraceObservation
    data class Snr(val tag: Long, val localSnr: Double, val remoteSnr: Double?) : TraceObservation
}

data class PathInfo(
    val publicKeyPrefix: ByteArray,
    val outPathLength: Int,
    val outPath: ByteArray,
    val inPathLength: Int,
    val inPath: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PathInfo && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> = arrayOf(publicKeyPrefix, outPathLength, outPath, inPathLength, inPath)
}

@Immutable
sealed interface StatusTail {
    @Immutable
    data object Legacy48 : StatusTail

    @Immutable
    data class Unresolved(val rawBytes: ByteArray) : StatusTail {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Unresolved && rawBytes.contentEquals(other.rawBytes))

        override fun hashCode(): Int = rawBytes.contentHashCode()
    }

    @Immutable
    data class Room52(val postedCount: Int, val postPushCount: Int) : StatusTail

    @Immutable
    data class Repeater56(val rxAirtime: Long, val receiveErrors: Long) : StatusTail
}

data class StatusResponse(
    val layout: String,
    val publicKeyPrefix: ByteArray,
    val battery: Int,
    val txQueueLength: Int,
    val noiseFloor: Int,
    val lastRSSI: Int,
    val packetsReceived: Long,
    val packetsSent: Long,
    val airtime: Long,
    val uptime: Long,
    val sentFlood: Long,
    val sentDirect: Long,
    val receivedFlood: Long,
    val receivedDirect: Long,
    val fullEvents: Int,
    val lastSNR: Double,
    val directDuplicates: Int,
    val floodDuplicates: Int,
    val rxAirtime: Long,
    val receiveErrors: Long,
    val roomServerPostedCount: Int? = null,
    val roomServerPostPushCount: Int? = null,
    val tail: StatusTail = when {
        roomServerPostedCount != null || roomServerPostPushCount != null ->
            StatusTail.Room52(roomServerPostedCount ?: 0, roomServerPostPushCount ?: 0)
        layout == "repeater" -> StatusTail.Repeater56(rxAirtime, receiveErrors)
        else -> StatusTail.Legacy48
    },
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is StatusResponse && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> = arrayOf(
        layout, publicKeyPrefix, battery, txQueueLength, noiseFloor, lastRSSI, packetsReceived, packetsSent,
        airtime, uptime, sentFlood, sentDirect, receivedFlood, receivedDirect, fullEvents, lastSNR,
        directDuplicates, floodDuplicates, rxAirtime, receiveErrors, roomServerPostedCount, roomServerPostPushCount,
        tail,
    )
}

data class TelemetryResponse(
    val publicKeyPrefix: ByteArray,
    val tag: ByteArray? = null,
    val rawData: ByteArray,
    val points: List<LPPDataPoint> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is TelemetryResponse && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> = arrayOf(publicKeyPrefix, tag, rawData, points)
}

data class Neighbour(val publicKeyPrefix: ByteArray, val secondsAgo: Long, val snr: Double) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is Neighbour &&
                publicKeyPrefix.contentEquals(other.publicKeyPrefix) &&
                secondsAgo == other.secondsAgo &&
                snr == other.snr
            )

    override fun hashCode(): Int =
        31 * (31 * publicKeyPrefix.contentHashCode() + secondsAgo.hashCode()) + snr.hashCode()
}

data class NeighboursResponse(
    val publicKeyPrefix: ByteArray,
    val tag: ByteArray,
    val totalCount: Int,
    val neighbours: List<Neighbour>,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is NeighboursResponse && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> = arrayOf(publicKeyPrefix, tag, totalCount, neighbours)
}

data class AllNeighboursResponse(val totalCount: Int, val neighbours: List<Neighbour>)

data class OwnerInfoResponse(val firmwareVersion: String, val nodeName: String, val ownerInfo: String)

data class DiscoverResponse(
    val nodeType: Int,
    val snrIn: Double,
    val snr: Double,
    val rssi: Int,
    val pathLength: Int,
    val tag: ByteArray,
    val publicKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is DiscoverResponse && eqFields().contentDeepEquals(other.eqFields()))

    override fun hashCode(): Int = eqFields().contentDeepHashCode()

    private fun eqFields(): Array<Any?> = arrayOf(nodeType, snrIn, snr, rssi, pathLength, tag, publicKey)
}

enum class MeshRequestPriority {
    INTERACTIVE,
    BACKGROUND,
}

// Frozen bridge errorCode wire values; append only.
enum class BridgeErrorCode(val code: Int) {
    UNKNOWN(0),
    TIMEOUT(1),
    DEVICE_ERROR(2),
    PARSE_ERROR(3),
    NOT_CONNECTED(4),
    COMMAND_FAILED(5),
    INVALID_RESPONSE(6),
    CONTACT_NOT_FOUND(7),
    DATA_TOO_LARGE(8),
    SIGNING_FAILED(9),
    INVALID_INPUT(10),
    BLUETOOTH_UNAVAILABLE(11),
    BLUETOOTH_UNAUTHORIZED(12),
    BLUETOOTH_POWERED_OFF(13),
    CONNECTION_LOST(14),
    SESSION_NOT_STARTED(15),
    FEATURE_DISABLED(16),
    TRANSPORT_CONNECTION_FAILED(17),
    TRANSPORT_SEND_FAILED(18),
    TRANSPORT_DEVICE_NOT_FOUND(19),
    TRANSPORT_SERVICE_NOT_FOUND(20),
    TRANSPORT_CHARACTERISTIC_NOT_FOUND(21),
    INVALID_DESTINATION(22),
    IDENTITY_IMPORT_REJECTED(23),
    IDENTITY_IMPORT_UNCERTAIN_HISTORY(24),
    IDENTITY_IMPORT_ACKNOWLEDGED_FAILURE(25),
    CANCELLED(26),
    PREEMPTED(27),
    DEVICE_LOCKED(28),
}

const val UNKNOWN_FIRMWARE_CODE: Int = -1

class MeshBridgeException(
    val code: BridgeErrorCode,
    val detail: String,
    cause: Throwable? = null,
    val firmwareErrorCode: Int? = null,
    val dataTooLargeActual: Int? = null,
    val dataTooLargeMax: Int? = null,
    val afterHandOff: Boolean = false,
) : Exception("${code.name}: $detail", cause)

const val TELEMETRY_MODE_MASK: Int = 0b11

data class OtherParamsIntent(
    val manualAddContacts: Boolean? = null,
    val telemetryModeBase: Int? = null,
    val telemetryModeLocation: Int? = null,
    val telemetryModeEnvironment: Int? = null,
    val advertisementLocationPolicy: Int? = null,
    val multiAcks: Int? = null,
) {
    val isEmpty: Boolean
        get() = manualAddContacts == null &&
            telemetryModeBase == null &&
            telemetryModeLocation == null &&
            telemetryModeEnvironment == null &&
            advertisementLocationPolicy == null &&
            multiAcks == null

    fun normalized(): OtherParamsIntent = copy(
        telemetryModeBase = telemetryModeBase?.and(TELEMETRY_MODE_MASK),
        telemetryModeLocation = telemetryModeLocation?.and(TELEMETRY_MODE_MASK),
        telemetryModeEnvironment = telemetryModeEnvironment?.and(TELEMETRY_MODE_MASK),
    )
}
