package one.meshcore.transport

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

interface MeshLink {
    val isConnected: Boolean get() = true

    fun setListener(listener: MeshLinkListener?)

    suspend fun connect()

    suspend fun disconnect()

    suspend fun writeFrame(bytes: ByteArray): Boolean

    suspend fun setHighThroughput(enabled: Boolean) {}
}

class MeshLinkConnectException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BluetoothUnauthorizedException(cause: Throwable? = null) : Exception(null, cause)

class BondLostException(message: String) : Exception(message)

class BluetoothPoweredOffException(message: String = "Bluetooth is turned off") : Exception(message)

class CharacteristicNotFoundException(
    message: String = "Unable to communicate with device. Please try reconnecting.",
) : Exception(message)

class NotificationsNotEnabledException(
    message: String = "RX notifications were not enabled.",
    cause: Throwable? = null,
) : Exception(message, cause)

class FrameTooLargeException(val frameBytes: Int, val maxPayloadBytes: Int) :
    Exception("Frame size $frameBytes exceeds payload limit $maxPayloadBytes")

enum class LinkDropReason {
    CONNECTION_LOST,
    AUTO_RECONNECTING,
    BOND_LOST,
    PEER_REMOVED,
    LOCAL_DISCONNECT,
}

interface MeshLinkListener {
    fun onReceived(bytes: ByteArray)

    fun onDisconnected(reason: LinkDropReason)
}

object BleFrameReader {
    fun frameFrom(notification: ByteArray): ByteArray? = notification.takeIf { it.isNotEmpty() }
}

class WriteQueuePressure(
    private val threshold: Int = DEFAULT_THRESHOLD,
    private val onPressure: (depth: Int, consecutive: Int) -> Unit,
) {
    private data class Counts(val queued: Int = 0, val consecutive: Int = 0)

    private val counts = MutableStateFlow(Counts())

    val queued: Int get() = counts.value.queued
    val consecutive: Int get() = counts.value.consecutive

    fun enqueue() {
        val next = counts.updateAndGet { current ->
            val queued = current.queued + 1
            Counts(queued, if (queued > 1) current.consecutive + 1 else current.consecutive)
        }
        if (next.queued > 1 && next.consecutive >= threshold) onPressure(next.queued, next.consecutive)
    }

    fun dequeue() {
        counts.updateAndGet { current ->
            val queued = (current.queued - 1).coerceAtLeast(0)
            Counts(queued, if (queued == 0) 0 else current.consecutive)
        }
    }

    companion object {
        const val DEFAULT_THRESHOLD: Int = 3
    }
}

object BleLinkDefaults {
    const val LOGGER_CATEGORY: String = "BLEStateMachine"
    const val MAX_OUTBOUND_QUEUE: Int = 256
    const val MAX_INBOUND_QUEUE: Int = 512
    const val BLE_RX_WAKE_LOCK_TAG: String = "meshcore:ble-rx"
    val RX_WAKE_LOCK_LEASE: Duration = 5.seconds
    val DEFAULT_GATT_CONNECT_TIMEOUT: Duration = 12.seconds
    val DEFAULT_DISCOVERY_WINDOW: Duration = 40.seconds
    val AUTO_RECONNECT_DISCOVERY_WINDOW: Duration = 15.seconds
    val DEFAULT_WRITE_TIMEOUT: Duration = 5.seconds
    const val MILLIS_PER_SECOND: Double = 1000.0
}
