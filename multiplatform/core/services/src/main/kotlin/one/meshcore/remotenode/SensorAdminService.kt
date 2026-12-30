package one.meshcore.remotenode

import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toMc1Uuid
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import kotlin.time.Duration

class SensorAdminService(
    private val remoteNodeService: RemoteNodeService,
    private val cli: NodeCliCoordinator,
    private val store: RemoteAdminTargetStore,
    @Suppress("UNUSED_PARAMETER") passwordStore: NodePasswordStore,
    val engine: RustRuntimeHost,
) {
    private val host: RustRuntimeHost get() = engine

    @Suppress("ThrowsCount")
    suspend fun connectSensor(
        radioID: Uuid,
        contact: ContactDto,
        password: String?,
        login: SensorLogin,
    ): RemoteAdminTargetDto {
        if (ContactType.fromRaw(contact.typeRawValue) != ContactType.SENSOR || radioID != contact.radioID) {
            throw RemoteNodeError.InvalidResponse
        }
        val explicitBytes = password?.encodeToByteArray()
        val completed = try {
            val pwdSource = if (explicitBytes != null) {
                LoginPasswordSource.Explicit(explicitBytes)
            } else {
                LoginPasswordSource.StoredRequired
            }
            val persistence = when {
                password == null -> LoginPasswordPersistence.PreserveStored
                login.rememberPassword -> LoginPasswordPersistence.StoreOrDelete(remember = true)
                else -> LoginPasswordPersistence.StoreOrDelete(remember = false)
            }
            host.executeLogin(
                target = FfiRemoteLoginTarget.Sensor(
                    contactId = contact.id.toFfiBytes(),
                    password = pwdSource,
                    passwordPersistence = persistence,
                    requireAdmin = login.requireAdmin,
                    useFloodOverride = login.useFloodOverride,
                ),
                onRetryingViaFlood = login.onRetryingViaFlood,
            )
        } finally {
            explicitBytes?.fill(0)
        }
        return store.fetchTargetById(completed.id.toMc1Uuid()) ?: throw RemoteNodeError.SessionNotFound
    }

    suspend fun fetchSensorSettings(sessionID: Uuid): List<SensorSetting> {
        requireSensorAdmin(sessionID)
        return host.execRemoteOp { rt, c -> rt.fetchSensorSettings(sessionID.toFfiBytes(), c) }
            .map { SensorSetting(it.key, it.value) }
    }

    suspend fun setSensorSetting(
        sessionID: Uuid,
        setting: SensorSetting,
        value: String,
        verifyReadback: Boolean = false,
    ): SensorSetting {
        setting.command(value)
        requireSensorAdmin(sessionID)
        val updated = host.execRemoteOp { rt, c ->
            rt.setSensorSetting(sessionID.toFfiBytes(), setting.key, value, verifyReadback, c)
        }
        return SensorSetting(updated.key, updated.value)
    }

    suspend fun rebootSensor(sessionID: Uuid) {
        requireSensorAdmin(sessionID)
        host.rebootRemoteNodeOp(sessionID)
    }

    suspend fun powerOffSensor(sessionID: Uuid) {
        requireSensorAdmin(sessionID)
        host.powerOffRemoteNodeOp(sessionID)
    }

    suspend fun changeAdminPassword(sessionID: Uuid, newPassword: String) {
        requireSensorAdmin(sessionID)
        host.changeRemoteAdminPasswordOp(sessionID, newPassword)
    }

    suspend fun fetchClock(sessionID: Uuid): RemoteClockReading {
        requireSensorAdmin(sessionID)
        return host.fetchRemoteClockOp(sessionID)
    }

    suspend fun syncClock(sessionID: Uuid): RemoteClockSyncOutcome {
        requireSensorAdmin(sessionID)
        return host.syncRemoteClockOp(sessionID)
    }

    suspend fun forceAdvert(sessionID: Uuid): RemoteAdvertOutcome {
        requireSensorAdmin(sessionID)
        return host.forceRemoteAdvertOp(sessionID)
    }

    suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration = DEFAULT_CLI_TIMEOUT): String {
        requireSensorAdmin(sessionID)
        val response = cli.sendRawCLICommand(sessionID, command, timeout)
        if (response.isEmpty() && classifyRemoteCliNoReply(command) != null) {
            remoteNodeService.disconnect(sessionID)
        }
        return response
    }

    suspend fun getConnectedSession(radioID: Uuid, publicKeyPrefix: ByteArray): RemoteAdminTargetDto? =
        store.fetchTargetByPrefix(radioID, publicKeyPrefix)?.takeIf { it.isSensor && it.isConnected }

    private suspend fun requireSensorAdmin(sessionID: Uuid): RemoteAdminTargetDto {
        val session = store.fetchTargetById(sessionID)?.takeIf { it.isSensor }
        throw when {
            session == null -> RemoteNodeError.SessionNotFound
            !session.isConnected -> RemoteNodeError.NotConnected
            !session.isAdmin -> RemoteNodeError.PermissionDenied
            else -> return session
        }
    }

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
