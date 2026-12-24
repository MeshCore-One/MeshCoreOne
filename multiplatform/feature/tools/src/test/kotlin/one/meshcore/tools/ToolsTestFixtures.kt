@file:Suppress("MatchingDeclarationName")

package one.meshcore.tools

import one.meshcore.meshcore.DeviceCapabilities
import one.meshcore.meshcore.SelfInfo

open class StubToolsCliLocalBridge(private val onUnimplemented: ((String) -> Nothing)? = { error("$it unused") }) :
    ToolsCliLocalBridge {
    private fun fail(name: String): Nothing = onUnimplemented?.invoke(name) ?: error("$name unused")

    override suspend fun selfInfo(): SelfInfo = fail("selfInfo")

    override suspend fun deviceCapabilities(): DeviceCapabilities = fail("deviceCapabilities")

    override suspend fun getTime(): Long = if (onUnimplemented != null) fail("getTime") else 0L

    override suspend fun syncClock(): Long = if (onUnimplemented != null) fail("syncClock") else 0L

    override suspend fun batteryMillivolts(): Int = if (onUnimplemented != null) fail("batteryMillivolts") else 0

    override suspend fun getCustomVars(): Map<String, String> =
        if (onUnimplemented != null) fail("getCustomVars") else emptyMap()

    override suspend fun setCustomVar(key: String, value: String): Boolean =
        if (onUnimplemented != null) fail("setCustomVar") else true

    override suspend fun sendAdvert(flood: Boolean) {
        onUnimplemented?.invoke("sendAdvert")
    }

    override suspend fun reboot() {
        onUnimplemented?.invoke("reboot")
    }

    override suspend fun setName(name: String): String = if (onUnimplemented != null) fail("setName") else name

    override suspend fun setLatitude(latitude: Double) {
        onUnimplemented?.invoke("setLatitude")
    }

    override suspend fun setLongitude(longitude: Double) {
        onUnimplemented?.invoke("setLongitude")
    }

    override suspend fun setTxPower(power: Int) {
        onUnimplemented?.invoke("setTxPower")
    }

    override suspend fun setRadio(frequencyMHz: Double, bandwidthKHz: Double, spreadingFactor: Int, codingRate: Int) {
        onUnimplemented?.invoke("setRadio")
    }

    override suspend fun setFrequency(frequencyMHz: Double) {
        onUnimplemented?.invoke("setFrequency")
    }

    override suspend fun setMultiAcks(value: Int) {
        onUnimplemented?.invoke("setMultiAcks")
    }

    override suspend fun setPathHashMode(mode: Int) {
        onUnimplemented?.invoke("setPathHashMode")
    }
}

fun toolsCliTestMessages() = ToolsCliMessages(
    welcomeLine1 = "MeshCore One CLI",
    welcomeConnected = { "Connected to $it" },
    welcomeHint = "Type help",
    promptSuffix = ">",
    unknownCommand = "Unknown command:",
    notConnected = "Not Connected",
    disconnected = "disconnected",
    nodesHeader = { "Nodes ($it):" },
    channelsHeader = { "Channels ($it):" },
    noNodes = "No nodes found",
    noChannels = "No channels found",
    channelEmpty = "empty",
    kindRepeater = "Repeater",
    kindRoom = "Room",
    routeFlood = "Flood",
    routeDirect = "Direct",
    routeHops = { "$it hops" },
    helpCommonLines = listOf("Available commands:", "  login", "  help"),
    helpLocalLines = listOf("  nodes", "Local radio commands:"),
    helpRepeaterLines = listOf("Repeater commands:", "  ver, clock, reboot"),
    sessionListHeader = "Active sessions:",
    sessionLocal = "local",
    sessionSwitched = "Switched to",
    remoteLoginHint = "Use Nodes CLI for remote",
    loginUsage = "Usage: login [-f] <node>",
    nodeNotFound = "Node not found:",
    passwordRequired = "Password required",
    passwordPrompt = "Password:",
    loggingIn = { "Logging in... (${it}s)" },
    loginSuccess = "Logged in to",
    loginFailed = "Login failed:",
    loginFailedAuth = "Authentication failed",
    logoutSuccess = "Logged out",
    notLoggedIn = "Not logged in",
    sessionNotFound = "Session not found:",
    timeout = "Timeout",
    commandTimeout = "Request timed out",
    rebootSent = "Reboot command sent",
    powerOffSent = "Power off command sent",
    cancelled = "Command cancelled",
    usageGet = "Usage: get <key>",
    usageSet = "Usage: set <key> <value>",
    usageSetRadio = "Usage: set radio <freq>,<bw>,<sf>,<cr>",
    invalidValue = "Invalid value",
    invalidCustomVarToken = "Keys can't contain ':' or ','; values can't contain ','",
    confirmPrompt = { "confirm $it? (yes/no):" },
    deviceErrorText = { null },
)
