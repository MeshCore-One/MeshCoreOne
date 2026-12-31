@file:Suppress("TooManyFunctions", "LargeClass", "MagicNumber", "LongParameterList")

package one.meshcore.rust

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.DeviceDto
import one.meshcore.meshcore.NeighboursResponse
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.LPPValue
import one.meshcore.remotenode.testNeighboursResponse
import one.meshcore.remotenode.testOwnerInfoResponse
import one.meshcore.remotenode.testStatusResponse
import one.meshcore.remotenode.testTelemetryResponse
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkListener
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

sealed interface HandshakeBehavior {
    data object Normal : HandshakeBehavior
    data class Stall(val firstFrameSent: CompletableDeferred<Unit> = CompletableDeferred()) : HandshakeBehavior
    data class DropOnFirstWrite(val reason: LinkDropReason = LinkDropReason.CONNECTION_LOST) : HandshakeBehavior
}

sealed interface LoginWireReply {
    data class Success(
        val isAdmin: Boolean = true,
        val permissions: Int = 3,
        val firmwareLevel: Int = 1,
        val prefix: ByteArray? = null,
    ) : LoginWireReply
    data class Fail(val prefix: ByteArray? = null) : LoginWireReply
    data class DeviceError(val code: Int) : LoginWireReply
    data class NoReply(val suggestedTimeoutMs: UInt = 1_000u) : LoginWireReply
    data class Deferred(val deferred: CompletableDeferred<LoginWireReply>, val suggestedTimeoutMs: UInt = 10_000u) :
        LoginWireReply
}

sealed interface StatusWireReply {
    data class Response(val status: StatusResponse) : StatusWireReply
    data class RawPayload(val payload: ByteArray, val prefix: ByteArray? = null) : StatusWireReply
    data class DeviceError(val code: Int) : StatusWireReply
    data class NoReply(val suggestedTimeoutMs: UInt = 1_000u) : StatusWireReply
    data class Deferred(val deferred: CompletableDeferred<StatusResponse>) : StatusWireReply
}

sealed interface TelemetryWireReply {
    data class Response(val telemetry: TelemetryResponse) : TelemetryWireReply
    data class RawLpp(val lppBytes: ByteArray, val prefix: ByteArray? = null) : TelemetryWireReply
    data class DeviceError(val code: Int) : TelemetryWireReply
    data class NoReply(val suggestedTimeoutMs: UInt = 1_000u) : TelemetryWireReply
    data class Deferred(val deferred: CompletableDeferred<TelemetryResponse>) : TelemetryWireReply
}

sealed interface OwnerInfoWireReply {
    data class Response(val ownerInfo: OwnerInfoResponse) : OwnerInfoWireReply
    data class DeviceError(val code: Int) : OwnerInfoWireReply
    data class NoReply(val suggestedTimeoutMs: UInt = 1_000u) : OwnerInfoWireReply
    data class Deferred(val deferred: CompletableDeferred<OwnerInfoResponse>) : OwnerInfoWireReply
}

sealed interface NeighboursWireReply {
    data class Response(val neighbours: NeighboursResponse) : NeighboursWireReply
    data class DeviceError(val code: Int) : NeighboursWireReply
    data class NoReply(val suggestedTimeoutMs: UInt = 1_000u) : NeighboursWireReply
    data class Deferred(val deferred: CompletableDeferred<NeighboursResponse>) : NeighboursWireReply
}

sealed interface CliWireReply {
    data class AckOnly(val suggestedTimeoutMs: UInt = 1_000u) : CliWireReply
    data class DeviceError(val code: Int) : CliWireReply
    data class Reply(val text: String, val senderPrefix: ByteArray? = null) : CliWireReply
}

sealed interface RadioCliWireReply {
    data class Reply(val text: String) : RadioCliWireReply
    data class DeviceError(val code: Int) : RadioCliWireReply
    data object NoReply : RadioCliWireReply
}

