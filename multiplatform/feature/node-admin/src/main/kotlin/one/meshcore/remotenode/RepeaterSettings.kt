package one.meshcore.remotenode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import uniffi.mc1_ffi.parseCliResponse
import uniffi.meshcore.CliResponse
import kotlin.time.Duration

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

class RepeaterRegionActions(
    val fetchRegions: suspend () -> List<RepeaterRegionEntry>,
    val fetchDefaultScope: suspend () -> RegionDefaultScope,
    val setRegionFlood: suspend (name: String, allowFlood: Boolean) -> RegionMutationResult,
    val setDefaultScope: suspend (name: String?) -> RegionDefaultScope,
    val putRegion: suspend (name: String, parentName: String?) -> RegionMutationResult,
    val removeRegion: suspend (name: String, clearDefaultScope: Boolean) -> RegionRemoveResult,
    val saveRegions: suspend () -> RegionMutationResult,
)

class RepeaterSettingsController(
    val helper: NodeSettingsController,
    internal val sendCommand: suspend (command: String, timeout: Duration) -> String,
    private val regionActions: RepeaterRegionActions,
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
            val parsed = regionActions.fetchRegions()
            if (parsed.isEmpty()) {
                originalRegions = null
                regionsError = true
            } else {
                regions = parsed
                originalRegions = parsed
            }
        }.failureOrNull()
        if (failure != null) {
            originalRegions = null
            regionsFailure = failure
            regionsError = true
        }
    }

    suspend fun fetchDefaultScope() {
        if (!supportsRegionDefaultScope || isLoadingDefaultScope) return
        isLoadingDefaultScope = true
        try {
            val parsed = regionActions.fetchDefaultScope()
            defaultScopeName = when (parsed) {
                RegionDefaultScope.Cleared -> null
                is RegionDefaultScope.Named -> parsed.name
            }
            defaultScopeLoaded = true
        } catch (_: RemoteNodeError) {
        } finally {
            isLoadingDefaultScope = false
        }
    }

    suspend fun toggleRegionFlood(name: String): RegionOpResult {
        if (!regionsLoaded) return RegionOpResult.NotLoaded
        val entry = regions.firstOrNull { it.name == name } ?: return RegionOpResult.UnknownRegion
        val currentlyAllowed = entry.floodAllowed
        return try {
            val result = regionActions.setRegionFlood(name, !currentlyAllowed)
            val liveIndex = regions.indexOfFirst { it.name == name }
            if (liveIndex >= 0) {
                regions = regions.mapIndexed { index, row ->
                    if (index == liveIndex) row.copy(floodAllowed = !currentlyAllowed) else row
                }
                hasUnsavedRegionChanges = !result.savedToFlash
            }
            RegionOpResult.Applied
        } catch (_: RemoteNodeError.RadioCliRejected) {
            RegionOpResult.UnknownRegion
        } catch (_: RemoteNodeError.InvalidResponse) {
            RegionOpResult.UnknownRegion
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    suspend fun setDefaultScope(name: String?): RegionOpResult {
        if (!supportsRegionDefaultScope || !regionsLoaded) return RegionOpResult.NotLoaded
        if (name == WILDCARD_REGION_NAME || name == defaultScopeName) return RegionOpResult.Applied
        return try {
            val updated = regionActions.setDefaultScope(name)
            val resolvedName = when (updated) {
                RegionDefaultScope.Cleared -> null
                is RegionDefaultScope.Named -> updated.name
            }
            defaultScopeName = resolvedName
            defaultScopeLoaded = true
            hasUnsavedRegionChanges = false
            if (resolvedName != null) {
                regions = regions.map { if (it.name == resolvedName) it.copy(floodAllowed = true) else it }
            }
            RegionOpResult.Applied
        } catch (_: RemoteNodeError.RadioCliRejected) {
            RegionOpResult.UnknownRegion
        } catch (_: RemoteNodeError.InvalidResponse) {
            RegionOpResult.UnknownRegion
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
        val parentName = when (resolved) {
            RepeaterRegionEntry.Parent.Unscoped -> WILDCARD_REGION_NAME
            is RepeaterRegionEntry.Parent.Named -> resolved.name
        }
        val apiParentName = (resolved as? RepeaterRegionEntry.Parent.Named)?.name
        return try {
            val result = regionActions.putRegion(trimmed, apiParentName)
            regions = insertAddedRegion(regions, trimmed, parentName)
            hasUnsavedRegionChanges = !result.savedToFlash
            RegionOpResult.Applied
        } catch (_: RemoteNodeError.RadioCliRejected) {
            RegionOpResult.AddFailed
        } catch (_: RemoteNodeError.InvalidResponse) {
            RegionOpResult.AddFailed
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    suspend fun removeRegion(name: String): RegionOpResult {
        if (!regionsLoaded) return RegionOpResult.NotLoaded
        val wasDefault = defaultScopeName == name
        return try {
            when (val result = regionActions.removeRegion(name, false)) {
                is RegionRemoveResult.Removed -> applyRemovedRegion(name, wasDefault, result.savedToFlash)
                RegionRemoveResult.NotEmpty -> RegionOpResult.NotEmpty
                RegionRemoveResult.UnknownRegion -> RegionOpResult.UnknownRegion
                RegionRemoveResult.Failed -> RegionOpResult.RemoveFailed
            }
        } catch (e: RemoteNodeError) {
            RegionOpResult.TransportError(e)
        }
    }

    private suspend fun applyRemovedRegion(name: String, wasDefault: Boolean, savedToFlash: Boolean): RegionOpResult {
        regions = regions.filterNot { it.name == name }
        hasUnsavedRegionChanges = !savedToFlash
        if (wasDefault && supportsRegionDefaultScope) {
            try {
                val cleared = regionActions.setDefaultScope(null)
                if (cleared is RegionDefaultScope.Cleared) {
                    defaultScopeName = null
                    hasUnsavedRegionChanges = false
                } else {
                    return RegionOpResult.UnknownRegion
                }
            } catch (_: RemoteNodeError.RadioCliRejected) {
                return RegionOpResult.UnknownRegion
            } catch (_: RemoteNodeError.InvalidResponse) {
                return RegionOpResult.UnknownRegion
            }
        }
        return RegionOpResult.Applied
    }

    suspend fun saveRegions(): RegionOpResult {
        if (!regionsLoaded && !hasUnsavedRegionChanges) return RegionOpResult.NotLoaded
        return try {
            val result = regionActions.saveRegions()
            hasUnsavedRegionChanges = !result.savedToFlash
            RegionOpResult.Applied
        } catch (_: RemoteNodeError.RadioCliRejected) {
            RegionOpResult.SaveFailed
        } catch (_: RemoteNodeError.InvalidResponse) {
            RegionOpResult.SaveFailed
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
    }
}

private fun repeatCommand(enabled: Boolean): String = if (enabled) "set repeat on" else "set repeat off"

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
