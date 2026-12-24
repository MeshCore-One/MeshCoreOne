package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import one.meshcore.meshcore.SelfInfo
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import one.meshcore.time.formatUtcCliClockPlatform

private val FREQUENCY_RANGE_MHZ = 150.0..2500.0
private val BANDWIDTH_RANGE_KHZ = 7.0..500.0
private val SPREADING_FACTOR_RANGE = 5..12
private val CODING_RATE_RANGE = 5..8
private val LATITUDE_RANGE = -90.0..90.0
private val LONGITUDE_RANGE = -180.0..180.0
private val MULTI_ACKS_RANGE = 0..1
private val PATH_HASH_MODE_RANGE = 0..2
private val TX_POWER_RANGE = -128..127

private const val CUSTOM_VAR_DUMP_KEY = "custom"
private const val CUSTOM_VAR_ESCAPE_PREFIX = "_"
private const val MAX_CUSTOM_VAR_PAIR_BYTES = 139
private const val RADIO_FIELD_COUNT = 4

sealed interface CliLocalParseResult {
    data object NotLocal : CliLocalParseResult
    data class Command(val command: CliLocalCommand) : CliLocalParseResult
    data class Invalid(val error: CliLocalParseError) : CliLocalParseResult
}

sealed interface CliLocalParseError {
    data class BadArguments(val usage: CliLocalUsage) : CliLocalParseError
    data object ValueOutOfRange : CliLocalParseError
    data object InvalidCustomVarToken : CliLocalParseError
}

enum class CliLocalUsage { GET, SET, SET_RADIO }

object CliLocalCommandParser {
    fun parse(line: String): CliLocalParseResult {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return CliLocalParseResult.NotLocal
        val parts = trimmed.split(" ", limit = 2)
        val rest = parts.getOrElse(1) { "" }
        return when (parts[0].lowercase()) {
            "clock" -> CliLocalParseResult.Command(
                if (rest.trim().equals("sync", ignoreCase = true)) CliLocalCommand.ClockSync else CliLocalCommand.Clock,
            )
            "ver" -> CliLocalParseResult.Command(CliLocalCommand.Ver)
            "board" -> CliLocalParseResult.Command(CliLocalCommand.Board)
            "advert", "advert.zerohop" -> CliLocalParseResult.Command(CliLocalCommand.Advert(flood = false))
            "floodadv" -> CliLocalParseResult.Command(CliLocalCommand.Advert(flood = true))
            "reboot" -> CliLocalParseResult.Command(CliLocalCommand.Reboot)
            "poweroff", "shutdown" -> CliLocalParseResult.Command(CliLocalCommand.PowerOff)
            "get" -> parseGet(rest)
            "set" -> parseSet(rest)
            else -> CliLocalParseResult.NotLocal
        }
    }

