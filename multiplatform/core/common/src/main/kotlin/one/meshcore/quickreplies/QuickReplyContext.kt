package one.meshcore.quickreplies

import androidx.compose.runtime.Immutable
import one.meshcore.model.PacketPath
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

@Immutable
data class QuickReplyEnvironment(
    val hasConnectedRadio: Boolean = false,
    val batteryPercent: Int? = null,
    val batteryVoltage: Double? = null,
    val region: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitudeMeters: Double? = null,
    val now: Instant = Instant.now(),
    val zoneId: ZoneId = ZoneId.systemDefault(),
    val locale: Locale = Locale.getDefault(),
)

@Immutable
data class QuickReplyRouting(
    val senderName: String? = null,
    val isFloodRouted: Boolean = false,
    val pathHops: List<String> = emptyList(),
    val isZeroHop: Boolean = false,
    val isPathUnavailable: Boolean = false,
    val snr: Double? = null,
    val rssi: Int? = null,
    val messageReceivedAt: Instant? = null,
    val arrivalCount: Int? = null,
    val firstHopName: String? = null,
    val lastHopName: String? = null,
)

@Immutable
data class QuickReplyContext(
    val hasMessageContext: Boolean = true,
    val senderName: String? = null,
    val pathHops: List<String> = emptyList(),
    val isZeroHop: Boolean = false,
    val isPathUnavailable: Boolean = false,
    val snr: Double? = null,
    val rssi: Int? = null,
    val messageReceivedAt: Instant? = null,
    val arrivalCount: Int? = null,
    val firstHopName: String? = null,
    val lastHopName: String? = null,
    val environment: QuickReplyEnvironment = QuickReplyEnvironment(),
) {
    val hasConnectedRadio: Boolean get() = environment.hasConnectedRadio
    val batteryPercent: Int? get() = environment.batteryPercent
    val batteryVoltage: Double? get() = environment.batteryVoltage
    val region: String? get() = environment.region
    val latitude: Double? get() = environment.latitude
    val longitude: Double? get() = environment.longitude
    val altitudeMeters: Double? get() = environment.altitudeMeters
    val now: Instant get() = environment.now
    val zoneId: ZoneId get() = environment.zoneId
    val locale: Locale get() = environment.locale

    companion object {
        // Gate path availability on flood routing so direct-routed packets are never
        // misclassified as 0-hop flood arrivals or formatted with unconsumed forward hops.
        fun fromRouting(
            routing: QuickReplyRouting,
            environment: QuickReplyEnvironment = QuickReplyEnvironment(),
        ): QuickReplyContext {
            val pathAvailable = routing.isFloodRouted && !routing.isPathUnavailable
            val hasResolvedHops = pathAvailable && !routing.isZeroHop
            return QuickReplyContext(
                hasMessageContext = true,
                senderName = routing.senderName,
                pathHops = if (pathAvailable) routing.pathHops else emptyList(),
                isZeroHop = pathAvailable && routing.isZeroHop,
                isPathUnavailable = !pathAvailable,
                snr = routing.snr,
                rssi = routing.rssi,
                messageReceivedAt = routing.messageReceivedAt,
                arrivalCount = routing.arrivalCount,
                firstHopName = if (hasResolvedHops) routing.firstHopName else null,
                lastHopName = if (hasResolvedHops) routing.lastHopName else null,
                environment = environment,
            )
        }

        fun fromPacketPath(
            senderName: String? = null,
            packetPath: PacketPath?,
            formattedHops: List<String> = emptyList(),
            snr: Double? = null,
            rssi: Int? = null,
            messageReceivedAt: Instant? = null,
            arrivalCount: Int? = null,
            firstHopName: String? = null,
            lastHopName: String? = null,
            environment: QuickReplyEnvironment = QuickReplyEnvironment(),
        ): QuickReplyContext {
            val flood = packetPath as? PacketPath.TraversedFloodHops
            val isZeroHop = flood != null && flood.hopCount == 0
            return fromRouting(
                routing = QuickReplyRouting(
                    senderName = senderName,
                    isFloodRouted = flood != null,
                    pathHops = if (flood != null && !isZeroHop) formattedHops else emptyList(),
                    isZeroHop = isZeroHop,
                    isPathUnavailable = flood == null,
                    snr = snr,
                    rssi = rssi,
                    messageReceivedAt = messageReceivedAt,
                    arrivalCount = arrivalCount,
                    firstHopName = firstHopName,
                    lastHopName = lastHopName,
                ),
                environment = environment,
            )
        }

        fun standalone(environment: QuickReplyEnvironment = QuickReplyEnvironment()): QuickReplyContext =
            QuickReplyContext(
                hasMessageContext = false,
                senderName = null,
                pathHops = emptyList(),
                isZeroHop = false,
                isPathUnavailable = true,
                snr = null,
                environment = environment,
            )
    }
}