class TestMeshLink(
    publicKey: ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0x01 },
    val nodeName: String = "TestRadio",
    val firmwareVersion: Int = DEFAULT_FIRMWARE_VERSION,
    val firmwareVersionString: String = DEFAULT_FIRMWARE_VERSION_STRING,
    val manufacturerName: String = DEFAULT_MANUFACTURER_NAME,
    val buildDate: String = DEFAULT_BUILD_DATE,
    val maxContacts: Int = DEFAULT_MAX_CONTACTS,
    val maxChannels: Int = DEFAULT_MAX_CHANNELS,
    val unixSecs: UInt = DEFAULT_UNIX_SECS,
    val batteryMillivolts: Int = DEFAULT_BATTERY_MV,
    initialContacts: List<ContactDto> = emptyList(),
    initialChannels: Map<Int, Pair<String, ByteArray>> = mapOf(0 to ("Public" to PUBLIC_CHANNEL_SECRET)),
    val emitDeliveryAck: Boolean = false,
    val defaultRemoteKey: ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xAA.toByte() },
    @Volatile var connectGate: CompletableDeferred<Unit>? = null,
    @Volatile var failConnectWith: Throwable? = null,
    @Volatile var handshakeBehavior: HandshakeBehavior = HandshakeBehavior.Normal,
    val clientRepeat: Boolean? = null,
    val pathHashMode: Int? = null,
) : MeshLink {
    private val activePublicKey = publicKey.copyOf()
    private val listenerRef = AtomicReference<MeshLinkListener?>(null)
    private val connectedFlag = AtomicBoolean(false)
    private val connectCalls = AtomicInteger(0)
    private val inboundLock = Any()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private val pendingImmediatePushCount = AtomicInteger(0)
    private val pendingReqJob = AtomicReference<Job?>(null)
    private val contactsList = CopyOnWriteArrayList(
        initialContacts.map { c ->
            if (c.lastModified > 0L) c else c.copy(lastModified = unixSecs.toLong())
        },
    )
    private val channelsMap = ConcurrentHashMap(initialChannels)
    private val pendingMessages = ConcurrentLinkedQueue<ByteArray>()
    private val tagCounter = AtomicInteger(0x100)
    private val cliTsCounter = AtomicInteger(unixSecs.toInt() + 10)
    private val statusCallCounter = AtomicInteger(0)
    private val telemetryCallCounter = AtomicInteger(0)
    private val ownerInfoCallCounter = AtomicInteger(0)
    private val neighboursCallCounter = AtomicInteger(0)
    private val loginCallCounter = AtomicInteger(0)

    val sentFrames = CopyOnWriteArrayList<ByteArray>()
    val disconnectCount = AtomicInteger(0)
    val connectCount: Int get() = connectCalls.get()
    val sendLoginCalls = CopyOnWriteArrayList<Pair<ByteArray, String>>()
    val sendCommandCalls = CopyOnWriteArrayList<Pair<ByteArray, String>>()
    val requestStatusCalls = CopyOnWriteArrayList<ByteArray>()
    val requestTelemetryCalls = CopyOnWriteArrayList<ByteArray>()
    val requestOwnerInfoCalls = CopyOnWriteArrayList<ByteArray>()
    val requestNeighboursCalls = CopyOnWriteArrayList<Pair<Int, Int>>()
    val resetPathPublicKeys = CopyOnWriteArrayList<ByteArray>()
    val getMessageCalls = CopyOnWriteArrayList<Unit>()
    val customVars = ConcurrentHashMap<String, String>()

    @Volatile
    var manualAddContacts: Boolean = false

    @Volatile
    var autoAddConfig: Byte = 0

    @Volatile
    var autoAddMaxHops: Byte = 0

    @Volatile
    var onRadioCli: (suspend (command: String) -> RadioCliWireReply)? = null

    @Volatile
    var onPathDiscovery: (suspend (destKey: ByteArray) -> List<ByteArray>)? = null

    @Volatile
    var commandInterceptor: (suspend (cmd: Int, frame: ByteArray) -> List<ByteArray>?)? = null

    @Volatile
    var statusResponse: StatusResponse = testStatusResponse(publicKey = defaultRemoteKey)

    @Volatile
    var statusErrorCode: Int? = null

    @Volatile
    var statusTimeout: Boolean = false

    @Volatile
    var onRequestStatus: (suspend (callIndex: Int, destKey: ByteArray) -> StatusWireReply)? = null

    @Volatile
    var telemetryResponse: TelemetryResponse = testTelemetryResponse(publicKey = defaultRemoteKey)

    @Volatile
    var telemetryErrorCode: Int? = null

    @Volatile
    var telemetryTimeout: Boolean = false

    @Volatile
    var onRequestTelemetry: (suspend (callIndex: Int, destKey: ByteArray) -> TelemetryWireReply)? = null

    @Volatile
    var ownerInfoResponse: OwnerInfoResponse = testOwnerInfoResponse()

    @Volatile
    var ownerInfoErrorCode: Int? = null

    @Volatile
    var ownerInfoTimeout: Boolean = false

    @Volatile
    var onRequestOwnerInfo: (suspend (callIndex: Int, destKey: ByteArray) -> OwnerInfoWireReply)? = null

    @Volatile
    var neighboursResponse: NeighboursResponse = testNeighboursResponse(publicKey = defaultRemoteKey)

    @Volatile
    var neighboursErrorCode: Int? = null

    @Volatile
    var neighboursTimeout: Boolean = false

    @Volatile
    var onRequestNeighbours: (suspend (callIndex: Int, count: Int, offset: Int, plen: Int) -> NeighboursWireReply)? =
        null

    @Volatile
    var loginTimeout: Boolean = false

    @Volatile
    var onSendLogin: (suspend (callIndex: Int, destKey: ByteArray, password: String) -> LoginWireReply)? = null

    @Volatile
    var sendCommandErrorCode: Int? = null

    @Volatile
    var onSendCommand: (suspend (destKey: ByteArray, command: String) -> CliWireReply)? = null

    override val isConnected: Boolean get() = connectedFlag.get()

    val hasPendingImmediatePushes: Boolean get() = pendingImmediatePushCount.get() > 0

    override fun setListener(listener: MeshLinkListener?) = listenerRef.set(listener)

    override suspend fun connect() {
        connectCalls.incrementAndGet()
        connectGate?.await()
        failConnectWith?.let { throw it }
        connectedFlag.set(true)
    }

    override suspend fun disconnect() {
        if (connectedFlag.getAndSet(false)) disconnectCount.incrementAndGet()
        clearPendingReqs()
        asyncScope.coroutineContext.cancelChildren()
    }

    private fun clearPendingReqs() {
        pendingReqJob.getAndSet(null)?.cancel()
    }

    private fun deliverInbound(listener: MeshLinkListener?, frame: ByteArray) {
        if (listener == null) return
        val copy = frame.copyOf()
        asyncScope.launch {
            synchronized(inboundLock) {
                if (connectedFlag.get()) listener.onReceived(copy)
            }
        }
    }

    private fun launchImmediatePush(trackAsPendingReq: Boolean = false, action: () -> Unit) {
        pendingImmediatePushCount.incrementAndGet()
        val job = asyncScope.launch { action() }
        if (trackAsPendingReq) pendingReqJob.getAndSet(job)?.cancel()
        job.invokeOnCompletion {
            if (trackAsPendingReq) pendingReqJob.compareAndSet(job, null)
            pendingImmediatePushCount.decrementAndGet()
        }
    }

    fun pushFrame(frame: ByteArray) {
        deliverInbound(listenerRef.get(), frame)
    }

    fun pushQueuedMessage(frame: ByteArray) {
        pendingMessages.add(frame)
        deliverInbound(listenerRef.get(), byteArrayOf(PUSH_MSG_WAITING))
    }

    fun emitCliResponse(text: String, senderPrefix: ByteArray = defaultRemoteKey.copyOf(PREFIX_LENGTH)) {
        val ts = cliTsCounter.incrementAndGet().toUInt()
        pushQueuedMessage(cliMessageFrame(senderPrefix.copyOf(PREFIX_LENGTH), text, ts))
    }

    fun drop(reason: LinkDropReason = LinkDropReason.CONNECTION_LOST) {
        connectedFlag.set(false)
        clearPendingReqs()
        listenerRef.get()?.onDisconnected(reason)
    }

    fun radioTraffic(): String = listOf(
        "commands" to sendCommandCalls.size,
        "owner" to requestOwnerInfoCalls.size,
        "logins" to sendLoginCalls.size,
        "status" to requestStatusCalls.size,
        "telemetry" to requestTelemetryCalls.size,
        "neighbours" to requestNeighboursCalls.size,
    ).joinToString(" ") { (name, count) -> "$name=$count" }

    override suspend fun writeFrame(bytes: ByteArray): Boolean {
        val frame = bytes.copyOf()
        sentFrames.add(frame)
        when (val behavior = handshakeBehavior) {
            is HandshakeBehavior.Stall -> {
                behavior.firstFrameSent.complete(Unit)
                return true
            }
            is HandshakeBehavior.DropOnFirstWrite -> {
                if (connectedFlag.compareAndSet(true, false)) {
                    asyncScope.launch { listenerRef.get()?.onDisconnected(behavior.reason) }
                }
                return true
            }
            HandshakeBehavior.Normal -> Unit
        }
        if (frame.isEmpty()) return true
        val cmd = frame[0].toInt() and 0xFF
        val listener = listenerRef.get() ?: return true
        commandInterceptor?.invoke(cmd, frame)?.let {
            it.forEach { reply -> deliverInbound(listener, reply) }
            return true
        }
        when (cmd) {
            CMD_APP_START -> deliverInbound(listener, selfInfoFrame(activePublicKey, nodeName, manualAddContacts))
            CMD_DEVICE_QUERY -> deliverInbound(
                listener,
                deviceInfoFrame(
                    firmwareVersion = firmwareVersion,
                    maxContacts = maxContacts,
                    maxChannels = maxChannels,
                    buildDate = buildDate,
                    manufacturerName = manufacturerName,
                    firmwareVersionString = firmwareVersionString,
                    clientRepeat = clientRepeat ?: if (pathHashMode != null) false else null,
                    pathHashMode = pathHashMode,
                ),
            )
            CMD_GET_TIME -> deliverInbound(listener, byteArrayOf(RESP_CURR_TIME) + u32Le(unixSecs))
            CMD_EXPORT_PRIVATE_KEY -> deliverInbound(listener, byteArrayOf(RESP_DISABLED))
            CMD_GET_CONTACTS -> handleGetContacts(frame, listener)
            CMD_GET_CONTACT_BY_KEY -> {
                val pk = frame.takeIf { it.size >= 1 + PUBLIC_KEY_LENGTH }?.copyOfRange(1, 1 + PUBLIC_KEY_LENGTH)
                val contact = pk?.let { key -> contactsList.firstOrNull { it.publicKey.contentEquals(key) } }
                deliverInbound(
                    listener,
                    when {
                        pk == null -> byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG)
                        contact != null -> contactFrame(contact)
                        else -> byteArrayOf(RESP_ERR, ERR_NOT_FOUND)
                    },
                )
            }
            CMD_ADD_UPDATE_CONTACT -> handleAddUpdateContact(frame, listener)
            CMD_REMOVE_CONTACT -> handleRemoveContact(frame, listener)
            CMD_GET_CHANNEL -> {
                val idx = if (frame.size > 1) frame[1].toInt() and 0xFF else 0
                if (idx >= maxChannels) {
                    deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_NOT_FOUND))
                } else {
                    val (name, secret) = channelsMap[idx] ?: ("" to ByteArray(16))
                    deliverInbound(listener, channelInfoFrame(idx.toByte(), name, secret))
                }
            }
            CMD_SET_CHANNEL -> handleSetChannel(frame, listener)
            CMD_GET_MESSAGE -> {
                getMessageCalls.add(Unit)
                deliverInbound(listener, pendingMessages.poll() ?: byteArrayOf(RESP_NO_MORE_MESSAGES))
            }
            CMD_GET_BATTERY -> deliverInbound(listener, byteArrayOf(RESP_BATTERY) + u16Le(batteryMillivolts.toUShort()))
            CMD_RESET_PATH -> handleResetPath(frame, listener)
            CMD_GET_CUSTOM_VARS -> {
                val raw = customVars.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
                deliverInbound(listener, byteArrayOf(RESP_CUSTOM_VARS) + raw.encodeToByteArray())
            }
            CMD_SET_CUSTOM_VAR -> handleSetCustomVar(frame, listener)
            CMD_SET_AUTOADD_CONFIG -> {
                if (frame.size > 1) autoAddConfig = frame[1]
                if (frame.size > 2) autoAddMaxHops = frame[2]
                deliverInbound(listener, byteArrayOf(RESP_OK))
            }
            CMD_GET_AUTOADD_CONFIG -> deliverInbound(
                listener,
                byteArrayOf(RESP_AUTOADD_CONFIG, autoAddConfig, autoAddMaxHops),
            )
            CMD_RUN_CLI -> handleRadioCli(frame, listener)
            CMD_PATH_DISCOVERY -> {
                clearPendingReqs()
                val destKey = if (frame.size >= 2 + PUBLIC_KEY_LENGTH) {
                    frame.copyOfRange(2, 2 + PUBLIC_KEY_LENGTH)
                } else {
                    ByteArray(0)
                }
                val replies = onPathDiscovery?.invoke(destKey) ?: listOf(sentFrame(nextTag(), DEFAULT_TIMEOUT_MS))
                replies.forEach { reply -> deliverInbound(listener, reply) }
            }
            CMD_SEND_TEXT -> handleSendText(frame, listener)
            CMD_SEND_LOGIN -> handleSendLogin(frame, listener)
            CMD_SEND_STATUS_REQ -> handleStatusRequest(frame, listener)
            CMD_GET_TELEMETRY -> handleTelemetryRequest(frame, listener)
            CMD_BINARY_REQ -> handleBinaryRequest(frame, listener)
            CMD_SEND_TRACE, CMD_SEND_ANON_REQ -> deliverInbound(listener, sentFrame(nextTag(), DEFAULT_TIMEOUT_MS))
            CMD_GET_STATS -> {
                val statsType = frame.getOrElse(1) { 0 }
                deliverInbound(listener, byteArrayOf(RESP_STATS, statsType) + ByteArray(16))
            }
            CMD_GET_DEFAULT_FLOOD_SCOPE -> deliverInbound(listener, byteArrayOf(RESP_DEFAULT_FLOOD_SCOPE))
            CMD_REBOOT, CMD_FACTORY_RESET -> deliverInbound(listener, byteArrayOf(RESP_OK))
            CMD_SEND_CHANNEL_MSG,
            CMD_SET_TIME,
            CMD_SEND_ADVERT,
            CMD_SET_NAME,
            CMD_SET_RADIO,
            CMD_SET_TX_POWER,
            CMD_SET_COORDINATES,
            CMD_SHARE_CONTACT,
            CMD_IMPORT_PRIVATE_KEY,
            CMD_SEND_LOGOUT,
            CMD_SET_DEVICE_PIN,
            CMD_SET_OTHER_PARAMS,
            CMD_SET_FLOOD_SCOPE,
            CMD_SEND_CONTROL_DATA,
            CMD_SET_PATH_HASH_MODE,
            CMD_SEND_CHANNEL_DATA,
            CMD_SET_DEFAULT_FLOOD_SCOPE,
            -> deliverInbound(listener, byteArrayOf(RESP_OK))
            else -> deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_UNSUPPORTED_CMD))
        }
        return true
    }

    private fun handleGetContacts(frame: ByteArray, listener: MeshLinkListener) {
        val since = if (frame.size >= 5) {
            ByteBuffer.wrap(frame, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.toUInt()
        } else {
            0u
        }
        val snapshot = contactsList.toList()
        deliverInbound(listener, byteArrayOf(RESP_CONTACTS_START) + u32Le(snapshot.size.toUInt()))
        var mostRecentLastMod = 0u
        for (contact in snapshot) {
            val lastMod = contact.lastModified.coerceAtLeast(0L).toUInt()
            if (lastMod > since) {
                deliverInbound(listener, contactFrame(contact))
                if (lastMod > mostRecentLastMod) mostRecentLastMod = lastMod
            }
        }
        deliverInbound(listener, byteArrayOf(RESP_END_OF_CONTACTS) + u32Le(mostRecentLastMod))
    }

    private fun handleAddUpdateContact(frame: ByteArray, listener: MeshLinkListener) {
        if (frame.size < 1 + PUBLIC_KEY_LENGTH + 3) {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG))
            return
        }
        val pk = frame.copyOfRange(1, 1 + PUBLIC_KEY_LENGTH)
        val type = frame[1 + PUBLIC_KEY_LENGTH].toInt() and 0xFF
        val flags = frame[2 + PUBLIC_KEY_LENGTH].toInt() and 0xFF
        val outPathLen = frame[3 + PUBLIC_KEY_LENGTH].toInt() and 0xFF
        val outPath = if (frame.size >= 4 + PUBLIC_KEY_LENGTH + 64) {
            frame.copyOfRange(4 + PUBLIC_KEY_LENGTH, 4 + PUBLIC_KEY_LENGTH + 64)
        } else {
            ByteArray(0)
        }
        val nameEnd = minOf(frame.size, 4 + PUBLIC_KEY_LENGTH + 64 + 32)
        val name = if (frame.size > 4 + PUBLIC_KEY_LENGTH + 64) {
            frame.copyOfRange(4 + PUBLIC_KEY_LENGTH + 64, nameEnd).takeWhile { it != 0.toByte() }.toByteArray()
                .decodeToString()
        } else {
            ""
        }
        val idx = contactsList.indexOfFirst { it.publicKey.contentEquals(pk) }
        if (idx >= 0) {
            contactsList[idx] = contactsList[idx].copy(
                name = name.ifEmpty { contactsList[idx].name },
                typeRawValue = type,
                flags = flags,
                outPathLength = outPathLen,
                outPath = outPath,
                lastModified = unixSecs.toLong(),
            )
        } else {
            contactsList.add(
                ContactDto(
                    id = Uuid.random(),
                    radioID = Uuid.random(),
                    publicKey = pk,
                    name = name,
                    typeRawValue = type,
                    flags = flags,
                    outPathLength = outPathLen,
                    outPath = outPath,
                    lastAdvertTimestamp = unixSecs.toLong(),
                    latitude = 0.0,
                    longitude = 0.0,
                    lastModified = unixSecs.toLong(),
                    isBlocked = false,
                    isMuted = false,
                    isFavorite = false,
                    unreadCount = 0,
                ),
            )
        }
        deliverInbound(listener, byteArrayOf(RESP_OK))
    }

    private fun handleRemoveContact(frame: ByteArray, listener: MeshLinkListener) {
        if (frame.size >= 1 + PUBLIC_KEY_LENGTH) {
            val pk = frame.copyOfRange(1, 1 + PUBLIC_KEY_LENGTH)
            contactsList.removeIf { it.publicKey.contentEquals(pk) }
        }
        deliverInbound(listener, byteArrayOf(RESP_OK))
    }

    private fun handleSetChannel(frame: ByteArray, listener: MeshLinkListener) {
        if (frame.size < 2 + 32 + 16) {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG))
            return
        }
        val idx = frame[1].toInt() and 0xFF
        if (idx >= maxChannels) {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_NOT_FOUND))
            return
        }
        val name = frame.copyOfRange(2, 34).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
        val secret = frame.copyOfRange(34, 50)
        channelsMap[idx] = name to secret
        deliverInbound(listener, byteArrayOf(RESP_OK))
    }

    private fun handleResetPath(frame: ByteArray, listener: MeshLinkListener) {
        if (frame.size < 1 + PUBLIC_KEY_LENGTH) {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG))
            return
        }
        val pk = frame.copyOfRange(1, 1 + PUBLIC_KEY_LENGTH)
        resetPathPublicKeys.add(pk)
        val idx = contactsList.indexOfFirst { it.publicKey.contentEquals(pk) }
        if (idx >= 0) {
            contactsList[idx] = contactsList[idx].copy(outPathLength = FLOOD_PATH_LENGTH, outPath = ByteArray(0))
            deliverInbound(listener, byteArrayOf(RESP_OK))
        } else {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_NOT_FOUND))
        }
    }

    private fun handleSetCustomVar(frame: ByteArray, listener: MeshLinkListener) {
        val payload = frame.copyOfRange(1, frame.size).decodeToString()
        val split = payload.indexOf(':')
        if (split > 0) {
            customVars[payload.substring(0, split)] = payload.substring(split + 1)
            deliverInbound(listener, byteArrayOf(RESP_OK))
        } else {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG))
        }
    }

    private suspend fun handleRadioCli(frame: ByteArray, listener: MeshLinkListener) {
        val raw = frame.copyOfRange(1, frame.size).decodeToString()
        val trimmed = raw.trimStart(' ')
        val (prefix, body) = if (trimmed.length > 4 && trimmed[2] == '|') {
            trimmed.substring(0, 3) to trimmed.substring(3).trim()
        } else {
            "" to trimmed.trim()
        }
        when (val reply = onRadioCli?.invoke(body) ?: RadioCliWireReply.Reply("OK")) {
            is RadioCliWireReply.Reply -> {
                val wireText = if (prefix.isNotEmpty() && !reply.text.startsWith(prefix)) {
                    prefix + reply.text
                } else {
                    reply.text
                }
                deliverInbound(listener, byteArrayOf(RESP_CLI_REPLY) + wireText.encodeToByteArray())
            }
            is RadioCliWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            RadioCliWireReply.NoReply -> Unit
        }
    }

    private suspend fun handleSendText(frame: ByteArray, listener: MeshLinkListener) {
        if (frame.size < 13) {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG))
            return
        }
        val textType = frame[1].toInt() and 0xFF
        val attempt = frame[2].toInt() and 0xFF
        val ts = ByteBuffer.wrap(frame, 3, 4).order(ByteOrder.LITTLE_ENDIAN).int.toUInt()
        val prefix = frame.copyOfRange(7, 13)
        val text = frame.copyOfRange(13, frame.size).decodeToString()
        if (textType != TEXT_TYPE_CLI_DATA) {
            val ack = computeWireAckHash(ts, attempt, text, activePublicKey)
            deliverInbound(listener, sentFrame(ack, DEFAULT_SENT_TIMEOUT_MS))
            if (emitDeliveryAck) {
                launchImmediatePush { deliverInbound(listener, byteArrayOf(PUSH_ACK) + ack + byteArrayOf(10, 0, 0, 0)) }
            }
            return
        }
        val fullKey = contactsList.firstOrNull { it.publicKey.startsWith(prefix) }?.publicKey ?: prefix
        sendCommandCalls.add(fullKey to text)
        val reply = onSendCommand?.invoke(fullKey, text)
            ?: sendCommandErrorCode?.let { CliWireReply.DeviceError(it) }
            ?: CliWireReply.AckOnly(DEFAULT_TIMEOUT_MS)
        when (reply) {
            is CliWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            is CliWireReply.AckOnly -> deliverInbound(listener, sentFrame(ByteArray(4), reply.suggestedTimeoutMs))
            is CliWireReply.Reply -> {
                deliverInbound(listener, sentFrame(ByteArray(4), DEFAULT_TIMEOUT_MS))
                launchImmediatePush { emitCliResponse(reply.text, reply.senderPrefix ?: prefix) }
            }
        }
    }

    private fun sendImmediatePush(
        listener: MeshLinkListener,
        tag: ByteArray,
        timeoutMs: UInt,
        build: () -> ByteArray?,
    ) {
        clearPendingReqs()
        deliverInbound(listener, sentFrame(tag, timeoutMs))
        launchImmediatePush(trackAsPendingReq = true) { build()?.let { deliverInbound(listener, it) } }
    }

    private fun sendDeferredPush(
        listener: MeshLinkListener,
        tag: ByteArray,
        timeoutMs: UInt,
        deliver: suspend () -> ByteArray?,
    ) {
        clearPendingReqs()
        deliverInbound(listener, sentFrame(tag, timeoutMs))
        val job = asyncScope.launch { deliver()?.let { deliverInbound(listener, it) } }
        pendingReqJob.getAndSet(job)?.cancel()
        job.invokeOnCompletion { pendingReqJob.compareAndSet(job, null) }
    }

    private suspend fun handleSendLogin(frame: ByteArray, listener: MeshLinkListener) {
        val destKey = frame.copyOfRange(1, minOf(frame.size, 1 + PUBLIC_KEY_LENGTH))
        val password = if (frame.size > 1 + PUBLIC_KEY_LENGTH) {
            frame.copyOfRange(1 + PUBLIC_KEY_LENGTH, frame.size).decodeToString()
        } else {
            ""
        }
        sendLoginCalls.add(destKey to password)
        val reply = onSendLogin?.invoke(loginCallCounter.incrementAndGet(), destKey, password)
            ?: if (loginTimeout) LoginWireReply.NoReply(DEFAULT_TIMEOUT_MS) else LoginWireReply.Success()
        val tag = destKey.copyOf(4)
        fun encodeLoginPush(resolved: LoginWireReply): ByteArray? = when (resolved) {
            is LoginWireReply.Success -> loginSuccessFrame(
                resolved.prefix ?: destKey.copyOf(PREFIX_LENGTH),
                resolved.isAdmin,
                resolved.permissions,
                resolved.firmwareLevel,
                unixSecs,
            )
            is LoginWireReply.Fail -> byteArrayOf(PUSH_LOGIN_FAIL) + (resolved.prefix ?: destKey.copyOf(PREFIX_LENGTH))
            else -> null
        }
        when (reply) {
            is LoginWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            is LoginWireReply.NoReply -> {
                clearPendingReqs()
                deliverInbound(listener, sentFrame(tag, reply.suggestedTimeoutMs))
            }
            is LoginWireReply.Success, is LoginWireReply.Fail -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                encodeLoginPush(reply)
            }
            is LoginWireReply.Deferred -> sendDeferredPush(listener, tag, reply.suggestedTimeoutMs) {
                encodeLoginPush(reply.deferred.await())
            }
        }
    }

    private suspend fun handleStatusRequest(frame: ByteArray, listener: MeshLinkListener) {
        val destKey = frame.copyOfRange(1, minOf(frame.size, 1 + PUBLIC_KEY_LENGTH))
        requestStatusCalls.add(destKey)
        val reply = onRequestStatus?.invoke(statusCallCounter.incrementAndGet(), destKey)
            ?: statusErrorCode?.let { StatusWireReply.DeviceError(it) }
            ?: if (statusTimeout) {
                StatusWireReply.NoReply(DEFAULT_TIMEOUT_MS)
            } else {
                StatusWireReply.Response(statusResponse)
            }
        val tag = nextTag()
        when (reply) {
            is StatusWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            is StatusWireReply.NoReply -> deliverInbound(listener, sentFrame(tag, reply.suggestedTimeoutMs))
            is StatusWireReply.Response -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                statusFrame(reply.status)
            }
            is StatusWireReply.RawPayload -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                val pfx = reply.prefix ?: destKey.copyOf(PREFIX_LENGTH)
                byteArrayOf(PUSH_STATUS_RESPONSE, 0x00) + pfx + reply.payload
            }
            is StatusWireReply.Deferred -> sendDeferredPush(listener, tag, LONG_TIMEOUT_MS) {
                statusFrame(reply.deferred.await())
            }
        }
    }

    private suspend fun handleTelemetryRequest(frame: ByteArray, listener: MeshLinkListener) {
        val destKey = frame.copyOfRange(4, minOf(frame.size, 4 + PUBLIC_KEY_LENGTH))
        requestTelemetryCalls.add(destKey)
        val reply = onRequestTelemetry?.invoke(telemetryCallCounter.incrementAndGet(), destKey)
            ?: telemetryErrorCode?.let { TelemetryWireReply.DeviceError(it) }
            ?: if (telemetryTimeout) {
                TelemetryWireReply.NoReply(DEFAULT_TIMEOUT_MS)
            } else {
                TelemetryWireReply.Response(telemetryResponse)
            }
        val tag = nextTag()
        when (reply) {
            is TelemetryWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            is TelemetryWireReply.NoReply -> deliverInbound(listener, sentFrame(tag, reply.suggestedTimeoutMs))
            is TelemetryWireReply.Response -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                telemetryFrame(reply.telemetry)
            }
            is TelemetryWireReply.RawLpp -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                val pfx = reply.prefix ?: destKey.copyOf(PREFIX_LENGTH)
                byteArrayOf(PUSH_TELEMETRY_RESPONSE, 0x00) + pfx + reply.lppBytes
            }
            is TelemetryWireReply.Deferred -> sendDeferredPush(listener, tag, LONG_TIMEOUT_MS) {
                telemetryFrame(reply.deferred.await())
            }
        }
    }

    private suspend fun handleBinaryRequest(frame: ByteArray, listener: MeshLinkListener) {
        if (frame.size < 34) {
            deliverInbound(listener, byteArrayOf(RESP_ERR, ERR_ILLEGAL_ARG))
            return
        }
        val destKey = frame.copyOfRange(1, 33)
        when (frame[33].toInt() and 0xFF) {
            BINARY_REQ_OWNER_INFO -> handleOwnerInfo(destKey, listener)
            BINARY_REQ_NEIGHBOURS -> handleNeighbours(frame, listener)
            else -> deliverInbound(listener, sentFrame(nextTag(), DEFAULT_TIMEOUT_MS))
        }
    }

    private suspend fun handleOwnerInfo(destKey: ByteArray, listener: MeshLinkListener) {
        requestOwnerInfoCalls.add(destKey)
        val reply = onRequestOwnerInfo?.invoke(ownerInfoCallCounter.incrementAndGet(), destKey)
            ?: ownerInfoErrorCode?.let { OwnerInfoWireReply.DeviceError(it) }
            ?: if (ownerInfoTimeout) {
                OwnerInfoWireReply.NoReply(DEFAULT_TIMEOUT_MS)
            } else {
                OwnerInfoWireReply.Response(ownerInfoResponse)
            }
        val tag = nextTag()
        when (reply) {
            is OwnerInfoWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            is OwnerInfoWireReply.NoReply -> deliverInbound(listener, sentFrame(tag, reply.suggestedTimeoutMs))
            is OwnerInfoWireReply.Response -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                binaryResponseFrame(tag, ownerInfoPayload(reply.ownerInfo))
            }
            is OwnerInfoWireReply.Deferred -> sendDeferredPush(listener, tag, LONG_TIMEOUT_MS) {
                binaryResponseFrame(tag, ownerInfoPayload(reply.deferred.await()))
            }
        }
    }

    private suspend fun handleNeighbours(frame: ByteArray, listener: MeshLinkListener) {
        val count = if (frame.size > 35) frame[35].toInt() and 0xFF else 15
        val offset = if (frame.size > 37) (frame[36].toInt() and 0xFF) or ((frame[37].toInt() and 0xFF) shl 8) else 0
        val plen = if (frame.size > 39) frame[39].toInt() and 0xFF else PREFIX_LENGTH
        requestNeighboursCalls.add(count to offset)
        val reply = onRequestNeighbours?.invoke(neighboursCallCounter.incrementAndGet(), count, offset, plen)
            ?: neighboursErrorCode?.let { NeighboursWireReply.DeviceError(it) }
            ?: if (neighboursTimeout) {
                NeighboursWireReply.NoReply(DEFAULT_TIMEOUT_MS)
            } else {
                NeighboursWireReply.Response(neighboursResponse)
            }
        val tag = nextTag()
        when (reply) {
            is NeighboursWireReply.DeviceError -> deliverInbound(listener, byteArrayOf(RESP_ERR, reply.code.toByte()))
            is NeighboursWireReply.NoReply -> deliverInbound(listener, sentFrame(tag, reply.suggestedTimeoutMs))
            is NeighboursWireReply.Response -> sendImmediatePush(listener, tag, DEFAULT_TIMEOUT_MS) {
                binaryResponseFrame(tag, neighboursPayload(reply.neighbours, plen))
            }
            is NeighboursWireReply.Deferred -> sendDeferredPush(listener, tag, LONG_TIMEOUT_MS) {
                binaryResponseFrame(tag, neighboursPayload(reply.deferred.await(), plen))
            }
        }
    }

    private fun nextTag(): ByteArray = u32Le(tagCounter.incrementAndGet().toUInt())

    companion object {
        const val PUBLIC_KEY_LENGTH: Int = 32
        const val PREFIX_LENGTH: Int = 6
        const val FLOOD_PATH_LENGTH: Int = 0xFF
        const val DEFAULT_FIRMWARE_VERSION: Int = 10
        const val DEFAULT_FIRMWARE_VERSION_STRING: String = "1.11.0"
        const val DEFAULT_MANUFACTURER_NAME: String = "TestRadio"
        const val DEFAULT_BUILD_DATE: String = "2026-01-01"
        const val DEFAULT_MAX_CONTACTS: Int = 100
        const val DEFAULT_MAX_CHANNELS: Int = 4
        const val DEFAULT_UNIX_SECS: UInt = 1_700_000_000u
        const val DEFAULT_BATTERY_MV: Int = 4_050
        const val DEFAULT_TIMEOUT_MS: UInt = 1_000u
        const val DEFAULT_SENT_TIMEOUT_MS: UInt = 10_000u
        const val LONG_TIMEOUT_MS: UInt = 30_000u

        const val CMD_APP_START: Int = 0x01
        const val CMD_SEND_TEXT: Int = 0x02
        const val CMD_SEND_CHANNEL_MSG: Int = 0x03
        const val CMD_GET_CONTACTS: Int = 0x04
        const val CMD_GET_TIME: Int = 0x05
        const val CMD_SET_TIME: Int = 0x06
        const val CMD_SEND_ADVERT: Int = 0x07
        const val CMD_SET_NAME: Int = 0x08
        const val CMD_ADD_UPDATE_CONTACT: Int = 0x09
        const val CMD_GET_MESSAGE: Int = 0x0A
        const val CMD_SET_RADIO: Int = 0x0B
        const val CMD_SET_TX_POWER: Int = 0x0C
        const val CMD_RESET_PATH: Int = 0x0D
        const val CMD_SET_COORDINATES: Int = 0x0E
        const val CMD_REMOVE_CONTACT: Int = 0x0F
        const val CMD_SHARE_CONTACT: Int = 0x10
        const val CMD_REBOOT: Int = 0x13
        const val CMD_GET_BATTERY: Int = 0x14
        const val CMD_DEVICE_QUERY: Int = 0x16
        const val CMD_EXPORT_PRIVATE_KEY: Int = 0x17
        const val CMD_IMPORT_PRIVATE_KEY: Int = 0x18
        const val CMD_SEND_LOGIN: Int = 0x1A
        const val CMD_SEND_STATUS_REQ: Int = 0x1B
        const val CMD_SEND_LOGOUT: Int = 0x1D
        const val CMD_GET_CONTACT_BY_KEY: Int = 0x1E
        const val CMD_GET_CHANNEL: Int = 0x1F
        const val CMD_SET_CHANNEL: Int = 0x20
        const val CMD_SEND_TRACE: Int = 0x24
        const val CMD_SET_DEVICE_PIN: Int = 0x25
        const val CMD_SET_OTHER_PARAMS: Int = 0x26
        const val CMD_GET_TELEMETRY: Int = 0x27
        const val CMD_GET_CUSTOM_VARS: Int = 0x28
        const val CMD_SET_CUSTOM_VAR: Int = 0x29
        const val CMD_BINARY_REQ: Int = 0x32
        const val CMD_FACTORY_RESET: Int = 0x33
        const val CMD_PATH_DISCOVERY: Int = 0x34
        const val CMD_SET_FLOOD_SCOPE: Int = 0x36
        const val CMD_SEND_CONTROL_DATA: Int = 0x37
        const val CMD_GET_STATS: Int = 0x38
        const val CMD_SEND_ANON_REQ: Int = 0x39
        const val CMD_SET_AUTOADD_CONFIG: Int = 0x3A
        const val CMD_GET_AUTOADD_CONFIG: Int = 0x3B
        const val CMD_SET_PATH_HASH_MODE: Int = 0x3D
        const val CMD_SEND_CHANNEL_DATA: Int = 0x3E
        const val CMD_SET_DEFAULT_FLOOD_SCOPE: Int = 0x3F
        const val CMD_GET_DEFAULT_FLOOD_SCOPE: Int = 0x40
        const val CMD_RUN_CLI: Int = 0x42

        const val BINARY_REQ_NEIGHBOURS: Int = 0x06
        const val BINARY_REQ_OWNER_INFO: Int = 0x07
        const val TEXT_TYPE_CLI_DATA: Int = 0x01
        const val TEXT_TYPE_SIGNED: Int = 0x02

        const val RESP_OK: Byte = 0x00
        const val RESP_ERR: Byte = 0x01
        const val RESP_CONTACTS_START: Byte = 0x02
        const val RESP_CONTACT: Byte = 0x03
        const val RESP_END_OF_CONTACTS: Byte = 0x04
        const val RESP_SELF_INFO: Byte = 0x05
        const val RESP_SENT: Byte = 0x06
        const val RESP_CONTACT_MSG: Byte = 0x07
        const val RESP_CURR_TIME: Byte = 0x09
        const val RESP_NO_MORE_MESSAGES: Byte = 0x0A
        const val RESP_BATTERY: Byte = 0x0C
        const val RESP_DEVICE_INFO: Byte = 0x0D
        const val RESP_DISABLED: Byte = 0x0F
        const val RESP_CHANNEL_INFO: Byte = 0x12
        const val RESP_CUSTOM_VARS: Byte = 0x15
        const val RESP_STATS: Byte = 0x18
        const val RESP_AUTOADD_CONFIG: Byte = 0x19
        const val RESP_DEFAULT_FLOOD_SCOPE: Byte = 0x1C
        const val RESP_CLI_REPLY: Byte = 0x1D

        const val PUSH_ACK: Byte = 0x82.toByte()
        const val PUSH_MSG_WAITING: Byte = 0x83.toByte()
        const val PUSH_LOGIN_SUCCESS: Byte = 0x85.toByte()
        const val PUSH_LOGIN_FAIL: Byte = 0x86.toByte()
        const val PUSH_STATUS_RESPONSE: Byte = 0x87.toByte()
        const val PUSH_TELEMETRY_RESPONSE: Byte = 0x8B.toByte()
        const val PUSH_BINARY_RESPONSE: Byte = 0x8C.toByte()
        const val PUSH_PATH_DISCOVERY_RESPONSE: Byte = 0x8D.toByte()
        const val PUSH_CONTROL_DATA: Byte = 0x8E.toByte()

        const val ERR_UNSUPPORTED_CMD: Byte = 0x01
        const val ERR_NOT_FOUND: Byte = 0x02
        const val ERR_ILLEGAL_ARG: Byte = 0x04

        private const val COORD_SCALE = 1_000_000.0
        private const val FW_CLIENT_REPEAT_MIN = 9
        private const val FW_PATH_HASH_MODE_MIN = 10
        private const val BUILD_DATE_LEN = 12
        private const val MODEL_NAME_LEN = 40
        private const val VERSION_STR_LEN = 20

        val PUBLIC_CHANNEL_SECRET: ByteArray = byteArrayOf(
            0x8b.toByte(), 0x33, 0x87.toByte(), 0xe9.toByte(), 0xc5.toByte(), 0xcd.toByte(), 0xea.toByte(), 0x6a,
            0xc9.toByte(), 0xe5.toByte(), 0xed.toByte(), 0xba.toByte(), 0xa1.toByte(), 0x15, 0xcd.toByte(), 0x72,
        )

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
            size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)

        private fun leBuf(size: Int, build: ByteBuffer.() -> Unit): ByteArray =
            ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(build).array()

        fun u32Le(v: UInt): ByteArray = leBuf(4) { putInt(v.toInt()) }

        private fun computeWireAckHash(
            timestamp: UInt,
            attempt: Int,
            text: String,
            senderPublicKey: ByteArray,
        ): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(u32Le(timestamp))
            md.update((attempt and 0x03).toByte())
            md.update(text.encodeToByteArray())
            md.update(senderPublicKey)
            return md.digest().copyOf(4)
        }

        private fun u16Le(v: UShort): ByteArray = leBuf(2) { putShort(v.toShort()) }

        private fun i16Le(v: Short): ByteArray = leBuf(2) { putShort(v) }

        fun sentFrame(tag: ByteArray, timeoutMs: UInt): ByteArray =
            byteArrayOf(RESP_SENT, 0x00) + tag.copyOf(4) + u32Le(timeoutMs)

        fun binaryResponseFrame(tag: ByteArray, payload: ByteArray): ByteArray =
            byteArrayOf(PUSH_BINARY_RESPONSE, 0x00) + tag.copyOf(4) + payload

        fun selfInfoFrame(publicKey: ByteArray, name: String, manualAddContacts: Boolean = false): ByteArray {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            return leBuf(58 + nameBytes.size) {
                put(RESP_SELF_INFO).put(0x01).put(20).put(22).put(publicKey)
                position(position() + 11)
                put(if (manualAddContacts) 1 else 0)
                putInt(915_000).putInt(250_000).put(10).put(5).put(nameBytes)
            }
        }

        fun selfInfoFrame(device: DeviceDto): ByteArray {
            val nameBytes = device.nodeName.toByteArray(Charsets.UTF_8)
            return leBuf(58 + nameBytes.size) {
                put(RESP_SELF_INFO).put(0x01).put(device.txPower.toByte()).put(device.maxTxPower.toByte())
                put(device.publicKey)
                putInt((device.latitude * COORD_SCALE).roundToInt())
                putInt((device.longitude * COORD_SCALE).roundToInt())
                put(device.multiAcks.toByte()).put(device.advertLocationPolicy.toByte())
                val tm = (device.telemetryModeBase and 3) or
                    ((device.telemetryModeLoc and 3) shl 2) or
                    ((device.telemetryModeEnv and 3) shl 4)
                put(tm.toByte()).put(if (device.manualAddContacts) 1 else 0)
                putInt(device.frequency.toInt()).putInt(device.bandwidth.toInt())
                put(device.spreadingFactor.toByte()).put(device.codingRate.toByte()).put(nameBytes)
            }
        }

        fun deviceInfoFrame(
            firmwareVersion: Int = DEFAULT_FIRMWARE_VERSION,
            maxContacts: Int = DEFAULT_MAX_CONTACTS,
            maxChannels: Int = DEFAULT_MAX_CHANNELS,
            blePin: UInt = 123_456u,
            buildDate: String = DEFAULT_BUILD_DATE,
            manufacturerName: String = DEFAULT_MANUFACTURER_NAME,
            firmwareVersionString: String = DEFAULT_FIRMWARE_VERSION_STRING,
            clientRepeat: Boolean? = null,
            pathHashMode: Int? = null,
        ): ByteArray {
            val includeClientRepeat = clientRepeat != null && firmwareVersion >= FW_CLIENT_REPEAT_MIN
            val includePathHashMode = pathHashMode != null && firmwareVersion >= FW_PATH_HASH_MODE_MIN
            val extra = (if (includeClientRepeat) 1 else 0) + (if (includePathHashMode) 1 else 0)
            return leBuf(8 + BUILD_DATE_LEN + MODEL_NAME_LEN + VERSION_STR_LEN + extra) {
                put(RESP_DEVICE_INFO).put(firmwareVersion.toByte()).put((maxContacts / 2).coerceIn(0, 255).toByte())
                put(maxChannels.toByte()).putInt(blePin.toInt())
                put(buildDate.toByteArray(Charsets.UTF_8).copyOf(BUILD_DATE_LEN))
                put(manufacturerName.toByteArray(Charsets.UTF_8).copyOf(MODEL_NAME_LEN))
                put(firmwareVersionString.toByteArray(Charsets.UTF_8).copyOf(VERSION_STR_LEN))
                if (includeClientRepeat) put(if (clientRepeat) 1 else 0)
                if (includePathHashMode) put(pathHashMode.toByte())
            }
        }

        fun deviceInfoFrame(device: DeviceDto): ByteArray = deviceInfoFrame(
            firmwareVersion = device.firmwareVersion,
            maxContacts = device.maxContacts,
            maxChannels = device.maxChannels,
            blePin = device.blePin.toUInt(),
            buildDate = device.buildDate,
            manufacturerName = device.manufacturerName,
            firmwareVersionString = device.firmwareVersionString,
            clientRepeat = device.clientRepeat,
            pathHashMode = device.pathHashMode,
        )

        private fun channelInfoFrame(index: Byte, name: String, secret: ByteArray): ByteArray = leBuf(50) {
            put(RESP_CHANNEL_INFO).put(index)
            put(name.toByteArray(Charsets.UTF_8).copyOf(32))
            put(secret.copyOf(16))
        }

        fun contactFrame(contact: ContactDto, code: Byte = RESP_CONTACT): ByteArray = contactFrame(
            code = code,
            publicKey = contact.publicKey,
            name = contact.name,
            typeRawValue = contact.typeRawValue,
            flags = contact.flags,
            outPathLength = contact.outPathLength,
            outPath = contact.outPath,
            lastAdvertTimestamp = contact.lastAdvertTimestamp.toUInt(),
            lastModified = contact.lastModified.toUInt(),
        )

        fun contactFrame(
            code: Byte = RESP_CONTACT,
            publicKey: ByteArray,
            name: String,
            typeRawValue: Int = 1,
            flags: Int = 0,
            outPathLength: Int = FLOOD_PATH_LENGTH,
            outPath: ByteArray = ByteArray(0),
            lastAdvertTimestamp: UInt = DEFAULT_UNIX_SECS,
            lastModified: UInt = DEFAULT_UNIX_SECS,
        ): ByteArray = leBuf(148) {
            put(code).put(publicKey.copyOf(PUBLIC_KEY_LENGTH))
            put(typeRawValue.toByte()).put(flags.toByte()).put(outPathLength.toByte())
            put(outPath.copyOf(64))
            put(name.toByteArray(Charsets.UTF_8).copyOf(32))
            putInt(lastAdvertTimestamp.toInt()).putInt(0).putInt(0).putInt(lastModified.toInt())
        }

        fun roomMessageFrame(
            roomPrefix6: ByteArray,
            timestampSecs: UInt,
            authorPrefix4: ByteArray,
            text: String,
        ): ByteArray = byteArrayOf(RESP_CONTACT_MSG) +
            roomPrefix6.copyOf(PREFIX_LENGTH) +
            byteArrayOf(0x00, TEXT_TYPE_SIGNED.toByte()) +
            u32Le(timestampSecs) +
            authorPrefix4.copyOf(4) +
            text.toByteArray(Charsets.UTF_8)

        private fun cliMessageFrame(prefix: ByteArray, text: String, ts: UInt): ByteArray =
            byteArrayOf(RESP_CONTACT_MSG) + prefix.copyOf(PREFIX_LENGTH) +
                byteArrayOf(FLOOD_PATH_LENGTH.toByte(), TEXT_TYPE_CLI_DATA.toByte()) +
                u32Le(ts) + text.toByteArray(Charsets.UTF_8)

        private fun loginSuccessFrame(
            prefix: ByteArray,
            isAdmin: Boolean,
            permissions: Int,
            firmwareLevel: Int,
            epoch: UInt,
        ): ByteArray = byteArrayOf(PUSH_LOGIN_SUCCESS, if (isAdmin) 0x01 else 0x00) +
            prefix.copyOf(PREFIX_LENGTH) +
            u32Le(epoch) +
            byteArrayOf((permissions and 0xFF).toByte(), (firmwareLevel and 0xFF).toByte())

        private fun statusFrame(status: StatusResponse): ByteArray = leBuf(64) {
            put(PUSH_STATUS_RESPONSE).put(0x00).put(status.publicKeyPrefix.copyOf(PREFIX_LENGTH))
            putShort(status.battery.toShort()).putShort(status.txQueueLength.toShort())
            putShort(status.noiseFloor.toShort()).putShort(status.lastRSSI.toShort())
            putInt(status.packetsReceived.toInt()).putInt(status.packetsSent.toInt())
            putInt(status.airtime.toInt()).putInt(status.uptime.toInt())
            putInt(status.sentFlood.toInt()).putInt(status.sentDirect.toInt())
            putInt(status.receivedFlood.toInt()).putInt(status.receivedDirect.toInt())
            putShort(status.fullEvents.toShort()).putShort((status.lastSNR * 4.0).roundToInt().toShort())
            putShort(status.directDuplicates.toShort()).putShort(status.floodDuplicates.toShort())
            putInt(status.rxAirtime.toInt()).putInt(status.receiveErrors.toInt())
        }

        fun roomStatusPayload(batteryMv: Int = 3_950, postedCount: Int = 0, postPushCount: Int = 0): ByteArray =
            leBuf(52) {
                putShort(batteryMv.toShort())
                position(48)
                putShort(postedCount.toShort()).putShort(postPushCount.toShort())
            }

        private fun telemetryFrame(telemetry: TelemetryResponse): ByteArray {
            val raw = if (telemetry.rawData.isNotEmpty()) {
                telemetry.rawData.toByteArray()
            } else {
                val out = ArrayList<Byte>()
                for (point in telemetry.points) {
                    val floatVal = (point.value as? LPPValue.FloatValue)?.value ?: continue
                    if (point.type == LPPSensorType.VOLTAGE) {
                        val scaled = (floatVal * 100.0).roundToInt().coerceIn(0, 65_535)
                        out.add(point.channel.toByte())
                        out.add(0x74)
                        out.add(((scaled ushr 8) and 0xFF).toByte())
                        out.add((scaled and 0xFF).toByte())
                    } else if (point.type == LPPSensorType.TEMPERATURE) {
                        val scaled = (floatVal * 10.0).roundToInt().toShort().toInt()
                        out.add(point.channel.toByte())
                        out.add(0x67)
                        out.add(((scaled ushr 8) and 0xFF).toByte())
                        out.add((scaled and 0xFF).toByte())
                    }
                }
                out.toByteArray()
            }
            return byteArrayOf(PUSH_TELEMETRY_RESPONSE, 0x00) + telemetry.publicKeyPrefix.copyOf(PREFIX_LENGTH) + raw
        }

        private fun ownerInfoPayload(info: OwnerInfoResponse): ByteArray =
            "${info.firmwareVersion.ifEmpty { " " }}\n${info.nodeName}\n${info.ownerInfo}".toByteArray(Charsets.UTF_8)

        private fun neighboursPayload(response: NeighboursResponse, prefixLen: Int): ByteArray {
            val out = ArrayList<Byte>(4 + response.neighbours.size * (prefixLen + 5))
            i16Le(response.totalCount.toShort()).forEach(out::add)
            i16Le(response.neighbours.size.toShort()).forEach(out::add)
            for (n in response.neighbours) {
                n.publicKeyPrefix.copyOf(prefixLen).forEach(out::add)
                u32Le(n.secondsAgo.toUInt()).forEach(out::add)
                out.add((n.snr * 4.0).roundToInt().coerceIn(-128, 127).toByte())
            }
            return out.toByteArray()
        }
    }
}
