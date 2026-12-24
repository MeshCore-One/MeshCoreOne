package one.meshcore.remotenode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.cli.toCliRemoteTarget
import one.meshcore.contact.ContactService
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeCliMessages
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.room.RoomAdminService
import one.meshcore.runReportingException
import one.meshcore.tools.SessionToolWorkspace
import kotlin.reflect.KClass
import kotlin.time.Duration

interface RemoteAdminFamilyExtension {
    fun adoptSession(session: RemoteNodeSessionDto) {}

    fun close()
}

class RemoteAdminWorkspaces(private val scope: CoroutineScope, internal val dependencies: Dependencies) :
    SessionToolWorkspace {
    data class Dependencies(
        val repeaterAdminService: () -> RepeaterAdminService?,
        val roomAdminService: () -> RoomAdminService?,
        val contactService: () -> ContactService?,
        val nodeSnapshotService: () -> NodeSnapshotService?,
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean,
        val deviceHashSize: () -> Int? = { null },
    )

    private data class Key(val radioId: Uuid, val publicKey: List<Byte>, val role: RemoteNodeRole)
    private val families = mutableMapOf<Key, RemoteAdminFamily>()

    fun family(session: RemoteNodeSessionDto): RemoteAdminFamily {
        val key = Key(session.radioID, session.publicKey.toList(), session.role)
        return families.getOrPut(key) { RemoteAdminFamily(scope, session, dependencies) }
            .also { it.adoptSession(session) }
    }

    fun cli(session: RemoteNodeSessionDto, messages: NodeCliMessages): NodeCliViewModel = family(session).cli(messages)

    fun reset() = reset { true }

    override fun reset(isCurrentOwner: () -> Boolean) {
        scope.launch {
            if (!isCurrentOwner()) return@launch
            families.values.forEach(RemoteAdminFamily::close)
            families.clear()
        }
    }

    fun reattach() = reattach { true }

    override fun reattach(isCurrentOwner: () -> Boolean) = Unit

    override fun expireDeadline() {
        scope.launch { families.values.forEach { it.discoveryStatus?.expireDiscoveryDeadline() } }
    }

    override fun pauseDiscoveryPolls() {
        scope.launch { families.values.forEach { it.discoveryStatus?.pauseDiscoveryPolls() } }
    }
}

suspend fun <T> currentRemoteRequest(isCurrent: () -> Boolean, send: suspend () -> T): T {
    val context = currentCoroutineContext()
    fun checkOwner() {
        context.ensureActive()
        if (!isCurrent()) throw CancellationException("Remote admin owner was replaced")
    }
    return runReportingException(onFailure = { error ->
        checkOwner()
        throw error
    }) {
        checkOwner()
        send().also { checkOwner() }
    }
}

