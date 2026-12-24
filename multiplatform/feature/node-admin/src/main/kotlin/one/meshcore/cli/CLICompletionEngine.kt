package one.meshcore.cli

import one.meshcore.model.RemoteNodeRole
import one.meshcore.tools.CliLocalKey
import one.meshcore.tools.RadioCliPassthrough

enum class CliRemoteTarget {
    REPEATER,
    ROOM,
    SENSOR,
    RADIO,
}

fun RemoteNodeRole.toCliRemoteTarget(): CliRemoteTarget = when (this) {
    RemoteNodeRole.REPEATER -> CliRemoteTarget.REPEATER
    RemoteNodeRole.ROOM_SERVER -> CliRemoteTarget.ROOM
    RemoteNodeRole.SENSOR -> CliRemoteTarget.SENSOR
}

class CLICompletionEngine {

    var nodeNames: List<String> = emptyList()
        private set

    fun updateNodeNames(names: List<String>) {
        nodeNames = names
    }

    var customVarKeys: List<String> = emptyList()
        private set

    fun updateCustomVarKeys(keys: List<String>) {
        customVarKeys = keys
    }

    var radioCLIEnabled: Boolean = false

    private val argumentCompletions = ArgumentCompletions()

    fun completions(
        input: String,
        isLocal: Boolean,
        includeSessionCommands: Boolean = true,
        remoteTarget: CliRemoteTarget? = null,
    ): List<String> {
        val trimmed = input.trim()

        if (trimmed.isEmpty()) {
            return availableCommands(isLocal, includeSessionCommands, remoteTarget).sorted()
        }

        val parts = trimmed.split(" ")
        val command = parts[0].lowercase()

        return if (parts.size == 1 && !input.endsWith(" ")) {
            availableCommands(isLocal, includeSessionCommands, remoteTarget)
                .filter { it.startsWith(command) }
                .sorted()
        } else {
            val argPrefix = if (parts.size > 1) parts[1].lowercase() else ""
            completeArguments(command, parts, argPrefix, input.endsWith(" "), isLocal, remoteTarget)
        }
    }

    private fun completeArguments(
        command: String,
        parts: List<String>,
        prefix: String,
        endsWithSpace: Boolean,
        isLocal: Boolean,
        remoteTarget: CliRemoteTarget?,
    ): List<String> {
        val argPosition = if (endsWithSpace) parts.size else parts.size - 1
        if (remoteTarget == CliRemoteTarget.SENSOR && !isLocal && command !in sensorArgumentCommands) {
            return emptyList()
        }

        return when (command) {
            "session", "login", "log", "powersaving", "clear", "clock", "start" ->
                if (argPosition == 1) completeFirstArg(command, prefix) else emptyList()

            "get" -> if (argPosition == 1) completeGetKey(parts, prefix, isLocal, remoteTarget) else emptyList()

            "set" -> completeSetArgs(argPosition, parts, prefix, isLocal, remoteTarget)

            "sensor" -> if (argPosition == 1 && !isLocal) {
                sensorSubcommands.filter { it.startsWith(prefix) }.sorted()
            } else {
                emptyList()
            }

            "gps" -> if (usesGps(isLocal)) {
                argumentCompletions.completeGpsArgs(
                    argPosition,
                    parts,
                    prefix,
                    commonCli = usesCommonCliGps(isLocal, remoteTarget),
                )
            } else {
                emptyList()
            }

            "region" -> argumentCompletions.completeRegionArgs(argPosition, parts, prefix)
            else -> emptyList()
        }
    }

    private fun completeGetKey(
        parts: List<String>,
        prefix: String,
        isLocal: Boolean,
        remoteTarget: CliRemoteTarget?,
    ): List<String> = when {
        isLocal -> {
            val typed = buildList {
                addAll(localGetKeys)
                add(CUSTOM_VAR_DUMP_KEY)
                if (radioCLIEnabled) {
                    addAll(RadioCliPassthrough.GET_SET_KEYS)
                    addAll(RadioCliPassthrough.GET_ONLY_KEYS)
                }
            }
            localKeyCompletions(typed, parts)
        }
        remoteTarget == CliRemoteTarget.RADIO -> radioCliKeys(isGet = true, prefix = prefix)
        remoteTarget == CliRemoteTarget.SENSOR -> sensorGetKeys.filter { it.startsWith(prefix) }.sorted()
        else -> remoteGetSetKeys(serialOnlyGetParams, remoteTarget, prefix)
    }

