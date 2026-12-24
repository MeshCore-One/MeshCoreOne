package one.meshcore.transport

import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import kotlin.time.Duration

// connectGatt(autoConnect = true) waits indefinitely on Android; skip the direct watchdog.
object BleConnectMode {
    fun gattConnectTimeout(autoConnect: Boolean, isBonded: Boolean): Duration =
        if (autoConnect && isBonded) Duration.INFINITE else BleLinkDefaults.DEFAULT_GATT_CONNECT_TIMEOUT
}

data class BleDisconnectSnapshot(
    val handle: String,
    val peripheralState: String,
    val isReconnecting: Boolean,
    val phase: String,
    val elapsedSeconds: String,
    val error: String,
)

fun deviceHandlePrefix(handle: String): String = handle.take(HANDLE_PREFIX_LENGTH)

fun bleDidDisconnectLine(snapshot: BleDisconnectSnapshot): String =
    "[BLE] Did disconnect: ${deviceHandlePrefix(snapshot.handle)}, " +
        "peripheralState: ${snapshot.peripheralState}, " +
        "isReconnecting: ${snapshot.isReconnecting}, " +
        "phase: ${snapshot.phase}, " +
        "elapsed: ${snapshot.elapsedSeconds}s, " +
        "error: ${snapshot.error}"

fun bleWriteErrorLine(seq: Int, error: String): String = "[BLE] Write error: seq=$seq, error=$error"

private const val HANDLE_PREFIX_LENGTH: Int = 8

fun formatElapsedSeconds(seconds: Double): String = formatFixed(seconds, 2, FixedRoundingMode.TRUNCATE_TOWARD_ZERO)
