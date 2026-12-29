package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.ContactDto
import one.meshcore.connection.contactDeviceFailure
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.PathInfo
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.RemoteNodeStore
import one.meshcore.remotenode.removeSession
import one.meshcore.runExceptionFallback
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.toException
import one.meshcore.trace.MAX_TRACE_HASH_MODE
import one.meshcore.trace.MIN_TRACE_HASH_MODE
import one.meshcore.trace.traceHashSize
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.zcVcontactPublicKey
import uniffi.meshcore.MeshPath
import kotlin.random.Random

private const val FLOOD_PATH_LEN = 0xFF
private const val PATH_HASH_SIZE_SHIFT = 6

private fun MeshPath.encodedLengthInt(): Int {
    val hs = hashSize.toInt()
    if (hs == 0) return FLOOD_PATH_LEN
    return ((hs - 1) shl PATH_HASH_SIZE_SHIFT) or (bytes.size / hs)
}

internal class ContactRadioCommands(private val dependencies: Dependencies) {
    data class Dependencies(
        val backend: ContactRadioBackend,
        val store: ContactStore,
        val syncCoordinator: ContactSyncCoordinator?,
        val mapShareError: (Int) -> ContactServiceError?,
    )

    suspend fun resetPath(radioID: Uuid, publicKey: ByteArray) {
        val contact = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            mutateContact(contact.id.toFfiBytes(), ContactMutationAction.ResetPath)
        }
        dependencies.syncCoordinator?.notifyContactsChanged()
    }

    suspend fun discoverPath(
        radioID: Uuid,
        publicKey: ByteArray,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): PathInfo {
        val contact = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        val discovered = dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            discoverContactPath(contact.id.toFfiBytes(), priority == MeshRequestPriority.BACKGROUND)
        }
        dependencies.syncCoordinator?.notifyContactsChanged()
        return PathInfo(
            discovered.publicKeyPrefix,
            discovered.outPath.encodedLengthInt(),
            discovered.outPath.bytes,
            discovered.inPath.encodedLengthInt(),
            discovered.inPath.bytes,
        )
    }

    suspend fun shareContact(publicKey: ByteArray) {
        runContactSession(mapDeviceCode = dependencies.mapShareError) {
            dependencies.backend.execContactOp(errorMapper = { it.toException() }) {
                applyRadioWrite(FfiRadioWrite.ShareContact(publicKey.toFfiPublicKey()))
            }
        }
    }

    suspend fun setPath(radioID: Uuid, publicKey: ByteArray, path: ByteArray, pathLength: Int) {
        val existing = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            mutateContact(
                existing.id.toFfiBytes(),
                ContactMutationAction.SetPath(outPathLength = pathLength.toUByte(), outPath = path),
            )
        }
        dependencies.syncCoordinator?.notifyContactsChanged()
    }
}

data class ZeroHopPingClock(
    val nowMs: () -> Long,
    val randomTag: () -> Long = { Random.nextLong(0, UInt.MAX_VALUE.toLong()) },
    val onHeard: suspend () -> Unit = {},
)

