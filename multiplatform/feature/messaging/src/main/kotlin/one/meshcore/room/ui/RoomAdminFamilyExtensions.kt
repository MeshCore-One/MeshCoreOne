package one.meshcore.room.ui

import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.ui.RemoteAdminFamily
import one.meshcore.remotenode.ui.RemoteAdminFamilyExtension
import one.meshcore.room.RoomSettingsController
import kotlin.time.Duration

fun RemoteAdminFamily.roomSettings(onRebootDisconnect: (suspend () -> Unit)? = null): RoomSettingsViewModel {
    val ext = getOrPutExtension(RoomSettingsExtension::class) {
        RoomSettingsExtension(currentSession) {
            val send: suspend (String, Duration) -> String = { command, timeout ->
                sendRoomCommand(command, timeout, false)
            }
            val raw: suspend (String, Duration) -> String = { command, timeout ->
                sendRoomCommand(command, timeout, true)
            }
            RoomSettingsViewModel(
                familyScope,
                RoomSettingsController(NodeSettingsController(send, raw)),
                roomAdminService = scopedDependencies.roomAdminService,
                ownsCLIHandler = false,
                onRebootDisconnect = onRebootDisconnect,
            )
        }
    }
    val vm = ext.getOrCreate()
    if (onRebootDisconnect != null) vm.onRebootDisconnect = onRebootDisconnect
    return vm
}

fun RemoteAdminFamily.roomStatus(): RoomStatusViewModel {
    val ext = getOrPutExtension(RoomStatusExtension::class) {
        RoomStatusExtension(
            RoomStatusViewModel(
                familyScope,
                currentSession,
                RoomStatusViewModel.Dependencies(
                    roomAdminService = scopedDependencies.roomAdminService,
                    nodeSnapshotService = scopedDependencies.nodeSnapshotService,
                    contactService = scopedDependencies.contactService,
                    radioId = scopedDependencies.radioId,
                    isRadioConnected = scopedDependencies.isRadioConnected,
                ),
            ),
        )
    }
    return ext.viewModel
}

private class RoomSettingsExtension(
    private var session: RemoteNodeSessionDto,
    private val create: () -> RoomSettingsViewModel,
) : RemoteAdminFamilyExtension {
    private var viewModel: RoomSettingsViewModel? = null

    fun getOrCreate(): RoomSettingsViewModel = viewModel ?: create().also { viewModel = it }

    override fun adoptSession(session: RemoteNodeSessionDto) {
        val previous = this.session
        this.session = session.copy(publicKey = session.publicKey.copyOf())
        val isNewSession = session.id != previous.id || session.lastConnectedDate != previous.lastConnectedDate
        val reconnected = !previous.isConnected
        if (session.isConnected && (isNewSession || reconnected)) {
            viewModel?.cleanup()
            viewModel = null
        }
    }

    override fun close() {
        viewModel?.cleanup()
        viewModel = null
    }
}

private class RoomStatusExtension(val viewModel: RoomStatusViewModel) : RemoteAdminFamilyExtension {
    override fun adoptSession(session: RemoteNodeSessionDto) {
        viewModel.updateSession(session)
    }

    override fun close() {
        viewModel.close()
    }
}
