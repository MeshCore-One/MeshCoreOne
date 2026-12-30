package one.meshcore.remotenode.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.pathdetail.loadDiscoveredNodes
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.UserLocation
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathHops
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.remotenode.ActionResult
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.PasswordApplyResult
import one.meshcore.remotenode.RegionOpResult
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterAdminLogin
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.SensorAdminService
import one.meshcore.remotenode.SensorLogin
import one.meshcore.remotenode.SettingsApplyResult
import one.meshcore.remotenode.SyncTimeResult
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.passwordFitsByteLimit
import one.meshcore.room.RoomServerLogin
import one.meshcore.room.RoomServerService
import one.meshcore.room.joinRoom
import one.meshcore.settings.PersistentLogger

@Immutable
sealed interface AuthenticatedRemoteNode {
    val id: Uuid
    val isAdmin: Boolean

    @Immutable
    data class Room(val membership: RoomMembershipDto) : AuthenticatedRemoteNode {
        override val id: Uuid get() = membership.id
        override val isAdmin: Boolean get() = membership.isAdmin
    }

    @Immutable
    data class AdminTarget(val target: RemoteAdminTargetDto) : AuthenticatedRemoteNode {
        override val id: Uuid get() = target.id
        override val isAdmin: Boolean get() = target.isAdmin
    }
}

@Immutable
sealed interface NodeAuthError {
    data object Timeout : NodeAuthError

    data class Message(val text: String) : NodeAuthError

    data object SensorAdminRequired : NodeAuthError
}

@Immutable
data class NodeAuthState(
    val password: String = "",
    val rememberPassword: Boolean = true,
    val useFloodRouting: Boolean = false,
    val isAuthenticating: Boolean = false,
    val errorMessage: NodeAuthError? = null,
    val hasSavedPassword: Boolean = false,
    val pathContacts: List<ContactDto> = emptyList(),
    val pathDiscovered: List<DiscoveredNodeRecord> = emptyList(),
    val pathUserLocation: UserLocation? = null,
    val isRetryingViaFlood: Boolean = false,
    val isWaitingForRadio: Boolean = false,
    val waitingForRadioAnnouncement: Boolean = false,
    val pathFallbackEnabled: Boolean = true,
) {
    override fun toString(): String = "NodeAuthState(password=<redacted>, rememberPassword=$rememberPassword, " +
        "useFloodRouting=$useFloodRouting, isAuthenticating=$isAuthenticating, " +
        "errorMessage=$errorMessage, " +
        "hasSavedPassword=$hasSavedPassword, pathContacts=${pathContacts.size}, " +
        "pathDiscovered=${pathDiscovered.size}, hasUserLocation=${pathUserLocation != null}, " +
        "isRetryingViaFlood=$isRetryingViaFlood, isWaitingForRadio=$isWaitingForRadio, " +
        "pathFallbackEnabled=$pathFallbackEnabled)"
}

