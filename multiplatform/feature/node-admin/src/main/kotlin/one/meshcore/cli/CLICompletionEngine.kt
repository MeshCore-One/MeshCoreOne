package one.meshcore.cli

import one.meshcore.model.RemoteNodeRole
import uniffi.mc1_app.CliCompletionTarget
import uniffi.mc1_ffi.cliApplyCompletion
import uniffi.mc1_ffi.cliCompletions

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

    fun completions(
        input: String,
        isLocal: Boolean,
        includeSessionCommands: Boolean = true,
        remoteTarget: CliRemoteTarget? = null,
    ): List<String> = cliCompletions(
        input = input,
        target = completionTarget(isLocal = isLocal, remoteTarget = remoteTarget),
        includeSessionCommands = includeSessionCommands,
        radioCliEnabled = radioCLIEnabled,
        nodeNames = nodeNames,
        customVarKeys = customVarKeys,
    )

    fun applying(suggestion: String, input: String, isLocal: Boolean, remoteTarget: CliRemoteTarget? = null): String =
        cliApplyCompletion(
            suggestion = suggestion,
            input = input,
            target = completionTarget(isLocal = isLocal, remoteTarget = remoteTarget),
            radioCliEnabled = radioCLIEnabled,
        )

    private fun completionTarget(isLocal: Boolean, remoteTarget: CliRemoteTarget?): CliCompletionTarget = if (isLocal) {
        CliCompletionTarget.LOCAL
    } else {
        when (remoteTarget) {
            CliRemoteTarget.REPEATER, null -> CliCompletionTarget.REMOTE_REPEATER
            CliRemoteTarget.ROOM -> CliCompletionTarget.REMOTE_ROOM
            CliRemoteTarget.SENSOR -> CliCompletionTarget.REMOTE_SENSOR
            CliRemoteTarget.RADIO -> CliCompletionTarget.REMOTE_RADIO
        }
    }
}
