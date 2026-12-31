@file:Suppress("MatchingDeclarationName")

package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import one.meshcore.meshcore.SelfInfo
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import one.meshcore.time.formatUtcCliClockPlatform

object LocalCommandOutput {
    const val OK = "OK"
    const val OK_REBOOTING = "OK - rebooting"
    const val OK_POWERING_OFF = "OK - powering off"
    const val ZERO_HOP_ADVERT = "OK - zero-hop advert sent"
    const val FLOOD_ADVERT = "OK - flood advert sent"
    const val UNKNOWN_CUSTOM_VAR = "can't find custom var"
    const val NO_CUSTOM_VARS = "no custom var"

    fun value(text: String): String = "> $text"
    fun unknownVar(key: String): String = "Unknown var $key"
    fun customVarSet(key: String, value: String): String = "Var $key set to $value"

    fun customVarList(vars: Map<String, String>): String {
        if (vars.isEmpty()) return NO_CUSTOM_VARS
        val lines = vars.keys.sorted().joinToString("\n") { "$it=${vars[it].orEmpty()}" }
        return "${vars.size} vars\n$lines"
    }

    fun clock(epochSeconds: Long): String = formatUtcCliClockPlatform(epochSeconds)
    fun clockSet(epochSeconds: Long): String = "OK - clock set: ${formatUtcCliClockPlatform(epochSeconds)}"
    fun hex(data: ByteArray): String = data.toUppercaseHex()

    fun radio(info: SelfInfo): String = "${decimal(info.radioFrequency)},${decimal(info.radioBandwidth)}," +
        "${info.radioSpreadingFactor},${info.radioCodingRate}"

    fun decimal(value: Double): String = trimZeros(
        formatFixed(value, DECIMAL_PLACES, FixedRoundingMode.HALF_AWAY_FROM_ZERO),
    )

    fun coordinate(value: Double): String = trimZeros(
        formatFixed(value, COORDINATE_PLACES, FixedRoundingMode.HALF_AWAY_FROM_ZERO),
    )

    private fun trimZeros(formatted: String): String =
        if ('.' in formatted) formatted.trimEnd('0').trimEnd('.') else formatted

    private const val DECIMAL_PLACES = 3
    private const val COORDINATE_PLACES = 6
}

internal suspend fun ToolsCliSession.dispatchRadioCli(raw: String): Boolean {
    val bridge = local ?: return false
    if (!bridge.supportsRadioCli() || !RadioCliPassthrough.shouldSend(raw)) return false
    @Suppress("TooGenericExceptionCaught")
    try {
        output(bridge.runCliCommand(raw))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        appendOutput(localCommandErrorText(error), CLIOutputType.ERROR)
    }
    return true
}

internal suspend fun ToolsCliSession.handleLocalCommand(command: CliLocalCommand): Boolean {
    val bridge = local ?: run {
        appendOutput(messages.notConnected, CLIOutputType.ERROR)
        return true
    }
    if (command == CliLocalCommand.PowerOff && !bridge.supportsRadioCli()) {
        appendOutput("${messages.unknownCommand} ${command.displayName}", CLIOutputType.ERROR)
        return true
    }
    if (command.requiresConfirmation) {
        pendingConfirmation = command
    } else {
        executeLocal(command)
    }
    return true
}

internal fun ToolsCliSession.localCommandErrorText(error: Throwable): String =
    messages.deviceErrorText(error) ?: error.message?.takeIf { it.isNotBlank() } ?: messages.timeout

@Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod")
internal suspend fun ToolsCliSession.executeLocal(command: CliLocalCommand) {
    val bridge = local ?: run {
        appendOutput(messages.notConnected, CLIOutputType.ERROR)
        return
    }
    val owner = claimIfIdle()
    try {
        when (command) {
            CliLocalCommand.Clock -> output(LocalCommandOutput.clock(bridge.getTime()))
            CliLocalCommand.ClockSync -> output(LocalCommandOutput.clockSet(bridge.syncClock()))
            CliLocalCommand.Ver -> {
                val cap = bridge.deviceCapabilities()
                output("${cap.version} (Build: ${cap.firmwareBuild})")
            }
            CliLocalCommand.Board -> output(bridge.deviceCapabilities().model)
            is CliLocalCommand.Advert -> {
                bridge.sendAdvert(command.flood)
                output(if (command.flood) LocalCommandOutput.FLOOD_ADVERT else LocalCommandOutput.ZERO_HOP_ADVERT)
            }
            CliLocalCommand.Reboot -> {
                bridge.reboot()
                output(LocalCommandOutput.OK_REBOOTING)
            }
            CliLocalCommand.PowerOff -> {
                bridge.powerOffRadio()
                output(LocalCommandOutput.OK_POWERING_OFF)
            }
            is CliLocalCommand.GetKey -> runLocalGet(bridge, command.key)
            is CliLocalCommand.SetName -> {
                adoptDeviceName(bridge.setName(command.name))
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetLatitude -> {
                bridge.setLatitude(command.latitude)
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetLongitude -> {
                bridge.setLongitude(command.longitude)
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetTxPower -> {
                bridge.setTxPower(command.power)
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetRadio -> {
                bridge.setRadio(command.frequencyMHz, command.bandwidthKHz, command.spreadingFactor, command.codingRate)
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetFrequency -> {
                bridge.setFrequency(command.frequencyMHz)
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetMultiAcks -> {
                bridge.setMultiAcks(command.value)
                output(LocalCommandOutput.OK)
            }
            is CliLocalCommand.SetPathHashMode -> {
                bridge.setPathHashMode(command.mode)
                output(LocalCommandOutput.OK)
            }
            CliLocalCommand.GetCustomVars -> runLocalCustomVars(bridge, key = null)
            is CliLocalCommand.GetCustomVar -> runLocalCustomVars(bridge, command.key)
            is CliLocalCommand.SetCustomVar -> {
                val ok = bridge.setCustomVar(command.key, command.value)
                output(
                    if (ok) {
                        LocalCommandOutput.customVarSet(command.key, command.value)
                    } else {
                        LocalCommandOutput.UNKNOWN_CUSTOM_VAR
                    },
                )
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        appendOutput(localCommandErrorText(error), CLIOutputType.ERROR)
    } finally {
        if (owner != null) clearWaitingIfCurrent(owner)
    }
}

private suspend fun ToolsCliSession.runLocalGet(bridge: ToolsCliLocalBridge, key: CliLocalKey) {
    val text = when (key) {
        CliLocalKey.NAME -> LocalCommandOutput.value(bridge.selfInfo().name)
        CliLocalKey.LAT -> LocalCommandOutput.value(LocalCommandOutput.coordinate(bridge.selfInfo().latitude))
        CliLocalKey.LON -> LocalCommandOutput.value(LocalCommandOutput.coordinate(bridge.selfInfo().longitude))
        CliLocalKey.TX -> LocalCommandOutput.value(bridge.selfInfo().txPower.toString())
        CliLocalKey.RADIO -> LocalCommandOutput.value(LocalCommandOutput.radio(bridge.selfInfo()))
        CliLocalKey.FREQ -> LocalCommandOutput.value(LocalCommandOutput.decimal(bridge.selfInfo().radioFrequency))
        CliLocalKey.PUBLIC_KEY ->
            LocalCommandOutput.value(LocalCommandOutput.hex(bridge.selfInfo().publicKey.toByteArray()))
        CliLocalKey.MULTI_ACKS -> LocalCommandOutput.value(bridge.selfInfo().multiAcks.toString())
        CliLocalKey.PATH_HASH_MODE -> LocalCommandOutput.value(bridge.deviceCapabilities().pathHashMode.toString())
        CliLocalKey.BAT -> LocalCommandOutput.value("${bridge.batteryMillivolts()} mV")
    }
    output(text)
}

private suspend fun ToolsCliSession.runLocalCustomVars(bridge: ToolsCliLocalBridge, key: String?) {
    val vars = bridge.getCustomVars()
    completionEngine.updateCustomVarKeys(vars.keys.toList())
    output(
        if (key == null) {
            LocalCommandOutput.customVarList(vars)
        } else {
            vars[key]?.let(LocalCommandOutput::value) ?: LocalCommandOutput.unknownVar(key)
        },
    )
}

internal fun ToolsCliSession.renderParseError(error: CliLocalParseError) {
    val text = when (error) {
        is CliLocalParseError.BadArguments -> when (error.usage) {
            CliLocalUsage.GET -> messages.usageGet
            CliLocalUsage.SET -> messages.usageSet
            CliLocalUsage.SET_RADIO -> messages.usageSetRadio
        }
        CliLocalParseError.ValueOutOfRange -> messages.invalidValue
        CliLocalParseError.InvalidCustomVarToken -> messages.invalidCustomVarToken
    }
    appendOutput(text, CLIOutputType.ERROR)
}