class NodeAuthViewModel(
    private val scope: CoroutineScope,
    private val contact: ContactDto,
    private val role: RemoteNodeRole,
    private val dependencies: Dependencies,
    private val requireAdmin: Boolean = true,
    private val logger: PersistentLogger? = null,
) : AutoCloseable {
    data class Dependencies(
        val repeaterAdminService: () -> RepeaterAdminService?,
        val roomServerService: () -> RoomServerService?,
        val sensorAdminService: () -> SensorAdminService? = { null },
        val passwordStore: () -> NodePasswordStore?,
        val contactService: () -> ContactService?,
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean = { true },
        val discoveredNodeStore: () -> DiscoveredNodeStore? = { null },
        val errorText: (Throwable) -> String,
        val userLocation: () -> UserLocation? = { null },
        val pathFallbackEnabled: suspend () -> Boolean = { true },
        val contactStore: () -> ContactStore? = { contactService()?.store },
    )

    private val _state = MutableStateFlow(NodeAuthState(useFloodRouting = contact.isFloodRouted))
    val state: StateFlow<NodeAuthState> = _state.asStateFlow()
    private val path = NodeAuthPath(contact, dependencies, _state)
    private var savedPassword: String? = null
    private val login = NodeAuthLogin(
        scope,
        contact,
        role,
        requireAdmin,
        dependencies,
        _state,
        path,
    ) {
        val current = _state.value
        current.hasSavedPassword &&
            current.rememberPassword &&
            savedPassword != null &&
            current.password == savedPassword
    }

    private var authJob: Job? = null
    private var authGeneration = 0L
    private var isClosed = false

    fun setPassword(value: String) = _state.update {
        it.copy(password = value, errorMessage = if (it.errorMessage != null) null else it.errorMessage)
    }

    fun setRememberPassword(value: Boolean) = _state.update { it.copy(rememberPassword = value) }

    fun setUseFloodRouting(value: Boolean) {
        val current = _state.value
        val choice = signInPathFooter(
            hasStoredRoute = !contact.isFloodRouted,
            floodRouting = current.useFloodRouting,
            fallbackEnabled = current.pathFallbackEnabled,
            isAuthenticating = current.isAuthenticating,
        )
        if (!choice.canChangeFloodRouting) return
        _state.update { it.copy(useFloodRouting = value) }
    }

    internal val passwordScope: NodePasswordScope
        get() = when (role) {
            RemoteNodeRole.ROOM_SERVER -> NodePasswordScope.ROOM_MEMBER
            RemoteNodeRole.REPEATER, RemoteNodeRole.SENSOR -> NodePasswordScope.REMOTE_ADMIN
        }

    suspend fun loadSavedPassword() {
        val saved = dependencies.passwordStore()?.retrievePassword(passwordScope, contact.publicKey) ?: return
        savedPassword = saved
        _state.update { it.copy(password = saved, hasSavedPassword = true) }
    }

    suspend fun loadPath() {
        _state.update { it.copy(pathFallbackEnabled = dependencies.pathFallbackEnabled()) }
        path.load()
    }

    @Suppress("TooGenericExceptionCaught")
    fun authenticate(onSuccess: (AuthenticatedRemoteNode) -> Unit) {
        if (isClosed) return
        authJob?.cancel()
        val generation = ++authGeneration
        _state.update { it.copy(errorMessage = null, isAuthenticating = true, isRetryingViaFlood = false) }
        authJob = scope.launch {
            val fallbackEnabled = dependencies.pathFallbackEnabled()
            _state.update { it.copy(pathFallbackEnabled = fallbackEnabled) }
            try {
                val session = login.connect()
                _state.update { it.settled() }
                onSuccess(session)
            } catch (cancelled: CancellationException) {
                // A re-entry owns the spinner now; only the latest attempt settles it.
                if (authGeneration == generation) {
                    _state.update { it.settled() }
                }
                throw cancelled
            } catch (_: RemoteNodeError.Timeout) {
                fail(NodeAuthError.Timeout)
            } catch (denied: RemoteNodeError.PermissionDenied) {
                fail(
                    if (role == RemoteNodeRole.SENSOR &&
                        requireAdmin
                    ) {
                        NodeAuthError.SensorAdminRequired
                    } else {
                        message(denied)
                    },
                )
            } catch (error: Exception) {
                fail(message(error))
            }
        }
    }

    fun cancel() {
        authJob?.cancel()
        _state.update { it.settled() }
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        cancel()
    }

    private fun message(error: Throwable): NodeAuthError = NodeAuthError.Message(dependencies.errorText(error))

    private fun fail(error: NodeAuthError) {
        _state.update { it.settled().copy(errorMessage = error) }
    }
}

internal fun NodeAuthState.settled(): NodeAuthState = copy(
    isAuthenticating = false,
    isRetryingViaFlood = false,
    isWaitingForRadio = false,
    waitingForRadioAnnouncement = false,
)