    private fun completeSetArgs(
        argPosition: Int,
        parts: List<String>,
        prefix: String,
        isLocal: Boolean,
        remoteTarget: CliRemoteTarget?,
    ): List<String> = when {
        argPosition == 1 -> when {
            isLocal -> {
                val typed = buildList {
                    addAll(localSetKeys)
                    if (radioCLIEnabled) {
                        addAll(RadioCliPassthrough.GET_SET_KEYS)
                        addAll(RadioCliPassthrough.SET_ONLY_KEYS)
                    }
                }
                localKeyCompletions(typed, parts)
            }
            remoteTarget == CliRemoteTarget.RADIO -> radioCliKeys(isGet = false, prefix = prefix)
            remoteTarget == CliRemoteTarget.SENSOR -> sensorSetKeys.filter { it.startsWith(prefix) }.sorted()
            else -> remoteGetSetKeys(serialOnlySetParams, remoteTarget, prefix)
        }

        argPosition == 2 && parts.size >= 2 ->
            argumentCompletions.completeSetValue(
                param = parts[1].lowercase(),
                prefix = if (parts.size > 2) parts[2].lowercase() else "",
            )

        else -> emptyList()
    }

    private fun completeFirstArg(command: String, prefix: String): List<String> = when (command) {
        "session" -> argumentCompletions.completeSessionArgs(prefix)
        "login" -> nodeNames.filter { it.lowercase().startsWith(prefix) }.sorted()
        "log" -> logSubcommands.filter { it.startsWith(prefix) }.sorted()
        "powersaving" -> onOffValues.filter { it.startsWith(prefix) }.sorted()
        "clear" -> clearSubcommands.filter { it.startsWith(prefix) }.sorted()
        "clock" -> clockSubcommands.filter { it.startsWith(prefix) }.sorted()
        "start" -> startSubcommands.filter { it.startsWith(prefix) }.sorted()
        else -> emptyList()
    }

    private fun availableCommands(
        isLocal: Boolean,
        includeSessionCommands: Boolean,
        remoteTarget: CliRemoteTarget?,
    ): List<String> {
        val commands = builtInCommands.toMutableList()

        if (includeSessionCommands && remoteTarget != CliRemoteTarget.SENSOR) {
            commands += sessionCommands
        }

        when {
            isLocal -> {
                commands += localOnlyCommands
                commands += localRadioCommands
                if (radioCLIEnabled) commands += "gps"
            }
            remoteTarget == CliRemoteTarget.SENSOR -> commands += sensorCommands
            remoteTarget == CliRemoteTarget.RADIO -> commands += radioCommands
            remoteTarget == CliRemoteTarget.ROOM -> commands += roomCommands
            else -> commands += repeaterCommands
        }

        return commands
    }

    private fun radioCliKeys(isGet: Boolean, prefix: String): List<String> {
        val keys = (RadioCliPassthrough.GET_SET_KEYS + remoteRadioKeys).toMutableSet()
        if (isGet) {
            keys += RadioCliPassthrough.GET_ONLY_KEYS
            keys += "freq"
        } else {
            keys += RadioCliPassthrough.SET_ONLY_KEYS
        }
        return keys.filter { it.startsWith(prefix) }.sorted()
    }

    private fun remoteGetSetKeys(
        serialOnly: Set<String>,
        remoteTarget: CliRemoteTarget?,
        prefix: String,
    ): List<String> = getSetParams
        .filter { it !in serialOnly }
        .filter { remoteTarget != CliRemoteTarget.ROOM || it !in roomExcludedParams }
        .filter { it.startsWith(prefix) }
        .sorted()

    private fun usesGps(isLocal: Boolean): Boolean = if (isLocal) radioCLIEnabled else true

