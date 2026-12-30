package one.meshcore.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import one.meshcore.backup.ContactDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.pathdetail.loadDiscoveredNodes
import one.meshcore.contact.ContactDetailLogic
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.navigation.ContactRef
import one.meshcore.remotenode.HistoryTimeRange
import one.meshcore.remotenode.NodeStatusSnapshotHistory
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.remotenode.ui.NodeHistoryKind
import one.meshcore.remotenode.ui.NodeTelemetryScreen
import one.meshcore.remotenode.ui.TelemetryOverviewScreen
import one.meshcore.runExceptionFallback
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
internal fun NodeTelemetrySheetHost(
    contact: ContactDto,
    onDismiss: () -> Unit,
    rootViewModel: AppRootViewModel? = null,
) {
    val telemetryViewModel = rootViewModel?.telemetryViewModelFor(contact) ?: return
    var showHistory by remember { mutableStateOf(false) }
    if (showHistory) {
        val nestedBackState = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(
            state = nestedBackState,
            isBackEnabled = true,
            onBackCompleted = { showHistory = false },
        )
    }
    Scaffold(
        topBar = {
            AppNestedTopBar(
                title = stringResource(
                    if (showHistory) {
                        R.string.remotenodes_remote_nodes_history_title
                    } else {
                        R.string.contacts_detail_telemetry
                    },
                ),
                onBack = if (showHistory) {
                    { showHistory = false }
                } else {
                    onDismiss
                },
            )
        },
    ) { innerPadding ->
        if (showHistory) {
            ContactTelemetryHistoryBody(
                contact = contact,
                rootViewModel = rootViewModel,
                modifier = Modifier.padding(innerPadding),
            )
        } else {
            NodeTelemetryScreen(
                viewModel = telemetryViewModel,
                onOpenHistory = { showHistory = true },
                isRadioReady = rootViewModel.connectionState.collectAsStateWithLifecycle().value.isReady,
                contactName = contact.displayName,
                mapColorSchemePreference = resolvedMapColorScheme(rootViewModel.mapDisplayPreferences),
                isOffline = rootViewModel.networkOfflineNow(),
                locationService = rootViewModel.locationService,
                userLocation = rootViewModel.bestAvailableUserLocation(),
                mapDisplayPreferences = rootViewModel.mapDisplayPreferences,
                preferences = rootViewModel.preferences,
                modifier = Modifier.padding(innerPadding),
            )
        }
    }
}

@Composable
internal fun ContactSavedHistoryPane(
    contact: ContactRef,
    onDismiss: () -> Unit,
    rootViewModel: AppRootViewModel? = null,
) {
    var resolved by remember(contact) { mutableStateOf<ContactDto?>(null) }
    LaunchedEffect(contact, rootViewModel) {
        resolved = rootViewModel?.fetchContactForActiveRadio(contact)
    }
    val loaded = resolved ?: return
    TelemetryHistorySheetHost(
        contact = loaded,
        onDismiss = onDismiss,
        rootViewModel = rootViewModel,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
internal fun TelemetryHistorySheetHost(
    contact: ContactDto,
    kindName: String = NodeHistoryKind.OVERVIEW.name,
    onDismiss: () -> Unit,
    rootViewModel: AppRootViewModel? = null,
) {
    val kind = remember(kindName) {
        NodeHistoryKind.entries.firstOrNull { it.name == kindName } ?: NodeHistoryKind.OVERVIEW
    }
    val titleRes = when (kind) {
        NodeHistoryKind.TELEMETRY -> R.string.remotenodes_remote_nodes_status_telemetry
        NodeHistoryKind.STATUS -> R.string.remotenodes_remote_nodes_history_title
        NodeHistoryKind.OVERVIEW -> R.string.contacts_detail_saved_history
    }
    Scaffold(
        topBar = {
            AppNestedTopBar(
                title = stringResource(titleRes),
                onBack = onDismiss,
            )
        },
    ) { innerPadding ->
        ContactTelemetryHistoryBody(
            contact = contact,
            rootViewModel = rootViewModel,
            kind = kind,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@OptIn(ExperimentalTime::class)
@Composable
private fun ContactTelemetryHistoryBody(
    contact: ContactDto,
    rootViewModel: AppRootViewModel?,
    kind: NodeHistoryKind = NodeHistoryKind.OVERVIEW,
    modifier: Modifier = Modifier,
) {
    val publicKeyHash = contact.publicKey.contentHashCode()
    val currentSnapshotService = rootViewModel?.activeSession?.services?.nodeSnapshotService
    val currentContactStore = rootViewModel?.effectiveContactStore()
    val currentDiscoveredNodeStore = rootViewModel?.discoveredNodeStore
    var historyRange by remember(contact.id, publicKeyHash) { mutableStateOf(HistoryTimeRange.DEFAULT) }
    var loadedHistoryRange by remember(contact.id, publicKeyHash) { mutableStateOf(HistoryTimeRange.DEFAULT) }
    var history by remember(contact.id, publicKeyHash, currentSnapshotService) {
        mutableStateOf(NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false))
    }
    val nowEpochSeconds = remember {
        kotlin.time.Clock.System.now().epochSeconds.toDouble()
    }
    var contacts by remember(contact.radioID, currentContactStore) { mutableStateOf<List<ContactDto>>(emptyList()) }
    var discovered by remember(contact.radioID, currentDiscoveredNodeStore) {
        mutableStateOf<List<DiscoveredNodeRecord>>(emptyList())
    }
    val mapChrome = rememberMapDisplayChrome(rootViewModel?.mapDisplayPreferences)
    LaunchedEffect(
        contact.id,
        publicKeyHash,
        loadedHistoryRange,
        currentSnapshotService,
        currentContactStore,
        currentDiscoveredNodeStore,
    ) {
        val since = loadedHistoryRange.startEpochSeconds(kotlin.time.Clock.System.now().epochSeconds.toDouble())
        history = runExceptionFallback({ NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false) }) {
            currentSnapshotService?.fetchSnapshotHistory(contact.publicKey, since = since)
                ?: NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false)
        }
        contacts = loadContacts(currentContactStore, contact.radioID)
        discovered = loadDiscoveredNodes(contact.radioID) { id ->
            currentDiscoveredNodeStore?.list(id).orEmpty()
        }
    }
    TelemetryOverviewScreen(
        snapshots = history.snapshots,
        nowEpochSeconds = nowEpochSeconds,
        modifier = modifier,
        ocvArray = BatteryOcv.activeArray(contact),
        neighborNameResolver = { prefix ->
            NeighborPrefixResolver.resolve(prefix, contacts, discovered).displayName
        },
        mapColorSchemePreference = resolvedMapColorScheme(rootViewModel?.mapDisplayPreferences),
        isOffline = rootViewModel?.networkOfflineNow() == true,
        locationService = rootViewModel?.locationService,
        userLocation = rootViewModel?.bestAvailableUserLocation(),
        mapChrome = mapChrome,
        mapStyle = mapChrome.style,
        showNeighbors = ContactDetailLogic.showTelemetryHistoryNeighbors(contact.contactType),
        kind = kind,
        hasAnyHistory = history.hasAnyHistory,
        selectedRange = historyRange,
        onRangeChange = { next ->
            historyRange = next
            if (next.ordinal > loadedHistoryRange.ordinal) {
                loadedHistoryRange = next
            }
        },
    )
}