internal class NodeAuthPath(
    private val contact: ContactDto,
    private val dependencies: NodeAuthViewModel.Dependencies,
    private val state: MutableStateFlow<NodeAuthState>,
) {
    suspend fun load() {
        if (contact.isFloodRouted || contact.pathHops.isEmpty()) return
        val radioID = dependencies.radioId() ?: return
        val contacts = loadContacts(dependencies.contactStore(), radioID)
        val discovered = loadDiscoveredNodes(radioID) { id ->
            dependencies.discoveredNodeStore()?.list(id).orEmpty()
        }
        state.update {
            it.copy(
                pathContacts = contacts,
                pathDiscovered = discovered,
                pathUserLocation = dependencies.userLocation(),
            )
        }
    }

    internal fun shouldUseFloodOverride(): Boolean = state.value.useFloodRouting && !contact.isFloodRouted
}

fun SyncTimeResult.toBanner(): ApplyBanner = when (this) {
    is SyncTimeResult.Synced -> ApplyBanner.TimeSynced
    is SyncTimeResult.ClockAhead -> ApplyBanner.ClockAhead
    is SyncTimeResult.Failed ->
        if (message.isBlank()) ApplyBanner.SyncTimeFailed else ApplyBanner.FirmwareError(message)
    is SyncTimeResult.Unexpected -> ApplyBanner.UnexpectedResponse(response)
    is SyncTimeResult.TransportError -> error.toTransportBanner()
}

fun SettingsApplyResult.toBanner(): ApplyBanner? = when (this) {
    SettingsApplyResult.Applied -> ApplyBanner.Success
    SettingsApplyResult.PartialFailure -> ApplyBanner.PartialFailure
    SettingsApplyResult.InvalidFields -> null
    SettingsApplyResult.NotLoaded -> ApplyBanner.NotLoaded
    is SettingsApplyResult.TransportError -> error.toTransportBanner()
}

fun SettingsApplyResult.bannerUnlessApplied(): ApplyBanner? =
    if (this == SettingsApplyResult.Applied) null else toBanner()

fun PasswordApplyResult.toBanner(): ApplyBanner? = when (this) {
    PasswordApplyResult.Applied -> null
    PasswordApplyResult.Empty -> ApplyBanner.PasswordEmpty
    PasswordApplyResult.Mismatch -> ApplyBanner.PasswordMismatch
    PasswordApplyResult.Failed -> ApplyBanner.PasswordFailed
    is PasswordApplyResult.TransportError -> error.toTransportBanner()
}

fun ActionResult.toSentBanner(sent: ApplyBanner): ApplyBanner = when (this) {
    ActionResult.Sent -> sent
    is ActionResult.TransportError -> error.toTransportBanner()
}

fun SettingsApplyResult.toRadioBanner(): ApplyBanner? = when (this) {
    is SettingsApplyResult.Applied -> ApplyBanner.RadioApplied
    is SettingsApplyResult.PartialFailure -> ApplyBanner.RadioApplyFailed
    is SettingsApplyResult.InvalidFields -> null
    is SettingsApplyResult.NotLoaded -> ApplyBanner.NotLoaded
    is SettingsApplyResult.TransportError -> error.toTransportBanner()
}

internal fun RemoteNodeError.toTransportBanner(): ApplyBanner = ApplyBanner.TransportError(message.orEmpty(), this)

fun RegionOpResult.toBanner(): ApplyBanner? = when (this) {
    RegionOpResult.Applied -> ApplyBanner.Success
    RegionOpResult.NotLoaded -> ApplyBanner.NotLoaded
    RegionOpResult.SaveFailed -> ApplyBanner.RegionsSaveFailed
    RegionOpResult.UnknownRegion -> ApplyBanner.RegionUnknown
    RegionOpResult.AddFailed, RegionOpResult.EmptyName -> ApplyBanner.RegionAddFailed
    RegionOpResult.AddValidationFailed -> ApplyBanner.RegionAddValidationFailed
    RegionOpResult.RemoveFailed -> ApplyBanner.RegionRemoveFailed
    RegionOpResult.NotEmpty -> ApplyBanner.RegionNotEmpty
    is RegionOpResult.TransportError -> error.toTransportBanner()
}

