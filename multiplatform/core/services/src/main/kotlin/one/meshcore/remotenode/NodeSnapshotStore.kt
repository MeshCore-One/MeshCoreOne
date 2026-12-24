package one.meshcore.remotenode

import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.model.Uuid
import kotlin.math.round

data class NeighborBaseline(val previous: NodeStatusSnapshotDto?, val seenPrefixes: Set<List<Byte>>)

interface NodeSnapshotStore {
    suspend fun recordSelfTelemetry(
        deviceID: Uuid,
        radioID: Uuid,
        nodePublicKey: ByteArray,
        telemetry: List<TelemetrySnapshotEntry>?,
        location: NodeLocationFix?,
    )

    suspend fun fetchSelfTelemetry(radioID: Uuid, nodePublicKey: ByteArray): List<NodeStatusSnapshotDto>

    suspend fun fetchLatestBatterySnapshots(nodePublicKeys: Collection<ByteArray>): List<NodeStatusSnapshotDto> =
        nodePublicKeys.distinctBy { it.toList() }.mapNotNull { key ->
            fetchSnapshots(key, null)
                .filter { it.selfRadioID == null && it.batteryMillivolts != null }
                .maxByOrNull { it.timestamp }
        }

    suspend fun fetchLatestTelemetryBatterySnapshots(
        nodePublicKeys: Collection<ByteArray>,
    ): List<NodeStatusSnapshotDto> = nodePublicKeys.distinctBy { it.toList() }.mapNotNull { key ->
        fetchSnapshots(key, null)
            .filter { it.selfRadioID == null && it.telemetryBatteryMillivolts() != null }
            .maxByOrNull { it.timestamp }
    }

    suspend fun fetchSnapshots(nodePublicKey: ByteArray, since: Double?): List<NodeStatusSnapshotDto>

    suspend fun fetchLatestSnapshot(nodePublicKey: ByteArray): NodeStatusSnapshotDto?

    suspend fun deleteSnapshotsOlderThan(cutoff: Double)

    suspend fun neighborBaseline(nodePublicKey: ByteArray): NeighborBaseline

    suspend fun previousStatusSnapshot(nodePublicKey: ByteArray, before: Double): NodeStatusSnapshotDto?
}

object NodeSnapshotPolicy {
    const val MINIMUM_INTERVAL_SECONDS: Double = 15.0 * 60.0
    const val TELEMETRY_CHANNEL_SELF: Int = 1
    private const val MILLIVOLTS_PER_VOLT: Double = 1000.0
    private const val MAX_MILLIVOLTS: Int = 65_535

    fun telemetryBatteryMillivolts(entries: List<TelemetrySnapshotEntry>?): Int? {
        val entry = entries?.firstOrNull {
            it.channel == TELEMETRY_CHANNEL_SELF && it.type == LPPSensorType.VOLTAGE.wireName
        } ?: return null
        val millivolts = round(entry.value * MILLIVOLTS_PER_VOLT)
        if (!millivolts.isFinite() || millivolts < 0.0) return null
        return if (millivolts >= MAX_MILLIVOLTS) MAX_MILLIVOLTS else millivolts.toInt()
    }
}

fun List<TelemetrySnapshotEntry>?.telemetryBatteryMillivolts(): Int? =
    NodeSnapshotPolicy.telemetryBatteryMillivolts(this)

fun NodeStatusSnapshotDto.telemetryBatteryMillivolts(): Int? =
    NodeSnapshotPolicy.telemetryBatteryMillivolts(telemetryEntries)
