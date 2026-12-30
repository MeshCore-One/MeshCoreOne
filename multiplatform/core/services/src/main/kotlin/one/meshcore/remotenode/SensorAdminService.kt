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
        val pwdSource = if (password != null) {
            LoginPasswordSource.Explicit(password.encodeToByteArray())
        } else {
            LoginPasswordSource.StoredRequired
        }
        val persistence = when {
            password == null -> LoginPasswordPersistence.PreserveStored
            login.rememberPassword -> LoginPasswordPersistence.StoreOrDelete(remember = true)
            else -> LoginPasswordPersistence.StoreOrDelete(remember = false)
        }
        val completed = host.executeLogin(
            target = FfiRemoteLoginTarget.Sensor(
                contactId = contact.id.toFfiBytes(),
                password = pwdSource,
                passwordPersistence = persistence,
                requireAdmin = login.requireAdmin,
                useFloodOverride = login.useFloodOverride,
            ),
            onRetryingViaFlood = login.onRetryingViaFlood,
        )
        return store.fetchTargetById(completed.id.toMc1Uuid()) ?: throw RemoteNodeError.SessionNotFound
    }

    suspend fun fetchSensorSettings(sessionID: Uuid): List<SensorSetting> {
        requireSensorAdmin(sessionID)
        val settings = mutableListOf<SensorSetting>()
        val keys = mutableSetOf<String>()
        var expectedTotal: Int? = null
        var offset = 0
        while (true) {
            val command = if (offset == 0) SENSOR_LIST_COMMAND else "$SENSOR_LIST_COMMAND $offset"
            val page = SensorSettingsResponseParser.list(sendRawCommand(sessionID, command), offset)
            if (expectedTotal != null && expectedTotal != page.total) throw RemoteNodeError.InvalidResponse
            expectedTotal = page.total
            for (setting in page.settings) {
                if (!keys.add(setting.key)) throw RemoteNodeError.InvalidResponse
                settings += setting
            }
            offset = page.next ?: return settings
        }
    }

    suspend fun setSensorSetting(sessionID: Uuid, setting: SensorSetting, value: String): SensorSetting {
        val command = setting.command(value)
        requireSensorAdmin(sessionID)
        acceptedOrUnknown(sentOrUnknown(sessionID, command))
        return SensorSetting(setting.key, value)
    }

    private suspend fun sentOrUnknown(sessionID: Uuid, command: String): String = try {
        sendRawCommand(sessionID, command)
    } catch (_: RemoteNodeError.Timeout) {
        throw RemoteNodeError.SensorOutcomeUnknown
    } catch (_: RemoteNodeError.SessionError) {
        throw RemoteNodeError.SensorOutcomeUnknown
    }

    private fun acceptedOrUnknown(response: String) {
        try {
            SensorSettingsResponseParser.accepted(response)
        } catch (rejected: RemoteNodeError.SensorSettingRejected) {
            throw rejected
        } catch (_: RemoteNodeError) {
            throw RemoteNodeError.SensorOutcomeUnknown
        }
    }

    suspend fun rebootSensor(sessionID: Uuid) {
        sendRawCommand(sessionID, SENSOR_REBOOT_COMMAND)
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
        const val SENSOR_LIST_COMMAND = "sensor list"
        const val SENSOR_REBOOT_COMMAND = "reboot"
    }
}

data class SensorLogin(
    val rememberPassword: Boolean = true,
    val requireAdmin: Boolean = true,
    val useFloodOverride: Boolean = false,
    val onRetryingViaFlood: (suspend () -> Unit)? = null,
)