    private fun usesCommonCliGps(isLocal: Boolean, remoteTarget: CliRemoteTarget?): Boolean =
        !isLocal && remoteTarget != CliRemoteTarget.RADIO

    private fun localKeyCompletions(typed: List<String>, parts: List<String>): List<String> {
        val lowered = (if (parts.size > 1) parts[1] else "").lowercase()
        val typedMatches = typed.filter { it.startsWith(lowered) }
        val customMatches = customVarKeys.filter { it.lowercase().startsWith(lowered) }
        return (typedMatches + customMatches).toSet().sorted()
    }

    private inner class ArgumentCompletions {
        fun completeSessionArgs(prefix: String): List<String> {
            val suggestions = sessionSubcommands.filter { it.startsWith(prefix) }.toMutableList()
            suggestions += nodeNames.filter { it.lowercase().startsWith(prefix) }
            return suggestions.sorted()
        }

        fun completeSetValue(param: String, prefix: String): List<String> = when (param) {
            "path.hash.mode" -> pathHashModeValues.filter { it.startsWith(prefix) }.sorted()
            "loop.detect" -> loopDetectValues.filter { it.startsWith(prefix) }.sorted()
            "repeat", "allow.read.only", "bridge.enabled",
            "radio.rxgain", "radio.fem.rxgain", "radio.fem.txgain", "cad", "buzzer",
            -> onOffValues.filter { it.startsWith(prefix) }.sorted()

            "multi.acks", "wifi.enabled",
            "ui.show_clock", "ui.backlight_on_keys", "ui.backlight_on_msgs",
            "ui.auto_off_blank", "ui.auto_off_keep_msgs", "ui.nd_name",
            -> zeroOneValues.filter { it.startsWith(prefix) }.sorted()

            "bridge.source" -> bridgeSourceValues.filter { it.startsWith(prefix) }.sorted()
            "advert.loc" -> gpsAdvertValues.filter { it.startsWith(prefix) }.sorted()
            "ui.gps_action" -> gpsActionValues.filter { it.startsWith(prefix) }.sorted()
            else -> emptyList()
        }

        fun completeRegionArgs(argPosition: Int, parts: List<String>, prefix: String): List<String> = when {
            argPosition == 1 -> regionSubcommands.filter { it.startsWith(prefix) }.sorted()
            argPosition == 2 && parts.size >= 2 && parts[1].lowercase() == "list" -> {
                val valuePrefix = if (parts.size > 2) parts[2].lowercase() else ""
                regionListValues.filter { it.startsWith(valuePrefix) }.sorted()
            }

            else -> emptyList()
        }

        fun completeGpsArgs(argPosition: Int, parts: List<String>, prefix: String, commonCli: Boolean): List<String> =
            when {
                argPosition == 1 -> {
                    val subcommands = if (commonCli) commonCliGpsSubcommands else commonGpsSubcommands
                    subcommands.filter { it.startsWith(prefix) }.sorted()
                }

                argPosition == 2 && parts.size >= 2 -> {
                    val valuePrefix = if (parts.size > 2) parts[2].lowercase() else ""
                    when (parts[1].lowercase()) {
                        "advert" -> if (commonCli) {
                            gpsAdvertValues.filter { it.startsWith(valuePrefix) }.sorted()
                        } else {
                            emptyList()
                        }
                        "guard" -> gpsGuardValues.filter { it.startsWith(valuePrefix) }.sorted()
                        "once" -> gpsOnceValues.filter { it.startsWith(valuePrefix) }.sorted()
                        else -> emptyList()
                    }
                }

                else -> emptyList()
            }
    }

