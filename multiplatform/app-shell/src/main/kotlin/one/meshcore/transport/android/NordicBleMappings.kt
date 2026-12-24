@file:OptIn(ExperimentalUuidApi::class)

package one.meshcore.transport.android

import kotlinx.coroutines.CancellationException
import no.nordicsemi.kotlin.ble.client.RemoteCharacteristic
import no.nordicsemi.kotlin.ble.client.RemoteService
import no.nordicsemi.kotlin.ble.client.android.exception.BondingFailedException
import no.nordicsemi.kotlin.ble.client.android.exception.PeripheralClosedException
import no.nordicsemi.kotlin.ble.client.exception.ConnectionFailedException
import no.nordicsemi.kotlin.ble.client.exception.InvalidAttributeException
import no.nordicsemi.kotlin.ble.client.exception.OperationFailedException
import no.nordicsemi.kotlin.ble.client.exception.PeripheralNotConnectedException
import no.nordicsemi.kotlin.ble.core.ConnectionState
import no.nordicsemi.kotlin.ble.core.OperationStatus
import no.nordicsemi.kotlin.ble.core.exception.BluetoothException
import one.meshcore.connection.LinkPeripheralState
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLinkConnectException
import one.meshcore.transport.NotificationsNotEnabledException
import one.meshcore.transport.classifyGattConnectFailure
import one.meshcore.transport.dropReasonForGattStatus
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal val NORDIC_UART_SERVICE: Uuid = Uuid.parse("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
internal val NORDIC_UART_TX: Uuid = Uuid.parse("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
internal val NORDIC_UART_RX: Uuid = Uuid.parse("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
internal val NORDIC_UART_SERVICE_JAVA_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")

private const val GATT_STATUS_INSUFFICIENT_AUTH = 5
private const val GATT_STATUS_CONN_TIMEOUT = 8
private const val GATT_STATUS_TERMINATE_PEER_USER = 19
private const val GATT_STATUS_TERMINATE_LOCAL_HOST = 22
private const val GATT_STATUS_INSUFFICIENT_ENCRYPTION = 15
private const val GATT_STATUS_ERROR = 133

internal fun ConnectionState.toLinkPeripheralState(): LinkPeripheralState = when (this) {
    ConnectionState.Connecting -> LinkPeripheralState.CONNECTING
    ConnectionState.Connected -> LinkPeripheralState.CONNECTED
    ConnectionState.Disconnecting -> LinkPeripheralState.DISCONNECTING
    is ConnectionState.Disconnected -> LinkPeripheralState.DISCONNECTED
}

internal fun ConnectionState.Disconnected.Reason?.toGattStatusOrNull(): Int? = when (this) {
    ConnectionState.Disconnected.Reason.InsufficientAuthentication -> GATT_STATUS_INSUFFICIENT_AUTH
    ConnectionState.Disconnected.Reason.LinkLoss -> GATT_STATUS_CONN_TIMEOUT
    ConnectionState.Disconnected.Reason.TerminatePeerUser -> GATT_STATUS_TERMINATE_PEER_USER
    ConnectionState.Disconnected.Reason.TerminateLocalHost -> GATT_STATUS_TERMINATE_LOCAL_HOST
    is ConnectionState.Disconnected.Reason.Unknown -> status
    else -> null
}

internal fun ConnectionState.Disconnected.Reason?.toDropReason(): LinkDropReason = when (this) {
    ConnectionState.Disconnected.Reason.InsufficientAuthentication -> LinkDropReason.BOND_LOST
    is ConnectionState.Disconnected.Reason.Unknown -> dropReasonForGattStatus(status)
    else -> LinkDropReason.CONNECTION_LOST
}

internal fun ConnectionState.Disconnected.Reason?.toDiagnosticString(): String? = when (this) {
    null,
    ConnectionState.Disconnected.Reason.Success,
    ConnectionState.Disconnected.Reason.Cancelled,
    -> null
    is ConnectionState.Disconnected.Reason.Unknown -> "status=$status"
    else -> toGattStatusOrNull()?.let { "status=$it" } ?: toString()
}

internal fun OperationStatus.toGattStatusOrNull(): Int? = when (this) {
    OperationStatus.Success -> null
    OperationStatus.InsufficientAuthentication -> GATT_STATUS_INSUFFICIENT_AUTH
    OperationStatus.InsufficientEncryption -> GATT_STATUS_INSUFFICIENT_ENCRYPTION
    OperationStatus.GattError -> GATT_STATUS_ERROR
    OperationStatus.ConnectionTimeout -> GATT_STATUS_CONN_TIMEOUT
    is OperationStatus.ApplicationError -> code
    is OperationStatus.ProfileError -> code
    is OperationStatus.UnknownError -> code
    else -> code.takeIf { it > 0 }
}

internal fun List<RemoteService>.findNordicUartCharacteristics(): Pair<RemoteCharacteristic, RemoteCharacteristic>? {
    val nus = firstOrNull { it.uuid == NORDIC_UART_SERVICE } ?: return null
    val tx = nus.characteristics.firstOrNull { it.uuid == NORDIC_UART_TX } ?: return null
    val rx = nus.characteristics.firstOrNull { it.uuid == NORDIC_UART_RX } ?: return null
    return tx to rx
}

internal fun findNordicGattStatusCode(error: Throwable): Int? = when (error) {
    is ConnectionFailedException -> error.reason.toGattStatusOrNull()
    is OperationFailedException -> error.reason.toGattStatusOrNull()
    else -> findGattStatusCode(error)
}

internal fun dropReasonForNordicError(
    error: Throwable?,
    lastReason: ConnectionState.Disconnected.Reason?,
): LinkDropReason = when {
    error is BondLostException || error is BondingFailedException -> LinkDropReason.BOND_LOST
    error != null -> {
        val status = findNordicGattStatusCode(error)
        if (status != null) dropReasonForGattStatus(status) else lastReason.toDropReason()
    }
    else -> lastReason.toDropReason()
}

internal fun classifyNordicError(
    error: Throwable,
    lastReason: () -> ConnectionState.Disconnected.Reason?,
    wrapGattAsConnectFailure: Boolean = false,
    rxSubscribe: Boolean = false,
): Throwable {
    val mapped = when (error) {
        is CancellationException,
        is BluetoothUnauthorizedException,
        is BondLostException,
        is CharacteristicNotFoundException,
        is NotificationsNotEnabledException,
        is MeshLinkConnectException,
        -> error
        is SecurityException -> BluetoothUnauthorizedException(error)
        is BondingFailedException -> BondLostException(error.message ?: "pairing failed")
        is OperationFailedException -> when {
            rxSubscribe && error.reason == OperationStatus.SubscribeNotPermitted ->
                NotificationsNotEnabledException("RX characteristic lacks notify or indicate", error)
            else -> {
                val status = error.reason.toGattStatusOrNull() ?: lastReason().toGattStatusOrNull()
                status?.let(::classifyGattConnectFailure)
                    ?: MeshLinkConnectException(error.message ?: "GATT operation failed: ${error.reason}", error)
            }
        }
        is ConnectionFailedException -> {
            val status = error.reason.toGattStatusOrNull()
            status?.let(::classifyGattConnectFailure)
                ?: MeshLinkConnectException(error.message ?: "connection failed: ${error.reason}", error)
        }
        is PeripheralNotConnectedException,
        is PeripheralClosedException,
        is InvalidAttributeException,
        is BluetoothException,
        -> {
            val status = lastReason().toGattStatusOrNull()
            status?.let(::classifyGattConnectFailure)
                ?: MeshLinkConnectException(error.message ?: error.toString(), error)
        }
        else -> classifyFallbackNordicError(error, lastReason)
    }
    val isGattFailure = mapped is GattStatusFailureException || mapped is GattDisconnectedException
    return if (wrapGattAsConnectFailure && isGattFailure) {
        MeshLinkConnectException(mapped.message ?: mapped.toString(), mapped)
    } else {
        mapped
    }
}

private fun classifyFallbackNordicError(
    error: Throwable,
    lastReason: () -> ConnectionState.Disconnected.Reason?,
): Throwable {
    val status = findGattStatusCode(error) ?: lastReason().toGattStatusOrNull()
    return status?.let(::classifyGattConnectFailure) ?: error
}

internal fun mapNordicConnectError(
    error: Throwable,
    lastReason: () -> ConnectionState.Disconnected.Reason?,
): Throwable = classifyNordicError(error, lastReason)

internal fun mapNordicWriteError(error: Throwable): Throwable = when (error) {
    is CancellationException -> error
    is SecurityException -> BluetoothUnauthorizedException(error)
    is OperationFailedException -> GattStatusFailureException(
        error.reason.toGattStatusOrNull() ?: error.reason.code,
        error.message ?: "GATT write failed: ${error.reason}",
        error,
    )
    else -> error
}
