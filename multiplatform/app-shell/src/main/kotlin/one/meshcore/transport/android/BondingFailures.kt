package one.meshcore.transport.android

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.transport.BondLostException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class GattStatusFailureException(val status: Int, message: String = "GATT status $status", cause: Throwable? = null) :
    Exception(message, cause)

class GattDisconnectedException(val status: Int?, message: String = "GATT disconnected (status=$status)") :
    Exception(message)

enum class BleBondStateEvent {
    BONDING,
    BONDED,
    FAILED,
}

fun Context.observeBleBondEvents(address: String): Flow<BleBondStateEvent> = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            parseBleBondEvent(intent, address)?.let(::trySend)
        }
    }
    val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
    // Bluetooth broadcasts come from com.android.bluetooth, so the receiver must be exported.
    ContextCompat.registerReceiver(this@observeBleBondEvents, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    awaitClose { runCatching { unregisterReceiver(receiver) } }
}

private fun parseBleBondEvent(intent: Intent, address: String): BleBondStateEvent? {
    val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    if (!device?.address.equals(address, ignoreCase = true)) return null
    val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
    val current = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
    return when {
        current == BluetoothDevice.BOND_BONDING -> BleBondStateEvent.BONDING
        current == BluetoothDevice.BOND_BONDED -> BleBondStateEvent.BONDED
        previous == BluetoothDevice.BOND_BONDING && current == BluetoothDevice.BOND_NONE -> BleBondStateEvent.FAILED
        else -> null
    }
}

private sealed interface ConnectOutcome<out T> {
    data class Success<T>(val value: T) : ConnectOutcome<T>
    data class Failure(val error: Throwable) : ConnectOutcome<Nothing>
}

private val BOND_FAILURE_GRACE_PERIOD = 500.milliseconds

// Cancels and disconnects on bond failure so the radio is not held by an unmonitored link.
// After BONDING, waits bondFailureGracePeriod so trailing BOND_NONE maps to BondLostException.
@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> connectUnlessBondingFails(
    bondEvents: Flow<BleBondStateEvent>?,
    disconnect: suspend () -> Unit,
    bondFailureGracePeriod: Duration = BOND_FAILURE_GRACE_PERIOD,
    connect: suspend () -> T,
): T {
    if (bondEvents == null) return connect()
    return coroutineScope {
        val bondingObserved = AtomicBoolean(false)
        val bondFailed = CompletableDeferred<Unit>()
        // Undispatched so the receiver is registered before the connect can start a pairing dialog.
        val observerJob = launch(start = CoroutineStart.UNDISPATCHED) {
            bondEvents.collect { event ->
                when (event) {
                    BleBondStateEvent.BONDING -> bondingObserved.set(true)
                    BleBondStateEvent.FAILED -> bondFailed.complete(Unit)
                    BleBondStateEvent.BONDED -> Unit
                }
            }
        }
        val connected = async {
            try {
                ConnectOutcome.Success(connect())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ConnectOutcome.Failure(error)
            }
        }
        val winner = select<ConnectOutcome<T>?> {
            connected.onAwait { it }
            bondFailed.onAwait { null }
        }
        if (winner == null) {
            observerJob.cancel()
            connected.cancel()
            withContext(NonCancellable) { disconnect() }
            throw BondLostException("pairing failed: bond state fell from bonding to none")
        }
        when (winner) {
            is ConnectOutcome.Success -> {
                observerJob.cancel()
                winner.value
            }
            is ConnectOutcome.Failure -> resolveConnectOutcomeFailure(
                error = winner.error,
                bondingObserved = bondingObserved.get(),
                bondFailed = bondFailed,
                gracePeriod = bondFailureGracePeriod,
                observerJob = observerJob,
                disconnect = disconnect,
            )
        }
    }
}

private suspend fun resolveConnectOutcomeFailure(
    error: Throwable,
    bondingObserved: Boolean,
    bondFailed: CompletableDeferred<Unit>,
    gracePeriod: Duration,
    observerJob: Job,
    disconnect: suspend () -> Unit,
): Nothing {
    val lateBondFailure = bondingObserved &&
        error !is BondLostException &&
        withTimeoutOrNull(gracePeriod) {
            bondFailed.await()
            true
        } == true
    observerJob.cancel()
    if (lateBondFailure) {
        withContext(NonCancellable) { disconnect() }
        throw BondLostException("pairing failed: bond state fell from bonding to none")
    }
    throw error
}

private const val MAX_CAUSE_DEPTH = 16

internal fun findGattStatusCode(error: Throwable): Int? {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    var remaining = MAX_CAUSE_DEPTH
    while (current != null && remaining > 0) {
        when (current) {
            is GattStatusFailureException -> return current.status
            is GattDisconnectedException -> return current.status
        }
        current = if (visited.add(current)) current.cause else null
        remaining -= 1
    }
    return null
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> runBleObserved(onFailure: suspend (Exception) -> T, block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    onFailure(error)
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun runBleScan(onFailure: () -> Unit, block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        onFailure()
    }
}
