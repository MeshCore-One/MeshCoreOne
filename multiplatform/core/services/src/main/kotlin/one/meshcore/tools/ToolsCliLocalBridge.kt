package one.meshcore.tools

import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.DeviceCapabilities
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.SelfInfo
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeCliCoordinator
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.RemoteContactLoginOptions
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.login
import one.meshcore.remotenode.loginContact
import one.meshcore.remotenode.sendRawCLICommand
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.settings.ManualRadioParams
import one.meshcore.settings.SettingsService
import one.meshcore.settings.SettingsServiceError
import one.meshcore.settings.applyManualRadioParams
import one.meshcore.settings.setFrequencyVerified
import one.meshcore.settings.setMultiAcks
import one.meshcore.settings.setNodeName
import one.meshcore.settings.setPathHashMode
import one.meshcore.settings.setTxPowerVerified
import one.meshcore.settings.toDomainSelfInfo
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.ExperimentalTime

interface ToolsCliLocalBridge {
    fun supportsRadioCli(): Boolean = false

    suspend fun runCliCommand(command: String): String = error("runCliCommand is not supported on this bridge")

    suspend fun powerOffRadio(): Unit = error("powerOffRadio is not supported on this bridge")

    suspend fun selfInfo(): SelfInfo

    suspend fun deviceCapabilities(): DeviceCapabilities

    suspend fun getTime(): Long

    suspend fun syncClock(): Long

    suspend fun batteryMillivolts(): Int

    suspend fun getCustomVars(): Map<String, String>

    suspend fun setCustomVar(key: String, value: String): Boolean

    suspend fun sendAdvert(flood: Boolean)

    suspend fun reboot()

    suspend fun setName(name: String): String

    suspend fun setLatitude(latitude: Double)

    suspend fun setLongitude(longitude: Double)

    suspend fun setTxPower(power: Int)

    suspend fun setRadio(frequencyMHz: Double, bandwidthKHz: Double, spreadingFactor: Int, codingRate: Int)

    suspend fun setFrequency(frequencyMHz: Double)

    suspend fun setMultiAcks(value: Int)

    suspend fun setPathHashMode(mode: Int)
}

@OptIn(ExperimentalTime::class)
class ServiceToolsCliLocalBridge(
    private val engine: RustRuntimeHost,
    private val clock: Clock = Clock.System,
    private val advertSend: suspend (Boolean) -> Unit = { engine.applyRadioWrite(FfiRadioWrite.SendAdvertisement(it)) },
    private val radioCliSupported: () -> Boolean = { false },
    private val settingsService: () -> SettingsService? = { null },
    private val powerOff: (suspend () -> Unit)? = null,
    private val setDeviceLatitude: suspend (Double) -> Unit = {},
    private val setDeviceLongitude: suspend (Double) -> Unit = {},
    private val onNameAdopted: (String) -> Unit = {},
) : ToolsCliLocalBridge {
    private fun requireSettings(): SettingsService = settingsService() ?: error("No radio connected")

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ServiceToolsCliLocalBridge) return false
        return engine === other.engine
    }

    override fun hashCode(): Int = engine.hashCode()

    override fun supportsRadioCli(): Boolean = radioCliSupported()

    override suspend fun powerOffRadio() = (powerOff ?: error("powerOffRadio is not supported on this bridge"))()

    override suspend fun runCliCommand(command: String): String {
        val settings = settingsService() ?: return engine.execOp { rt, c -> rt.runRadioCliCommand(command, c) }
        return try {
            settings.runCliCommand(command)
        } catch (error: SettingsServiceError.SessionError) {
            throw error.sessionError
        }
    }

    override suspend fun selfInfo(): SelfInfo = engine.execOp { rt, c -> rt.refreshDeviceInfo(c) }.toDomainSelfInfo()

    override suspend fun deviceCapabilities(): DeviceCapabilities {
        val d = engine.execOp { rt, c -> rt.queryDevice(c) }
        return DeviceCapabilities(
            d.firmwareVersion.toInt(), d.maxContacts.toInt(), d.maxChannels.toInt(), d.blePin.toLong(),
            d.firmwareBuild, d.model, d.version, d.clientRepeat, d.pathHashMode.toInt(),
        )
    }

    override suspend fun getTime(): Long = engine.execOp { rt, c -> rt.getTime(c) }.toLong()

    override suspend fun syncClock(): Long {
        val now = clock.now().epochSeconds
        engine.applyRadioWrite(FfiRadioWrite.SetTime(now.coerceIn(0L, UInt.MAX_VALUE.toLong()).toUInt()))
        return now
    }

    override suspend fun batteryMillivolts(): Int = engine.execOp { rt, c -> rt.getBattery(c) }.levelMv.toInt()

    override suspend fun getCustomVars(): Map<String, String> = engine.execOp { rt, c -> rt.getCustomVars(c) }

    override suspend fun setCustomVar(key: String, value: String): Boolean = try {
        engine.applyRadioWrite(FfiRadioWrite.SetCustomVar(key, value))
        true
    } catch (e: MeshBridgeException) {
        if (e.isUnknownCustomVar()) false else throw e
    }

    override suspend fun sendAdvert(flood: Boolean) = advertSend(flood)

    override suspend fun reboot() = engine.applyRadioWrite(FfiRadioWrite.Reboot)

    override suspend fun setName(name: String): String = requireSettings().setNodeName(name).also(onNameAdopted)

    override suspend fun setLatitude(latitude: Double) = setDeviceLatitude(latitude)

    override suspend fun setLongitude(longitude: Double) = setDeviceLongitude(longitude)

    override suspend fun setTxPower(power: Int) = requireSettings().setTxPowerVerified(power)

    override suspend fun setRadio(frequencyMHz: Double, bandwidthKHz: Double, spreadingFactor: Int, codingRate: Int) {
        requireSettings().applyManualRadioParams(
            ManualRadioParams(frequencyMHz, bandwidthKHz, spreadingFactor, codingRate, txPower = null),
        )
    }

    override suspend fun setFrequency(frequencyMHz: Double) = requireSettings().setFrequencyVerified(frequencyMHz)

    override suspend fun setMultiAcks(value: Int) = requireSettings().setMultiAcks(value)

    override suspend fun setPathHashMode(mode: Int) = requireSettings().setPathHashMode(mode)
}