    private fun parseGet(rest: String): CliLocalParseResult {
        val rawToken = rest.split(" ").firstOrNull { it.isNotEmpty() }.orEmpty()
        if (rawToken.isEmpty()) return CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.GET))
        val lowered = rawToken.lowercase()
        if (lowered == CUSTOM_VAR_DUMP_KEY) return CliLocalParseResult.Command(CliLocalCommand.GetCustomVars)
        CliLocalKey.fromRaw(lowered)?.let { return CliLocalParseResult.Command(CliLocalCommand.GetKey(it)) }
        val key = rawToken.removePrefix(CUSTOM_VAR_ESCAPE_PREFIX)
        return when {
            key.isEmpty() -> CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.GET))
            !isValidCustomVarKey(key) -> CliLocalParseResult.Invalid(CliLocalParseError.InvalidCustomVarToken)
            else -> CliLocalParseResult.Command(CliLocalCommand.GetCustomVar(key))
        }
    }

    private fun parseSet(rest: String): CliLocalParseResult {
        val trimmed = rest.trim()
        if (trimmed.isEmpty()) return CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET))
        val parts = trimmed.split(" ", limit = 2)
        val keyToken = parts[0]
        val value = parts.getOrElse(1) { "" }.trim()
        val typed = CliLocalKey.fromRaw(keyToken.lowercase()) ?: return parseCustomSet(keyToken, value)
        return when (typed) {
            CliLocalKey.NAME -> if (value.isEmpty()) {
                CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET))
            } else {
                CliLocalParseResult.Command(CliLocalCommand.SetName(value))
            }
            CliLocalKey.LAT -> parseDoubleArg(value, LATITUDE_RANGE, CliLocalCommand::SetLatitude)
            CliLocalKey.LON -> parseDoubleArg(value, LONGITUDE_RANGE, CliLocalCommand::SetLongitude)
            CliLocalKey.TX -> parseIntArg(value, TX_POWER_RANGE, CliLocalCommand::SetTxPower)
            CliLocalKey.RADIO -> parseRadio(value)
            CliLocalKey.FREQ -> parseDoubleArg(value, FREQUENCY_RANGE_MHZ, CliLocalCommand::SetFrequency)
            CliLocalKey.MULTI_ACKS -> parseIntArg(value, MULTI_ACKS_RANGE, CliLocalCommand::SetMultiAcks)
            CliLocalKey.PATH_HASH_MODE -> parseIntArg(value, PATH_HASH_MODE_RANGE, CliLocalCommand::SetPathHashMode)
            CliLocalKey.PUBLIC_KEY, CliLocalKey.BAT ->
                CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET))
        }
    }

    private fun parseCustomSet(keyToken: String, value: String): CliLocalParseResult {
        val key = keyToken.removePrefix(CUSTOM_VAR_ESCAPE_PREFIX)
        if (key.isEmpty() || value.isEmpty()) {
            return CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET))
        }
        val oversized = "$key:$value".encodeToByteArray().size > MAX_CUSTOM_VAR_PAIR_BYTES
        if (!isValidCustomVarKey(key) || value.contains(',') || oversized) {
            return CliLocalParseResult.Invalid(CliLocalParseError.InvalidCustomVarToken)
        }
        return CliLocalParseResult.Command(CliLocalCommand.SetCustomVar(key, value))
    }

    private fun parseRadio(value: String): CliLocalParseResult {
        val fields = value.split(",").map { it.trim() }
        if (fields.size != RADIO_FIELD_COUNT) {
            return CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET_RADIO))
        }
        val freq = fields[0].toDoubleOrNull() ?: return invalidRadio()
        val bw = fields[1].toDoubleOrNull() ?: return invalidRadio()
        val sf = fields[2].toIntOrNull() ?: return invalidRadio()
        val cr = fields[3].toIntOrNull() ?: return invalidRadio()
        val rfValid = freq in FREQUENCY_RANGE_MHZ && bw in BANDWIDTH_RANGE_KHZ
        val loraValid = sf in SPREADING_FACTOR_RANGE && cr in CODING_RATE_RANGE
        return if (rfValid && loraValid) {
            CliLocalParseResult.Command(CliLocalCommand.SetRadio(freq, bw, sf, cr))
        } else {
            CliLocalParseResult.Invalid(CliLocalParseError.ValueOutOfRange)
        }
    }

    private fun invalidRadio(): CliLocalParseResult =
        CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET_RADIO))

    private fun parseDoubleArg(
        value: String,
        range: ClosedFloatingPointRange<Double>,
        build: (Double) -> CliLocalCommand,
    ): CliLocalParseResult {
        val parsed = value.toDoubleOrNull()
            ?: return CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET))
        return if (parsed in range) {
            CliLocalParseResult.Command(build(parsed))
        } else {
            CliLocalParseResult.Invalid(CliLocalParseError.ValueOutOfRange)
        }
    }

    private fun parseIntArg(value: String, range: IntRange, build: (Int) -> CliLocalCommand): CliLocalParseResult {
        val parsed = value.toIntOrNull()
            ?: return CliLocalParseResult.Invalid(CliLocalParseError.BadArguments(CliLocalUsage.SET))
        return if (parsed in range) {
            CliLocalParseResult.Command(build(parsed))
        } else {
            CliLocalParseResult.Invalid(CliLocalParseError.ValueOutOfRange)
        }
    }

    private fun isValidCustomVarKey(key: String): Boolean = key.isNotEmpty() && key.none { it == ':' || it == ',' }
}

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
        CliLocalKey.PUBLIC_KEY -> LocalCommandOutput.value(LocalCommandOutput.hex(bridge.selfInfo().publicKey))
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
