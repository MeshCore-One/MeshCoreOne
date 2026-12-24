package one.meshcore.remotenode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import uniffi.mc1_ffi.parseCliResponse
import uniffi.meshcore.CliResponse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface RegionOpResult {
    data object Applied : RegionOpResult

    data object AddValidationFailed : RegionOpResult

    data object EmptyName : RegionOpResult

    data object NotLoaded : RegionOpResult

    data object UnknownRegion : RegionOpResult

    data object AddFailed : RegionOpResult

    data object NotEmpty : RegionOpResult
    data object RemoveFailed : RegionOpResult
    data object SaveFailed : RegionOpResult
    data class TransportError(val error: RemoteNodeError) : RegionOpResult
}

class RepeaterSettingsController(
    val helper: NodeSettingsController,
    internal val sendCommand: suspend (command: String, timeout: Duration) -> String,
    internal val sendRawCommand: suspend (command: String, timeout: Duration) -> String,
) {
    internal val transport = RepeaterCliTransport(sendCommand)

    var repeaterEnabled: Boolean? = null
    var advertIntervalMinutes: Int? = null
    var floodAdvertIntervalHours: Int? = null
    val isHiddenFromDiscover: Boolean
        get() = advertIntervalMinutes == 0 && floodAdvertIntervalHours == 0
    var floodMaxHops: Int? = null
    internal var originalRepeaterEnabled: Boolean? = null
    internal var originalAdvertIntervalMinutes: Int? = null
    internal var originalFloodAdvertIntervalHours: Int? = null
    internal var originalFloodMaxHops: Int? = null
    var behaviorError: Boolean = false
        internal set
    var behaviorFailure: RemoteNodeError? = null
        internal set
    var behaviorValidation: NodeSettingsValidation.BehaviorValidation? = null
        internal set
    val behaviorLoaded: Boolean get() = repeaterEnabled != null || advertIntervalMinutes != null
    val behaviorSettingsModified: Boolean
        get() = (repeaterEnabled != null && repeaterEnabled != originalRepeaterEnabled) ||
            (advertIntervalMinutes != null && advertIntervalMinutes != originalAdvertIntervalMinutes) ||
            (floodAdvertIntervalHours != null && floodAdvertIntervalHours != originalFloodAdvertIntervalHours) ||
            (floodMaxHops != null && floodMaxHops != originalFloodMaxHops)

    var regions: List<RepeaterRegionEntry> = emptyList()
        internal set
    internal var originalRegions: List<RepeaterRegionEntry>? = null
    var regionsError: Boolean = false
        internal set
    var regionsFailure: RemoteNodeError? = null
        internal set
    var hasUnsavedRegionChanges: Boolean = false
        internal set
    val regionsLoaded: Boolean get() = originalRegions != null
    var defaultScopeName: String? = null
        internal set
    var defaultScopeLoaded: Boolean = false
        internal set
    var isLoadingDefaultScope: Boolean = false
        internal set
    val supportsRegionDefaultScope: Boolean
        get() = one.meshcore.settings.FirmwareVersion.supportsRegionDefaultScope(helper.firmwareVersion)

    suspend fun fetchBehaviorSettings() {
        behaviorError = false
        behaviorFailure = null
        try {
            loadBehaviorReadings()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
        }
    }

    private suspend fun loadBehaviorReadings() {
        val repeatFailure = runSettingsFetchResult {
            (contentReply("get repeat") as? CliResponse.RepeatMode)?.let {
                adoptSettingsReading(repeaterEnabled, originalRepeaterEnabled, it.v1) { reading ->
                    repeaterEnabled = reading
                    originalRepeaterEnabled = reading
                }
            }
        }.failureOrNull()
        val intervals = fetchBehaviorIntervalReadings(::contentReply)
        intervals.advertIntervalMinutes?.let {
            adoptSettingsReading(advertIntervalMinutes, originalAdvertIntervalMinutes, it) { reading ->
                advertIntervalMinutes = reading
                originalAdvertIntervalMinutes = reading
            }
        }
        intervals.floodAdvertIntervalHours?.let {
            adoptSettingsReading(floodAdvertIntervalHours, originalFloodAdvertIntervalHours, it) { reading ->
                floodAdvertIntervalHours = reading
                originalFloodAdvertIntervalHours = reading
            }
        }
        intervals.floodMaxHops?.let {
            adoptSettingsReading(floodMaxHops, originalFloodMaxHops, it) { reading ->
                floodMaxHops = reading
                originalFloodMaxHops = reading
            }
        }
        val failure = repeatFailure ?: intervals.failure
        behaviorFailure = failure
        behaviorError = failure != null
    }

    private suspend fun contentReply(command: String): CliResponse =
        helper.parsedReply(command, RepeaterCliTransport.DEFAULT_TIMEOUT)

    suspend fun applyBehaviorSettings(): SettingsApplyResult {
        val validation =
            NodeSettingsValidation.validateBehaviorFields(advertIntervalMinutes, floodAdvertIntervalHours, floodMaxHops)
        behaviorValidation = validation
        if (validation.hasErrors) return SettingsApplyResult.InvalidFields
        val sentRepeat = repeaterEnabled
        val sentAdvert = advertIntervalMinutes
        val sentFloodAdvert = floodAdvertIntervalHours
        val sentFloodMax = floodMaxHops
        return try {
            val repeatApplied = applyIfChanged(
                sentRepeat,
                originalRepeaterEnabled,
                ::repeatCommand,
                transport::commandSucceeded,
            ) {
                originalRepeaterEnabled = it
            }
            val intervalsApplied = applyBehaviorIntervalChanges(
                advert = sentAdvert to originalAdvertIntervalMinutes,
                floodAdvert = sentFloodAdvert to originalFloodAdvertIntervalHours,
                floodMax = sentFloodMax to originalFloodMaxHops,
                commandSucceeded = transport::commandSucceeded,
                onAdvertApplied = { originalAdvertIntervalMinutes = it },
                onFloodAdvertApplied = { originalFloodAdvertIntervalHours = it },
                onFloodMaxApplied = { originalFloodMaxHops = it },
            )
            if (repeatApplied && intervalsApplied) {
                SettingsApplyResult.Applied
            } else {
                SettingsApplyResult.PartialFailure
            }
        } catch (e: RemoteNodeError) {
            SettingsApplyResult.TransportError(e)
        }
    }

    suspend fun fetchRegions() {
        regionsError = false
        regionsFailure = null
        val failure = runSettingsFetchResult {
            val parsed = RegionNameValidator.parseRegionTree(
                sendRawCommand("region", RepeaterCliTransport.REGION_FETCH_TIMEOUT),
            )
            if (parsed.isEmpty()) {
                originalRegions = null
                regionsError = true
            } else {
                regions = parsed
                originalRegions = parsed
            }
        }.failureOrNull()
        if (failure != null) {
            regionsFailure = failure
            regionsError = true
        }
    }

    suspend fun fetchDefaultScope() {
        if (!supportsRegionDefaultScope || isLoadingDefaultScope) return
        isLoadingDefaultScope = true
        try {
            val reply = sendRawCommand("region default", RepeaterCliTransport.REGION_FETCH_TIMEOUT)
            parseDefaultScopeReply(reply)?.let { parsed ->
                defaultScopeName = when (parsed) {
                    ParsedDefaultScope.Cleared -> null
                    is ParsedDefaultScope.Named -> parsed.name
                }
                defaultScopeLoaded = true
            }
        } catch (_: RemoteNodeError) {
        } finally {
            isLoadingDefaultScope = false
        }
    }

    suspend fun toggleRegionFlood(name: String): RegionOpResult {
        if (!regionsLoaded) return RegionOpResult.NotLoaded
        val entry = regions.firstOrNull { it.name == name } ?: return RegionOpResult.UnknownRegion
        val currentlyAllowed = entry.floodAllowed
        val command = if (currentlyAllowed) "region denyf $name" else "region allowf $name"
        return try {
            if (transport.commandSucceeded(command)) {
                val liveIndex = regions.indexOfFirst { it.name == name }
                if (liveIndex >= 0) {
                    regions = regions.mapIndexed { index, row ->
                        if (index == liveIndex) row.copy(floodAllowed = !currentlyAllowed) else row
                    }
                    hasUnsavedRegionChanges = true
                }
                RegionOpResult.Applied
            } else {
                RegionOpResult.UnknownRegion
            }
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    suspend fun setDefaultScope(name: String?): RegionOpResult {
        if (!supportsRegionDefaultScope || !regionsLoaded) return RegionOpResult.NotLoaded
        if (name == WILDCARD_REGION_NAME || name == defaultScopeName) return RegionOpResult.Applied
        val argument = name ?: FIRMWARE_NULL_TOKEN
        return try {
            val response = sendRawCommand("region default $argument", RepeaterCliTransport.DEFAULT_TIMEOUT)
            if (response.contains(DEFAULT_SCOPE_SET_REPLY_MARKER)) {
                defaultScopeName = name
                defaultScopeLoaded = true
                hasUnsavedRegionChanges = false
                if (name != null) {
                    regions = regions.map { if (it.name == name) it.copy(floodAllowed = true) else it }
                }
                RegionOpResult.Applied
            } else {
                RegionOpResult.UnknownRegion
            }
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    suspend fun addRegion(
        name: String,
        parent: RepeaterRegionEntry.Parent = RepeaterRegionEntry.Parent.Unscoped,
    ): RegionOpResult {
        if (!regionsLoaded) return RegionOpResult.NotLoaded
        return submitAddedRegion(name.trim(), parent)
    }

    private suspend fun submitAddedRegion(trimmed: String, parent: RepeaterRegionEntry.Parent): RegionOpResult {
        val names = regions.map { it.name }
        val error = RegionNameValidator.validate(trimmed, names)
        val resolved = resolvedAddParent(parent)
        val missingParent = resolved is RepeaterRegionEntry.Parent.Named &&
            regions.none { it.name == resolved.name }
        if (error != null || missingParent) {
            return when {
                error is RegionNameValidator.ValidationError.Empty -> RegionOpResult.EmptyName
                else -> RegionOpResult.AddValidationFailed
            }
        }
        val parentName: String
        val command: String
        when (resolved) {
            RepeaterRegionEntry.Parent.Unscoped -> {
                parentName = WILDCARD_REGION_NAME
                command = "region put $trimmed"
            }
            is RepeaterRegionEntry.Parent.Named -> {
                parentName = resolved.name
                command = "region put $trimmed ${resolved.name}"
            }
        }
        return try {
            if (transport.commandSucceeded(command)) {
                regions = insertAddedRegion(regions, trimmed, parentName)
                hasUnsavedRegionChanges = true
                RegionOpResult.Applied
            } else {
                RegionOpResult.AddFailed
            }
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    suspend fun removeRegion(name: String): RegionOpResult {
        if (!regionsLoaded) return RegionOpResult.NotLoaded
        val wasDefault = defaultScopeName == name
        return try {
            val response = sendCommand("region remove $name", RepeaterCliTransport.DEFAULT_TIMEOUT)
            when {
                parseRemoteCliResponse(response) is CliResponse.Ok -> applyRemovedRegion(name, wasDefault)
                response.contains("not empty") -> RegionOpResult.NotEmpty
                else -> RegionOpResult.RemoveFailed
            }
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    private suspend fun applyRemovedRegion(name: String, wasDefault: Boolean): RegionOpResult {
        regions = regions.filterNot { it.name == name }
        hasUnsavedRegionChanges = true
        if (wasDefault && supportsRegionDefaultScope) {
            val clearReply = sendRawCommand(
                "region default $FIRMWARE_NULL_TOKEN",
                RepeaterCliTransport.DEFAULT_TIMEOUT,
            )
            if (!clearReply.contains(DEFAULT_SCOPE_SET_REPLY_MARKER)) {
                return RegionOpResult.UnknownRegion
            }
            defaultScopeName = null
            hasUnsavedRegionChanges = false
        }
        return RegionOpResult.Applied
    }

    suspend fun saveRegions(): RegionOpResult {
        if (!regionsLoaded && !hasUnsavedRegionChanges) return RegionOpResult.NotLoaded
        return try {
            if (transport.commandSucceeded("region save")) {
                hasUnsavedRegionChanges = false
                RegionOpResult.Applied
            } else {
                RegionOpResult.SaveFailed
            }
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    internal fun replaceRegions(entries: List<RepeaterRegionEntry>) {
        regions = entries
    }
}

internal class RepeaterCliTransport(private val sendCommand: suspend (command: String, timeout: Duration) -> String) {
    suspend fun commandSucceeded(command: String): Boolean {
        val response = checkedSettingsCommand { sendCommand(command, DEFAULT_TIMEOUT) }
        return parseCliResponse(response, null) is CliResponse.Ok
    }

    companion object {
        val DEFAULT_TIMEOUT: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI
        val REGION_FETCH_TIMEOUT: Duration = 10.seconds
    }
}

private fun repeatCommand(enabled: Boolean): String = if (enabled) "set repeat on" else "set repeat off"

private const val DEFAULT_SCOPE_REPLY_MARKER: String = "default scope is"
private const val DEFAULT_SCOPE_SET_REPLY_MARKER: String = "default scope is now"

private fun parseDefaultScopeReply(response: String): ParsedDefaultScope? {
    val last = response.split('\n').map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: return null
    var line = last
    if (line.startsWith(">")) line = line.drop(1).trim()
    return scopeFromReplyLine(line)
}

private fun scopeFromReplyLine(line: String): ParsedDefaultScope? {
    if (!line.contains(DEFAULT_SCOPE_REPLY_MARKER, ignoreCase = true)) return null
    val lastToken = line.split(' ').lastOrNull { it.isNotEmpty() } ?: return null
    return when (lastToken) {
        FIRMWARE_NULL_TOKEN, WILDCARD_REGION_NAME -> ParsedDefaultScope.Cleared
        else -> ParsedDefaultScope.Named(lastToken)
    }
}

private fun insertAddedRegion(
    regions: List<RepeaterRegionEntry>,
    addedName: String,
    parentName: String,
): List<RepeaterRegionEntry> {
    val liveParentIndex = regions.indexOfFirst { it.name == parentName }
    val depth = if (liveParentIndex >= 0) regions[liveParentIndex].depth + 1 else 1
    val newEntry = RepeaterRegionEntry(
        name = addedName,
        parentName = parentName,
        depth = depth,
        floodAllowed = true,
        isHome = false,
    )
    return if (liveParentIndex >= 0) {
        val parentDepth = regions[liveParentIndex].depth
        var insertIndex = liveParentIndex + 1
        while (insertIndex < regions.size && regions[insertIndex].depth > parentDepth) {
            insertIndex += 1
        }
        regions.toMutableList().also { it.add(insertIndex, newEntry) }
    } else {
        regions + newEntry
    }
}