private fun MeshBridgeException.isUnknownCustomVar(): Boolean = code == BridgeErrorCode.INVALID_INPUT ||
    (code == BridgeErrorCode.DEVICE_ERROR && firmwareErrorCode == ILLEGAL_ARGUMENT_FIRMWARE_CODE)

private const val ILLEGAL_ARGUMENT_FIRMWARE_CODE = 6

interface ToolsCliRemoteBridge {
    val storesPasswordOnLogin: Boolean get() = false

    suspend fun radioId(): Uuid?

    suspend fun retrievePassword(publicKey: ByteArray): String?

    suspend fun deletePassword(publicKey: ByteArray)

    suspend fun storePassword(password: String, publicKey: ByteArray)

    suspend fun createSession(radioID: Uuid, contact: ContactDto): Uuid =
        throw UnsupportedOperationException("Use loginContact")

    suspend fun login(sessionID: Uuid, password: String): Boolean

    suspend fun loginContact(radioID: Uuid, contact: ContactDto, password: String): Uuid? {
        val sessionId = createSession(radioID, contact)
        return if (login(sessionId, password)) sessionId else null
    }

    suspend fun logout(sessionID: Uuid)

    suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration? = null): String
}

class ServiceToolsCliRemoteBridge(
    private val radioIdProvider: () -> Uuid?,
    private val remoteNodeService: RemoteNodeService,
    private val nodeCliCoordinator: NodeCliCoordinator,
    private val passwordStore: NodePasswordStore,
) : ToolsCliRemoteBridge {
    override val storesPasswordOnLogin: Boolean get() = true

    override suspend fun radioId(): Uuid? = radioIdProvider()

    override suspend fun retrievePassword(publicKey: ByteArray): String? =
        passwordStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey)

    override suspend fun deletePassword(publicKey: ByteArray) {
        passwordStore.deletePassword(NodePasswordScope.REMOTE_ADMIN, publicKey)
    }

    override suspend fun storePassword(password: String, publicKey: ByteArray) {
        passwordStore.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, password)
    }

    override suspend fun login(sessionID: Uuid, password: String): Boolean = remoteNodeService.login(
        sessionID = sessionID,
        password = password,
        priority = MeshRequestPriority.INTERACTIVE,
    ).success

    override suspend fun loginContact(radioID: Uuid, contact: ContactDto, password: String): Uuid? {
        val (sessionId, result) = remoteNodeService.loginContact(
            radioID = radioID,
            contact = contact,
            password = password,
            options = RemoteContactLoginOptions(
                priority = MeshRequestPriority.INTERACTIVE,
                rememberPassword = true,
            ),
        )
        return sessionId.takeIf { result.success }
    }

    override suspend fun logout(sessionID: Uuid) {
        remoteNodeService.logout(sessionID)
    }

    override suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration?): String =
        if (timeout != null) {
            nodeCliCoordinator.sendRawCLICommand(sessionID, command, timeout)
        } else {
            nodeCliCoordinator.sendRawCLICommand(sessionID, command)
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ServiceToolsCliRemoteBridge) return false
        return remoteNodeService === other.remoteNodeService &&
            nodeCliCoordinator === other.nodeCliCoordinator &&
            passwordStore === other.passwordStore
    }

    override fun hashCode(): Int {
        var result = remoteNodeService.hashCode()
        result = HASH_MULTIPLIER * result + nodeCliCoordinator.hashCode()
        result = HASH_MULTIPLIER * result + passwordStore.hashCode()
        return result
    }

    private companion object {
        const val HASH_MULTIPLIER = 31
    }
}
