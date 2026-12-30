package one.meshcore.room.ui

import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.remotenode.NodeAdminActions
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.ui.RemoteAdminFamily
import one.meshcore.remotenode.ui.RemoteAdminFamilyExtension
import one.meshcore.room.RoomAccessActions
import one.meshcore.room.RoomSettingsController
import kotlin.time.Duration

fun RemoteAdminFamily.roomSettings(onRebootDisconnect: (suspend () -> Unit)? = null): RoomSettingsViewModel {
    val ext = getOrPutExtension(RoomSettingsExtension::class) {
        RoomSettingsExtension(currentTarget) {
            val send: suspend (String, Duration) -> String = { command, timeout ->
                sendRoomCommand(command, timeout, false)
            }
            val raw: suspend (String, Duration) -> String = { command, timeout ->
                sendRoomCommand(command, timeout, true)
            }
            val service = {
                scopedDependencies.roomAdminService() ?: throw RemoteNodeError.NotConnected
            }
            val adminActions = NodeAdminActions(
                fetchClock = { service().fetchClock(currentTarget.id) },
                syncClock = { service().syncClock(currentTarget.id) },
                forceAdvert = { service().forceAdvert(currentTarget.id) },
                changeAdminPassword = { pwd -> service().changeAdminPassword(currentTarget.id, pwd) },
                reboot = { service().reboot(currentTarget.id) },
            )
            val roomAccessActions = RoomAccessActions(
                getGuestPassword = { service().getGuestPassword(currentTarget.id) },
                setGuestPassword = { pwd -> service().setGuestPassword(currentTarget.id, pwd) },
                getAllowReadOnly = { service().getAllowReadOnly(currentTarget.id) },
                setAllowReadOnly = { allow -> service().setAllowReadOnly(currentTarget.id, allow) },
            )
            RoomSettingsViewModel(
                familyScope,
                RoomSettingsController(NodeSettingsController(send, raw, adminActions), roomAccessActions),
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
                currentTarget,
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
    private var target: RemoteAdminTargetDto,
    private val create: () -> RoomSettingsViewModel,
) : RemoteAdminFamilyExtension {
    private var viewModel: RoomSettingsViewModel? = null

    fun getOrCreate(): RoomSettingsViewModel = viewModel ?: create().also { viewModel = it }

    override fun adoptTarget(target: RemoteAdminTargetDto) {
        val previous = this.target
        this.target = target.copy(publicKey = target.publicKey.copyOf())
        val isNewSession = target.id != previous.id || target.lastConnectedDate != previous.lastConnectedDate
        val reconnected = !previous.isConnected
        if (target.isConnected && (isNewSession || reconnected)) {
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
    override fun adoptTarget(target: RemoteAdminTargetDto) {
        viewModel.updateTarget(target)
    }

    override fun close() {
        viewModel.close()
    }
}
