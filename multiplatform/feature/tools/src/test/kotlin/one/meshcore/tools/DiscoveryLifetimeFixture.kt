package one.meshcore.tools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime

class DiscoveryLifetimeFixture(scope: CoroutineScope, customStore: ContactStore? = null) : AutoCloseable {
    private val runtime = TestRustRuntime(prefix = "mc1-discovery-lifetime-")
    val store: ContactStore = customStore ?: runtime.contactStore
    var radio: Uuid? = RADIO
    var service: ContactService? = ContactService(
        store,
        now = { 0L },
        engine = runtime.host,
    )
    var events: Flow<DiscoverResponse>? = MutableSharedFlow()
    var clock = 0L
    var sendCalls = 0
    var send: suspend () -> Long = { TAG }
    val workspace = NodeDiscoveryWorkspace(
        scope = scope,
        dependencies = NodeDiscoveryWorkspace.Dependencies(
            sendDiscover = { _, _ ->
                sendCalls++
                send()
            },
            events = { events },
            contactService = { service },
            discoveredNodeStore = { null },
            radioId = { radio },
            isRadioConnected = { service != null },
            maxContacts = { null },
        ),
        nowEpochMillis = { clock },
        scanDurationMs = WINDOW,
    )
    val model = workspace.bind(messages())

    fun messages(failure: String = NODE_DISCOVERY_SCAN_FAILED) = NodeDiscoveryWorkspace.Messages(
        notConnected = { NODE_DISCOVERY_NOT_CONNECTED },
        scanFailed = failure,
        unknownNode = NODE_DISCOVERY_UNKNOWN_NODE,
        contactError = { NODE_DISCOVERY_LOCALIZED_ERROR },
    )

    override fun close() = runtime.close()

    companion object {
        const val TAG = 0x1122_3344L
        const val WINDOW = 5_000L
        val RADIO = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        val OTHER_RADIO = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
        fun result(key: Int = 0x44, name: String = "Hilltop") = NodeDiscoveryResult(
            name = name,
            publicKey = ByteArray(32) { key.toByte() },
            nodeType = ContactType.REPEATER.raw,
            snr = 5.0,
            snrIn = 4.0,
            rssi = -90,
            scanFilter = NodeDiscoveryFilter.REPEATERS,
            receivedAtEpochSeconds = 0L,
        )
        fun response(key: Int = 0x44, tag: Long = TAG): DiscoverResponse = DiscoverResponse(
            nodeType = ContactType.REPEATER.raw,
            snr = 5.0,
            snrIn = 4.0,
            rssi = -90,
            pathLength = 1,
            tag = NodeDiscoveryViewModel.tagToLittleEndianBytes(tag).toImmutableBytes(),
            publicKey = ByteArray(32) { key.toByte() }.toImmutableBytes(),
        )
    }
}

fun Job.completionCause(): Throwable? {
    var cause: Throwable? = null
    invokeOnCompletion { cause = it }
    return cause
}

const val NODE_DISCOVERY_LOCALIZED_ERROR = "Localized error"
const val NODE_DISCOVERY_NOT_CONNECTED = "Localized not connected"
const val NODE_DISCOVERY_SCAN_FAILED = "Localized scan failed"
const val NODE_DISCOVERY_UNKNOWN_NODE = "Localized unknown node"
