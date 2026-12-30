package one.meshcore.remotenode

import one.meshcore.contact.ContactStore
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.NoReplyCommandKind
import uniffi.mc1_ffi.FfiCliTarget
import uniffi.mc1_ffi.parseCliResponse
import uniffi.meshcore.CliResponse
import kotlin.time.Duration

internal val DEFAULT_CLI_TIMEOUT: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI

class NodeCliCoordinator(
    internal val store: RemoteAdminTargetStore,
    val engine: RustRuntimeHost,
    internal val auditLogger: CommandAuditLogger = CommandAuditLogger(),
    internal val logger: PersistentLogger? = null,
) {
    internal val host: RustRuntimeHost get() = engine

    internal var rustContactStore: ContactStore? = null
    internal var rustRadioId: (() -> Uuid?)? = null
}

suspend fun NodeCliCoordinator.sendCLICommand(
    sessionID: Uuid,
    command: String,
    timeout: Duration = DEFAULT_CLI_TIMEOUT,
): String = performCLICommand(sessionID, command, timeout, acceptsAnyResponse = false)

suspend fun NodeCliCoordinator.sendRawCLICommand(
    sessionID: Uuid,
    command: String,
    timeout: Duration = DEFAULT_CLI_TIMEOUT,
): String = performCLICommand(sessionID, command, timeout, acceptsAnyResponse = true)

private suspend fun NodeCliCoordinator.performCLICommand(
    sessionID: Uuid,
    command: String,
    timeout: Duration,
    acceptsAnyResponse: Boolean,
): String = host.execRemoteOp { rt, c ->
    rt.sendRemoteCli(
        target = FfiCliTarget.RemoteAdminTarget(
            targetId = sessionID.toFfiBytes(),
            acceptsAnyResponse = acceptsAnyResponse,
        ),
        command = command,
        timeoutMs = timeout.inWholeMilliseconds.coerceAtLeast(1L).toULong(),
        clock = c,
    )
}

suspend fun NodeCliCoordinator.sendRadioCLICommand(
    publicKey: ByteArray,
    command: String,
    timeout: Duration = DEFAULT_CLI_TIMEOUT,
): String {
    val radioId = rustRadioId?.invoke() ?: throw RemoteNodeError.NotConnected
    val contact = rustContactStore?.fetchContact(radioId, publicKey) ?: throw RemoteNodeError.ContactNotFound
    return host.execRemoteOp { rt, c ->
        rt.sendRemoteCli(
            target = FfiCliTarget.Contact(contactId = contact.id.toFfiBytes()),
            command = command,
            timeoutMs = timeout.inWholeMilliseconds.coerceAtLeast(1L).toULong(),
            clock = c,
        )
    }
}

enum class RemoteCliNoReplyKind {
    REBOOT,
    POWER_OFF,
}

fun classifyRemoteCliNoReply(command: String): RemoteCliNoReplyKind? =
    when (uniffi.mc1_ffi.classifyRemoteCliNoReply(command)) {
        NoReplyCommandKind.REBOOT -> RemoteCliNoReplyKind.REBOOT
        NoReplyCommandKind.POWER_OFF -> RemoteCliNoReplyKind.POWER_OFF
        null -> null
    }

fun parseRemoteCliResponse(response: String, query: String? = null): CliResponse = parseCliResponse(response, query)

suspend fun remoteCliCommandSucceeded(send: suspend () -> String): Boolean =
    parseCliResponse(send(), null) is CliResponse.Ok

object RemoteBehaviorSettingCommand {
    const val GET_ADVERT_INTERVAL: String = "get advert.interval"
    const val GET_FLOOD_ADVERT_INTERVAL: String = "get flood.advert.interval"
    const val GET_FLOOD_MAX: String = "get flood.max"

    fun setAdvertInterval(minutes: Int): String = "set advert.interval $minutes"

    fun setFloodAdvertInterval(hours: Int): String = "set flood.advert.interval $hours"

    fun setFloodMax(hops: Int): String = "set flood.max $hops"
}

data class BehaviorIntervalReadings(
    val advertIntervalMinutes: Int?,
    val floodAdvertIntervalHours: Int?,
    val floodMaxHops: Int?,
    val failure: RemoteNodeError?,
)

suspend fun fetchBehaviorIntervalReadings(sendAndParse: suspend (String) -> CliResponse): BehaviorIntervalReadings {
    var advert: Int? = null
    var floodAdvert: Int? = null
    var floodMax: Int? = null
    val advertFailure = runCatchingRemoteError {
        (sendAndParse(RemoteBehaviorSettingCommand.GET_ADVERT_INTERVAL) as? CliResponse.AdvertInterval)?.let {
            advert = it.v1
        }
    }
    val floodAdvertFailure = runCatchingRemoteError {
        (sendAndParse(RemoteBehaviorSettingCommand.GET_FLOOD_ADVERT_INTERVAL) as? CliResponse.FloodAdvertInterval)
            ?.let { floodAdvert = it.v1 }
    }
    val floodMaxFailure = runCatchingRemoteError {
        (sendAndParse(RemoteBehaviorSettingCommand.GET_FLOOD_MAX) as? CliResponse.FloodMax)?.let {
            floodMax = it.v1
        }
    }
    return BehaviorIntervalReadings(
        advertIntervalMinutes = advert,
        floodAdvertIntervalHours = floodAdvert,
        floodMaxHops = floodMax,
        failure = advertFailure ?: floodAdvertFailure ?: floodMaxFailure,
    )
}

suspend fun applyBehaviorIntervalChanges(
    advert: Pair<Int?, Int?>,
    floodAdvert: Pair<Int?, Int?>,
    floodMax: Pair<Int?, Int?>,
    commandSucceeded: suspend (String) -> Boolean,
    onAdvertApplied: (Int) -> Unit,
    onFloodAdvertApplied: (Int) -> Unit,
    onFloodMaxApplied: (Int) -> Unit,
): Boolean {
    val advertApplied = applyIfChanged(
        advert.first,
        advert.second,
        RemoteBehaviorSettingCommand::setAdvertInterval,
        commandSucceeded,
        onAdvertApplied,
    )
    val floodAdvertApplied = applyIfChanged(
        floodAdvert.first,
        floodAdvert.second,
        RemoteBehaviorSettingCommand::setFloodAdvertInterval,
        commandSucceeded,
        onFloodAdvertApplied,
    )
    val floodMaxApplied = applyIfChanged(
        floodMax.first,
        floodMax.second,
        RemoteBehaviorSettingCommand::setFloodMax,
        commandSucceeded,
        onFloodMaxApplied,
    )
    return advertApplied && floodAdvertApplied && floodMaxApplied
}

private suspend inline fun runCatchingRemoteError(block: () -> Unit): RemoteNodeError? = try {
    block()
    null
} catch (error: RemoteNodeError) {
    error
}