suspend fun zeroHopPing(
    publicKey: ByteArray,
    pathHashMode: Int,
    events: Flow<TraceObservation>,
    sendTrace: suspend (tag: Long, flags: Int, path: ByteArray) -> TraceSentInfo,
    clock: ZeroHopPingClock,
): ContactPingResult {
    val tag = clock.randomTag()
    val mode = pathHashMode.coerceIn(MIN_TRACE_HASH_MODE, MAX_TRACE_HASH_MODE)
    val pathData = publicKey.copyOf(minOf(traceHashSize(mode), publicKey.size))
    val startMs = clock.nowMs()
    return try {
        coroutineScope {
            // Subscribe synchronously before send so a zero-latency trace reply cannot race past the collector.
            val wait = async(start = CoroutineStart.UNDISPATCHED) {
                events.mapNotNull { event -> snrObservation(event, tag) }.first()
            }
            val sent = sendTrace(tag, mode, pathData)
            val timeoutMs = sanitizedZeroHopTimeoutMs(sent.suggestedTimeoutMs)
            val snr = awaitZeroHopSnr(wait, timeoutMs)
            val latencyMs = (clock.nowMs() - startMs).toInt().coerceAtLeast(0)
            stampHeard(clock)
            ContactPingResult.Success(latencyMs = latencyMs, snrThere = snr.there, snrBack = snr.back)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: PingTimeoutException) {
        ContactPingResult.NoResponse
    } catch (_: Exception) {
        ContactPingResult.SendFailed
    }
}

private suspend fun stampHeard(clock: ZeroHopPingClock) {
    try {
        clock.onHeard()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}

private suspend fun awaitZeroHopSnr(wait: Deferred<SnrPair>, timeoutMs: Long): SnrPair =
    withTimeoutOrNull(timeoutMs) { wait.await() } ?: run {
        wait.cancel()
        throw PingTimeoutException()
    }

private const val ZERO_HOP_MIN_MS = 1_000L
private const val ZERO_HOP_DEFAULT_MS = 5_000L
private const val ZERO_HOP_MAX_MS = 30_000L
private const val TIMEOUT_SLACK_FACTOR = 1.2

fun sanitizedZeroHopTimeoutMs(suggestedTimeoutMs: Long): Long {
    if (suggestedTimeoutMs <= 0L) return ZERO_HOP_DEFAULT_MS
    return (suggestedTimeoutMs * TIMEOUT_SLACK_FACTOR).toLong().coerceIn(ZERO_HOP_MIN_MS, ZERO_HOP_MAX_MS)
}

internal fun snrObservation(event: TraceObservation, tag: Long): SnrPair? = when (event) {
    is TraceObservation.Snr -> if (event.tag ==
        tag
    ) {
        SnrPair(there = event.remoteSnr ?: 0.0, back = event.localSnr)
    } else {
        null
    }
    is TraceObservation.Data -> if (event.trace.tag == tag) snrPair(event.trace) else null
}

internal data class SnrPair(val there: Double, val back: Double)

private fun snrPair(trace: TraceInfo): SnrPair {
    val hops = trace.path
    if (hops.isEmpty()) return SnrPair(0.0, 0.0)
    val there = hops.first().snr
    val back = if (hops.size > 1) hops.last().snr else hops.first().snr
    return SnrPair(there, back)
}

private class PingTimeoutException : Exception()

suspend fun ContactService.readContactsOrNull(radioID: Uuid): List<ContactDto>? =
    runExceptionFallback({ null }) { getContacts(radioID) }

class RemoteNodeServiceSessionCleanup(
    private val store: RemoteNodeStore,
    private val remoteNodeService: RemoteNodeService,
    private val radioID: () -> Uuid?,
) : RemoteNodeSessionCleanup {
    override suspend fun findSessionId(publicKey: ByteArray): Uuid? {
        val currentRadio = radioID() ?: return null
        return store
            .fetchSessionsByRadioId(currentRadio)
            .firstOrNull { it.publicKey.contentEquals(publicKey) }
            ?.id
    }

    override suspend fun removeSession(publicKey: ByteArray) {
        val sessionId = findSessionId(publicKey) ?: return
        remoteNodeService.removeSession(sessionId, publicKey)
    }
}

fun interface RemoteNodeSessionCleanup {
    suspend fun findSessionId(publicKey: ByteArray): Uuid? = null

    suspend fun removeSession(publicKey: ByteArray)
}

@Suppress("TooGenericExceptionCaught")
internal suspend inline fun <T> runContactSession(
    noinline mapDeviceCode: ((Int) -> ContactServiceError?)?,
    block: () -> T,
): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    throw contactSessionFailure(error, mapDeviceCode)
}

internal fun contactSessionFailure(
    error: Throwable,
    mapDeviceCode: ((Int) -> ContactServiceError?)?,
): ContactServiceError = when (error) {
    is ContactServiceError -> error
    is ContactDeviceException ->
        mapDeviceCode?.invoke(error.firmwareCode) ?: ContactServiceError.SessionError(error)
    is MeshBridgeException -> when (val mapped = contactDeviceFailure(error)) {
        is ContactDeviceException ->
            mapDeviceCode?.invoke(mapped.firmwareCode) ?: ContactServiceError.SessionError(mapped)
        else -> ContactServiceError.SessionError(mapped)
    }
    else -> ContactServiceError.SessionError(error)
}

suspend fun runOcvCurveSave(onCancel: () -> Unit, onFailure: () -> Unit, block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        onCancel()
        throw cancelled
    } catch (_: Exception) {
        onFailure()
    }
}

// ZephCore virtual loopback admin contact: SHA256("zc-vcontact" || self_pub_key);
// never a real table slot, so skip prune and CMD_REMOVE.
object VContactIdentity {
    private const val PUBLIC_KEY_SIZE = 32

    fun publicKey(selfPublicKey: ByteArray): ByteArray? = zcVcontactPublicKey(selfPublicKey)?.toBytes()

    fun isVContact(publicKey: ByteArray, selfPublicKey: ByteArray): Boolean {
        if (publicKey.size != PUBLIC_KEY_SIZE) return false
        return publicKey.contentEquals(publicKey(selfPublicKey))
    }

    fun isVContact(publicKeyHex: String, selfPublicKeys: List<ByteArray>): Boolean {
        val publicKey = decodeHex(publicKeyHex) ?: return false
        if (publicKey.size != PUBLIC_KEY_SIZE) return false
        return selfPublicKeys.any { isVContact(publicKey, it) }
    }
}

const val REMOVE_CONTACT_IGNORED_V_CONTACT =
    "removeContact ignored for ZephCore V-contact (remove disabled)"

const val REMOVE_LOCAL_CONTACT_IGNORED_V_CONTACT =
    "removeLocalContact ignored for ZephCore V-contact (remove disabled)"
