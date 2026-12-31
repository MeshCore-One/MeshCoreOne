package one.meshcore.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Binds
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.lastConnectedDeviceName
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.core.resources.R
import one.meshcore.di.CliTerminalReset
import one.meshcore.map.LatLng
import one.meshcore.map.bestAvailableLocation
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.TraceHopEntry
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.pathedit.toPathEditDiscoveredNode
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.tools.NodeDiscoveryWorkspace
import one.meshcore.tools.SessionToolWorkspace
import one.meshcore.tools.ToolsCliTerminalHost
import one.meshcore.tools.TracePathWorkspace
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceFailureMessages
import one.meshcore.trace.TraceHashWidth
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TracePathRequest
import one.meshcore.trace.TracePathWaiter
import one.meshcore.trace.TraceResult
import one.meshcore.trace.buildTraceResultHops
import uniffi.mc1_app.TraceExecutionMode
import uniffi.mc1_app.TraceExecutionOutput

private const val TRACE_AUTH_CODE = 0L
private const val SNR_QUARTER_DB_SCALE = 4.0

@ContributesTo(AppScope::class)
interface ToolsRuntimeBindings {
    @Provides
    fun provideCliTerminalReset(host: ToolsCliTerminalHost): CliTerminalReset = CliTerminalReset(host::reset)

