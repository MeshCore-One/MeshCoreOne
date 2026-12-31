package one.meshcore.remotenode

import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toMc1Uuid
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import kotlin.time.Duration

class SensorAdminService(
    private val remoteNodeService: RemoteNodeService,
    private val cli: NodeCliCoordinator,
    private val store: RemoteAdminTargetStore,
    val engine: RustRuntimeHost,
) {
    private val host: RustRuntimeHost get() = engine

    suspend fun connectSensor(
        radioID: Uuid,
        contact: ContactDto,
        password: String?,
        login: SensorLogin,
    ): RemoteAdminTargetDto {
        if (ContactType.fromRaw(contact.typeRawValue) != ContactType.SENSOR || radioID != contact.radioID) {
            throw RemoteNodeError.InvalidResponse
        }
        val completed = host.executePasswordLogin(
            password = password,
            rememberPassword = login.rememberPassword,
            onRetryingViaFlood = login.onRetryingViaFlood,
        ) { pwdSource, persistence ->
            FfiRemoteLoginTarget.Sensor(
                contactId = contact.id.toFfiBytes(),
                password = pwdSource,
                passwordPersistence = persistence,
                requireAdmin = login.requireAdmin,
                useFloodOverride = login.useFloodOverride,
            )
        }
        return store.fetchTargetById(completed.id.toMc1Uuid()) ?: throw RemoteNodeError.SessionNotFound
    }

    suspend fun fetchSensorSettings(sessionID: Uuid): List<SensorSetting> =
        host.execRemoteOp { rt, c -> rt.fetchSensorSettings(sessionID.toFfiBytes(), c) }
            .map { SensorSetting(it.key, it.value) }

    suspend fun setSensorSetting(
        sessionID: Uuid,
        setting: SensorSetting,
        value: String,
        verifyReadback: Boolean = false,
    ): SensorSetting {
        setting.command(value)
        val updated = host.execRemoteOp { rt, c ->
            rt.setSensorSetting(sessionID.toFfiBytes(), setting.key, value, verifyReadback, c)
        }
        return SensorSetting(updated.key, updated.value)
    }

    suspend fun rebootSensor(sessionID: Uuid) = remoteNodeService.reboot(sessionID)

    suspend fun powerOffSensor(sessionID: Uuid) = remoteNodeService.powerOff(sessionID)

    suspend fun changeAdminPassword(sessionID: Uuid, newPassword: String) =
        remoteNodeService.changeAdminPassword(sessionID, newPassword)

    suspend fun fetchClock(sessionID: Uuid): RemoteClockReading = remoteNodeService.fetchClock(sessionID)

    suspend fun syncClock(sessionID: Uuid): RemoteClockSyncOutcome = remoteNodeService.syncClock(sessionID)

    suspend fun forceAdvert(sessionID: Uuid): RemoteAdvertOutcome = remoteNodeService.forceAdvert(sessionID)

    suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration = DEFAULT_CLI_TIMEOUT): String {
        val response = cli.sendRawCLICommand(sessionID, command, timeout)
        if (response.isEmpty() && classifyRemoteCliNoReply(command) != null) {
            remoteNodeService.disconnect(sessionID)
        }
        return response
    }

    suspend fun getConnectedSession(radioID: Uuid, publicKeyPrefix: ByteArray): RemoteAdminTargetDto? =
        store.fetchTargetByPrefix(radioID, publicKeyPrefix)?.takeIf { it.isSensor && it.isConnected }

    private companion object {
        val DEFAULT_CLI_TIMEOUT: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI
    }
}

data class SensorLogin(
    val rememberPassword: Boolean = true,
    val requireAdmin: Boolean = true,
    val useFloodOverride: Boolean = false,
    val onRetryingViaFlood: (suspend () -> Unit)? = null,
)