    private companion object {
        val builtInCommands = listOf(
            "help",
            "clear",
        )

        val sessionCommands = listOf(
            "session",
            "logout",
        )

        val localOnlyCommands = listOf(
            "login",
            "nodes",
            "channels",
        )

        val localRadioCommands = listOf(
            "advert", "advert.zerohop", "board", "clock", "floodadv", "get", "reboot", "set", "ver",
        )

        val localGetKeys = CliLocalKey.entries.map { it.rawValue }

        const val CUSTOM_VAR_DUMP_KEY = "custom"

        val localSetKeys = CliLocalKey.entries
            .filter { it != CliLocalKey.PUBLIC_KEY && it != CliLocalKey.BAT }
            .map { it.rawValue }

        val repeaterCommands = listOf(
            "ver", "board", "clock", "clkreboot",
            "neighbors", "get", "set", "sensor", "password",
            "log", "reboot", "advert", "advert.zerohop", "setperm", "tempradio", "neighbor.remove",
            "region", "gps", "powersaving", "discover.neighbors",
            "start",
        )

        val radioCommands = listOf("get", "set", "reboot", "poweroff", "shutdown", "board", "ver", "gps")

        val roomExcludedCommands = setOf("discover.neighbors", "neighbors", "neighbor.remove")

        val roomCommands = repeaterCommands.filter { it !in roomExcludedCommands } + "room.post"

        val remoteRadioKeys = setOf("name", "radio", "tx", "path.hash.mode", "multi.acks")

        val sensorCommands = listOf(
            "ver", "board", "clock", "clkreboot", "get", "set", "sensor", "password",
            "reboot", "poweroff", "shutdown", "power", "advert", "advert.zerohop", "gps",
        )

        val sensorArgumentCommands = setOf("get", "set", "sensor", "clock", "gps")

        val sensorGetKeys = listOf(
            "role", "name", "radio", "tx", "lat", "lon", "public.key",
            "ro.password", "guest.password", "advert.loc",
        )

        val sensorSetKeys = listOf("name", "radio", "tx", "lat", "lon", "ro.password", "guest.password", "advert.loc")

        val sessionSubcommands = listOf("list", "local")

        val sensorSubcommands = listOf("get", "list", "set")

        val logSubcommands = listOf("start", "stop", "erase")

        val clearSubcommands = listOf("stats")

        val clockSubcommands = listOf("sync")

        val regionSubcommands = listOf(
            "load", "get", "put", "remove", "allowf", "denyf", "home", "default", "save", "list", "def",
        )

        val commonGpsSubcommands = listOf(
            "on", "off", "period", "firstfix", "fix", "sync", "once", "fix_stats", "diag", "guard", "fence", "ref",
        )

        val commonCliGpsSubcommands = commonGpsSubcommands + listOf("setloc", "advert")

        val gpsAdvertValues = listOf("none", "share", "prefs")

        val gpsGuardValues = listOf("accept", "off", "on")

        val gpsOnceValues = listOf("-s")

        val gpsActionValues = listOf("once", "toggle")

        val startSubcommands = listOf("ota")

        val regionListValues = listOf("allowed", "denied")

        val onOffValues = listOf("on", "off")

        val zeroOneValues = listOf("0", "1")

        val bridgeSourceValues = listOf("tx", "rx")

        val getSetParams = listOf(
            "acl", "name", "radio", "tx", "repeat", "lat", "lon",
            "af", "dutycycle", "flood.max", "flood.max.advert", "flood.max.unscoped",
            "int.thresh", "agc.reset.interval",
            "multi.acks", "advert.interval", "flood.advert.interval",
            "guest.password", "allow.read.only", "ro.password", "advert.loc",
            "rxdelay", "txdelay", "direct.txdelay",
            "bridge.enabled", "bridge.delay", "bridge.source",
            "bridge.baud", "bridge.secret", "bridge.type",
            "adc.multiplier", "public.key", "prv.key", "role", "freq",
            "path.hash.mode", "loop.detect", "bootloader.ver",
            "owner.info", "radio.rxgain", "radio.fem.rxgain", "radio.fem.txgain", "cad", "extra.sf", "bridge.channel",
            "pwrmgt.support", "pwrmgt.source", "pwrmgt.bootreason", "pwrmgt.bootmv",
        )

        val serialOnlyGetParams = setOf("prv.key", "acl")
        val serialOnlySetParams = setOf("freq")
        val roomExcludedParams = setOf("repeat", "ro.password")

        val pathHashModeValues = listOf("0", "1", "2")

        val loopDetectValues = listOf("off", "minimal", "moderate", "strict")
    }
}