class RemoteAdminFamily(
    parent: CoroutineScope,
    session: RemoteNodeSessionDto,
    private val ownership: RemoteAdminWorkspaces.Dependencies,
) {
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private var session = session.copy(publicKey = session.publicKey.copyOf())
    private val isCurrent = { scope.isActive && ownership.radioId() == this.session.radioID }
    private val dependencies = RemoteAdminWorkspaces.Dependencies(
        repeaterAdminService = { if (isCurrent()) ownership.repeaterAdminService() else null },
        roomAdminService = { if (isCurrent()) ownership.roomAdminService() else null },
        contactService = { if (isCurrent()) ownership.contactService() else null },
        nodeSnapshotService = { if (isCurrent()) ownership.nodeSnapshotService() else null },
        radioId = { if (isCurrent()) this.session.radioID else null },
        isRadioConnected = { isCurrent() && ownership.isRadioConnected() },
        deviceHashSize = ownership.deviceHashSize,
    )
    val familyScope: CoroutineScope get() = scope
    val currentSession: RemoteNodeSessionDto get() = session
    val scopedDependencies: RemoteAdminWorkspaces.Dependencies get() = dependencies

    private var cliMessages: NodeCliMessages? = null
    private var nodeSettings: NodeSettingsViewModel? = null
    private var nodeStatus: NodeStatusViewModel? = null
    private var cli: NodeCliViewModel? = null
    private val extensions = mutableMapOf<KClass<*>, RemoteAdminFamilyExtension>()

    fun <T : RemoteAdminFamilyExtension> getOrPutExtension(key: KClass<T>, factory: () -> T): T {
        @Suppress("UNCHECKED_CAST")
        return extensions.getOrPut(key, factory) as T
    }

    fun adoptSession(value: RemoteNodeSessionDto) {
        val previous = session
        session = value.copy(publicKey = value.publicKey.copyOf())
        val isNewSession = value.id != previous.id || value.lastConnectedDate != previous.lastConnectedDate
        val reconnected = !previous.isConnected
        if (value.isConnected && (isNewSession || reconnected)) {
            nodeSettings?.cleanup()
            nodeSettings = null
        }
        nodeStatus?.updateSession(session)
        cli?.updateSessionName(session.name)
        extensions.values.forEach { it.adoptSession(session) }
    }

    fun repeaterSettings(): NodeSettingsViewModel = nodeSettings ?: NodeSettingsViewModel(
        scope,
        session.id,
        NodeSettingsViewModel.Dependencies(
            repeaterAdminService = dependencies.repeaterAdminService,
            sessionId = { session.id },
            sessionPublicKey = { session.publicKey },
            ownsCLIHandler = false,
            isCurrent = isCurrent,
        ),
    ).also { nodeSettings = it }

    fun repeaterStatus(): NodeStatusViewModel = nodeStatus ?: NodeStatusViewModel(
        scope,
        session,
        NodeStatusViewModel.Dependencies(
            repeaterAdminService = dependencies.repeaterAdminService,
            nodeSnapshotService = dependencies.nodeSnapshotService,
            contactService = dependencies.contactService,
            radioId = dependencies.radioId,
            isRadioConnected = dependencies.isRadioConnected,
        ).withDeviceHashSize(dependencies.deviceHashSize),
    ).also { nodeStatus = it }

    fun cli(messages: NodeCliMessages): NodeCliViewModel {
        cliMessages = messages
        return cli ?: NodeCliViewModel(
            scope,
            session.name,
            messages = { requireNotNull(cliMessages) },
            dependencies = NodeCliViewModel.Dependencies(
                repeaterAdminService = dependencies.repeaterAdminService,
                sessionId = { session.id },
                remoteTarget = session.role.toCliRemoteTarget(),
                sendRawCommand = { command, timeout ->
                    if (session.role == one.meshcore.model.RemoteNodeRole.ROOM_SERVER) {
                        sendRoom(command, timeout, true)
                    } else {
                        val service = dependencies.repeaterAdminService() ?: throw RemoteNodeError.NotConnected
                        currentRemoteRequest({ isCurrent() && dependencies.repeaterAdminService() === service }) {
                            service.sendRawCommand(session.id, command, timeout)
                        }
                    }
                },
            ),
        ).also { cli = it }
    }

    val discoveryStatus: NodeStatusViewModel? get() = nodeStatus

    fun close() {
        job.cancel()
        nodeSettings?.cleanup()
        nodeStatus?.close()
        cli?.close()
        extensions.values.forEach(RemoteAdminFamilyExtension::close)
        extensions.clear()
    }

    suspend fun sendRoomCommand(command: String, timeout: Duration, raw: Boolean): String =
        sendRoom(command, timeout, raw)

    private suspend fun sendRoom(command: String, timeout: Duration, raw: Boolean): String {
        val service = dependencies.roomAdminService() ?: throw RemoteNodeError.NotConnected
        return currentRemoteRequest({ isCurrent() && dependencies.roomAdminService() === service }) {
            if (raw) {
                service.sendRawCommand(
                    session.id,
                    command,
                    timeout,
                )
            } else {
                service.sendCommand(session.id, command, timeout)
            }
        }
    }
}