    @Provides
    @SingleIn(AppScope::class)
    fun provideNodeDiscoveryWorkspace(
        @AppCoroutineScope scope: CoroutineScope,
        activeSession: ActiveSessionProvider,
        discoveredNodeStore: DiscoveredNodeStore,
        meshNodeDirectoryStore: RustMeshNodeDirectoryStore,
        clock: AppClock,
    ): NodeDiscoveryWorkspace = NodeDiscoveryWorkspace(
        scope = scope,
        dependencies = NodeDiscoveryWorkspace.Dependencies(
            sendDiscover = { filter, prefixOnly ->
                val services = activeSession.services
                    ?: error("No radio session for discovery")
                val radioId = activeSession.radioId
                if (radioId == null || services.activeRadioId != radioId) {
                    throw CancellationException("Radio session changed before discovery")
                }
                services.sendNodeDiscoverRequest(filter = filter, prefixOnly = prefixOnly)
            },
            events = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.discoverEvents
            },
            contactService = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.contactService
            },
            discoveredNodeStore = { discoveredNodeStore },
            meshNodeDirectoryStore = { meshNodeDirectoryStore },
            radioId = { activeSession.radioId },
            isRadioConnected = {
                val radioId = activeSession.radioId
                radioId != null && activeSession.services?.activeRadioId == radioId
            },
            maxContacts = {
                val radioId = activeSession.radioId
                activeSession.services?.takeIf { radioId != null && it.activeRadioId == radioId }?.maxContacts
            },
        ),
        nowEpochMillis = clock::nowEpochMillis,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideTracePathWaiter(
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
    ): TracePathWaiter = TracePathWaiter(
        TracePathWaiter.Dependencies(
            events = {
                val expectedRadio = activePartition.currentRadioId()
                activeSession.services?.takeIf {
                    expectedRadio != null && it.activeRadioId == expectedRadio
                }?.traceEvents
            },
            radioId = { activePartition.currentRadioId() },
        ),
    )

    @Suppress("TooGenericExceptionCaught")
    @Provides
    @SingleIn(AppScope::class)
    fun provideTracePathRunner(
        appContext: Context,
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
        preferences: PreferencesStore,
    ): suspend (ByteArray, Int, Int) -> TraceResult = runner@{ pathBytes, hashSize, flags ->
        val expectedRadio = activePartition.currentRadioId()
        val failureMessages = TraceFailureMessages(
            noResponse = appContext.getString(R.string.contacts_trace_error_no_response),
            sendFailed = appContext.getString(R.string.contacts_trace_error_send_failed),
        )
        val deviceName = preferences.lastConnectedDeviceName()
            ?: appContext.getString(R.string.tools_intent_status_radio_fallback_name)
        currentCoroutineContext().ensureActive()
        if (expectedRadio == null ||
            activePartition.currentRadioId() != expectedRadio ||
            activeSession.radioId != expectedRadio
        ) {
            throw CancellationException()
        }
        if (pathBytes.isEmpty()) {
            return@runner TraceResult.failure(failureMessages.noResponse, pathBytes, hashSize)
        }
        try {
            val liveServices = activeSession.services?.takeIf { it.activeRadioId == expectedRadio }
                ?: return@runner TraceResult.failure(failureMessages.sendFailed, pathBytes, hashSize)
            if (activeSession.radioId != expectedRadio || activePartition.currentRadioId() != expectedRadio) {
                throw CancellationException()
            }
            val hashWidth = TraceHashWidth.fromWireFlags(flags)
                ?: return@runner TraceResult.failure(failureMessages.sendFailed, pathBytes, hashSize)
            when (
                val output = liveServices.executeTrace(
                    radioId = expectedRadio,
                    tag = null,
                    hashWidth = hashWidth,
                    path = pathBytes,
                    mode = TraceExecutionMode.PATH_TRACE,
                    authCode = TRACE_AUTH_CODE,
                )
            ) {
                is TraceExecutionOutput.TraceData -> {
                    val entries = output.trace.path.map { hop ->
                        when (hop) {
                            is uniffi.mc1_codecs.TraceHopEntry.Intermediate ->
                                TraceHopEntry.Intermediate(
                                    hop.hopHash,
                                    hop.snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE,
                                )
                            is uniffi.mc1_codecs.TraceHopEntry.LocalReceiverSnr ->
                                TraceHopEntry.LocalReceiverSnr(
                                    hop.snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE,
                                )
                        }
                    }
                    TraceResult(
                        hops = buildTraceResultHops(entries, deviceName) { null },
                        durationMs = output.roundTripMs.toInt(),
                        success = true,
                        errorMessage = null,
                        tracedPathBytes = pathBytes,
                        hashSize = hashWidth.byteCount,
                    )
                }
                is TraceExecutionOutput.SnrObserved ->
                    TraceResult.failure(failureMessages.noResponse, pathBytes, hashSize)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: MeshBridgeException) {
            val msg = if (error.code == BridgeErrorCode.TIMEOUT) {
                failureMessages.noResponse
            } else {
                failureMessages.sendFailed
            }
            TraceResult.failure(msg, pathBytes, hashSize)
        } catch (_: Exception) {
            TraceResult.failure(failureMessages.sendFailed, pathBytes, hashSize)
        }
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideTracePathWorkspace(
        @AppCoroutineScope scope: CoroutineScope,
        waiter: TracePathWaiter,
        runTracePath: suspend (ByteArray, Int, Int) -> TraceResult,
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        discoveredNodeStore: DiscoveredNodeStore,
        savedTracePathStore: SavedTracePathStore,
        recentHopsStore: RecentHopsStore,
        activeDeviceSettings: ActiveDeviceSettings,
        ports: HostTransportCapabilities,
    ): TracePathWorkspace = TracePathWorkspace(
        scope = scope,
        dependencies = TracePathWorkspace.Dependencies(
            runner = {
                val expectedRadio = activePartition.currentRadioId()
                runTracePath.takeIf {
                    expectedRadio != null &&
                        activeSession.radioId == expectedRadio &&
                        activeSession.services?.activeRadioId == expectedRadio
                }
            },
            builder = TracePathBuilder.Dependencies(
                contactService = {
                    val expectedRadio = activePartition.currentRadioId()
                    activeSession.services?.takeIf {
                        expectedRadio != null && it.activeRadioId == expectedRadio
                    }?.contactService
                },
                radioId = { activePartition.currentRadioId() },
                supportsHashSizeOverride = { activeDeviceSettings.radio?.supportsTraceHashSizeOverride == true },
                discoveredNodes = { radio ->
                    discoveredNodeStore.list(radio).map { it.toPathEditDiscoveredNode() }
                },
                contactStore = { contactStore },
            ),
            deviceHashMode = { activeDeviceSettings.otherParams?.pathHashMode },
            deviceLocation = {
                bestAvailableLocation(
                    ports.locationService?.currentLocation?.value,
                    activeDeviceSettings.location?.takeIf { it.hasLocation }?.let {
                        LatLng(it.latitude, it.longitude)
                    },
                )
            },
            savedPathStore = savedTracePathStore,
            recents = recentHopsStore,
        ),
        waiter = waiter,
    )

    @Binds
    @IntoSet
    fun bindNodeDiscoverySessionWorkspace(workspace: NodeDiscoveryWorkspace): SessionToolWorkspace

    @Binds
    @IntoSet
    fun bindTracePathSessionWorkspace(workspace: TracePathWorkspace): SessionToolWorkspace
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun runTracePathWithWaiter(waiter: TracePathWaiter, request: TracePathRequest): TraceResult = try {
    waiter.run(request)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    TraceResult.failure(request.failureMessages.sendFailed, request.pathBytes, request.hashSize)
}