internal class NodeAuthLogin(
    private val scope: CoroutineScope,
    private val contact: ContactDto,
    private val role: RemoteNodeRole,
    private val requireAdmin: Boolean,
    private val dependencies: NodeAuthViewModel.Dependencies,
    private val state: MutableStateFlow<NodeAuthState>,
    private val path: NodeAuthPath,
    private val useSavedPassword: () -> Boolean,
) {
    internal suspend fun connect(): AuthenticatedRemoteNode {
        val radioID = loginRadioId()
        return performLogin(radioID, path.shouldUseFloodOverride())
    }

    private fun loginRadioId(): Uuid {
        val radioID = dependencies.radioId().takeIf { dependencies.isRadioConnected() }
        throw when {
            !passwordFitsByteLimit(state.value.password) -> RemoteNodeError.InvalidPasswordLength
            radioID == null -> RemoteNodeError.NotConnected
            else -> return radioID
        }
    }

    private suspend fun performLogin(radioID: Uuid, useFloodOverride: Boolean): AuthenticatedRemoteNode {
        val password = if (useSavedPassword()) null else state.value.password
        val remember = state.value.rememberPassword
        val waitingJob = scope.launch {
            state.update { it.copy(isWaitingForRadio = true, waitingForRadioAnnouncement = false) }
            delay(WAITING_ANNOUNCEMENT_DELAY_MS)
            state.update { it.copy(waitingForRadioAnnouncement = true) }
        }
        val onRetryingViaFlood: suspend () -> Unit = {
            waitingJob.cancel()
            state.update {
                it.copy(
                    isRetryingViaFlood = true,
                    isWaitingForRadio = false,
                    waitingForRadioAnnouncement = false,
                )
            }
        }
        try {
            val login: (suspend () -> AuthenticatedRemoteNode)? = when (role) {
                RemoteNodeRole.ROOM_SERVER -> dependencies.roomServerService()?.let { service ->
                    {
                        AuthenticatedRemoteNode.Room(
                            service.joinRoom(
                                radioID,
                                contact,
                                password,
                                RoomServerLogin(
                                    rememberPassword = remember,
                                    useFloodOverride = useFloodOverride,
                                    onRetryingViaFlood = onRetryingViaFlood,
                                ),
                            ),
                        )
                    }
                }
                RemoteNodeRole.SENSOR -> dependencies.sensorAdminService()?.let { service ->
                    {
                        AuthenticatedRemoteNode.AdminTarget(
                            service.connectSensor(
                                radioID,
                                contact,
                                password,
                                SensorLogin(
                                    rememberPassword = remember,
                                    requireAdmin = requireAdmin,
                                    useFloodOverride = useFloodOverride,
                                    onRetryingViaFlood = onRetryingViaFlood,
                                ),
                            ),
                        )
                    }
                }
                RemoteNodeRole.REPEATER -> dependencies.repeaterAdminService()?.let { service ->
                    {
                        AuthenticatedRemoteNode.AdminTarget(
                            service.connectAsAdmin(
                                radioID,
                                contact,
                                password,
                                RepeaterAdminLogin(
                                    rememberPassword = remember,
                                    useFloodOverride = useFloodOverride,
                                    onRetryingViaFlood = onRetryingViaFlood,
                                ),
                            ),
                        )
                    }
                }
            }
            return (login ?: throw RemoteNodeError.NotConnected)()
        } finally {
            waitingJob.cancel()
            state.update { it.copy(isWaitingForRadio = false, waitingForRadioAnnouncement = false) }
        }
    }

    private companion object {
        const val WAITING_ANNOUNCEMENT_DELAY_MS = 500L
    }
}
