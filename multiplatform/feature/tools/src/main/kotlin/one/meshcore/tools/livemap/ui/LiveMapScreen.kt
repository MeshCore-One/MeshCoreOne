package one.meshcore.tools.livemap.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.VerticalFloatingToolbar
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.chatClockLabel
import one.meshcore.chat.ui.formatSnrDb
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactService
import one.meshcore.contact.addOrUpdateContact
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.contact.toContactFrame
import one.meshcore.contact.ui.message
import one.meshcore.core.resources.R
import one.meshcore.map.mapAddDiscoveredWriteService
import one.meshcore.map.runDiscoveredNodeAdd
import one.meshcore.map.ui.LocalMapLineClickHandler
import one.meshcore.map.ui.LocalMapPitchEnabled
import one.meshcore.map.ui.LocalMapProjectionSink
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.map.ui.MapOptionsMenu
import one.meshcore.map.ui.MapOutlierExclusionPill
import one.meshcore.map.ui.MapOutlierNotice
import one.meshcore.map.ui.MapProjectionHandle
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.model.Uuid
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.livemap.LIVE_MAP_FILTER_ORDER
import one.meshcore.tools.livemap.LiveMapConfidence
import one.meshcore.tools.livemap.LiveMapMode
import one.meshcore.tools.livemap.LiveMapNodeIndex
import one.meshcore.tools.livemap.LiveMapPacket
import one.meshcore.tools.livemap.LiveMapPacketText
import one.meshcore.tools.livemap.LiveMapReplaySpeed
import one.meshcore.tools.livemap.LiveMapRoute
import one.meshcore.tools.livemap.liveMapTypeColorHex
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem

private val WIDE_LAYOUT_THRESHOLD = 840.dp
private val WIDE_PANEL_WIDTH = 360.dp
private val SHEET_PEEK_HEIGHT = 228.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveMapScreen(
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    screenViewModel: LiveMapScreenViewModel = metroViewModel(),
) {
    val context = LocalContext.current
    val isDark = LocalUseDarkTheme.current
    val isOffline by screenViewModel.isOffline.collectAsStateWithLifecycle()
    val fallbackError = stringResource(R.string.contacts_common_error_occurred)
    val currentFallbackError by rememberUpdatedState(fallbackError)
    val errorText: (Throwable) -> String = { error -> error.message ?: currentFallbackError }
    val mapChrome = rememberMapDisplayChrome(screenViewModel.mapDisplayPreferences, screenViewModel.preferences)
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)

    val currentRadio = screenViewModel.radioId()
    val service = screenViewModel.contactService()
    val viewModel = screenViewModel
    val appContext = context.applicationContext
    val soundEngine = remember(appContext) { LiveMapSoundEngine(appContext) }
    var soundEnabled by remember { mutableStateOf(false) }
    var projectionHandle by remember { mutableStateOf<MapProjectionHandle?>(null) }
    var projectionRevision by remember { mutableLongStateOf(0L) }
    var contactsVersion by remember { mutableLongStateOf(0L) }

    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel, soundEngine) {
        viewModel.crossingHandler = { crossings, inFlight, location ->
            soundEngine.play(
                crossings = crossings,
                packetsInFlight = inFlight,
                radioLocation = location,
                mapHeadingDegrees = projectionHandle?.bearingDegrees ?: 0.0,
                nowMs = System.currentTimeMillis(),
            )
        }
        viewModel.activate()
    }
    LaunchedEffect(currentRadio, service, contactsVersion) {
        viewModel.syncSubscription()
        viewModel.rebuildIndex(currentRadio, contactsVersion.toInt())
    }
    LaunchedEffect(service, screenViewModel.contactListInvalidations) {
        collectContactUiReloads(service, screenViewModel.contactListInvalidations) {
            contactsVersion += 1L
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        soundEngine.setActive(true)
        viewModel.activate()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        soundEngine.setActive(false)
        viewModel.deactivate()
    }
    DisposableEffect(viewModel) {
        onDispose {
            viewModel.deactivate()
            viewModel.crossingHandler = null
        }
    }
    DisposableEffect(soundEngine) {
        onDispose {
            soundEngine.release()
        }
    }

    val selectedRepeater = state.selectedRepeater
    if (selectedRepeater != null) {
        LiveMapRepeaterSheet(
            pin = selectedRepeater,
            radioId = currentRadio,
            contactService = service,
            isRadioConnected = screenViewModel.isRadioConnected(),
            maxContacts = screenViewModel::maxContacts,
            errorText = errorText,
            onAdded = {
                contactsVersion += 1L
                viewModel.selectRepeater(null)
            },
            onDismiss = { viewModel.selectRepeater(null) },
        )
    }

    val panelBody: @Composable (Boolean, Dp) -> Unit = { expanded, bottomInset ->
        LiveMapPanelContent(
            state = state,
            isExpanded = expanded,
            isDark = isDark,
            localPublicKey = screenViewModel.selfPublicKey(),
            nowMs = System::currentTimeMillis,
            routeFor = { viewModel.route(it) },
            selectedRoutes = { viewModel.selectedRoutes() },
            onTogglePause = viewModel::togglePause,
            onToggleReplayPlayback = viewModel::toggleReplayPlayback,
            onSelectSpeed = viewModel::setReplaySpeed,
            onBeginScrubFromLive = viewModel::beginScrubFromLive,
            onSuspendForScrub = viewModel::suspendPlaybackForScrub,
            onResumeAfterScrub = viewModel::resumePlaybackAfterScrub,
            onScrubTo = viewModel::scrub,
            onReturnToLive = viewModel::returnFromReplay,
            onSelectPacket = { viewModel.selectPacket(it.packetHash) },
            onCloseDetail = { viewModel.selectPacket(null) },
            bottomInset = bottomInset,
        )
    }

    val mapBody: @Composable (Modifier) -> Unit = { mapModifier ->
        val points = remember(state.nodeIndex, state.selectedRepeaterId, state.radioLocation, state.indexVersion) {
            viewModel.mapPoints()
        }
        val lines = remember(
            state.trailDisplayMs,
            state.selectedPacketHash,
            state.hiddenPayloadTypes,
            state.indexVersion,
            isDark,
        ) {
            viewModel.trailLines { payloadType -> liveMapColorHex(payloadType, isDark) }
        }

        Box(modifier = mapModifier.fillMaxSize()) {
            CompositionLocalProvider(
                LocalMapProjectionSink provides { handle, rev ->
                    projectionHandle = handle
                    projectionRevision = rev
                },
                LocalMapLineClickHandler provides { lineId -> viewModel.selectLineId(lineId) },
                LocalMapPitchEnabled provides false,
            ) {
                MapLibreHost(
                    points = points,
                    lines = lines,
                    style = mapChrome.style,
                    initialCamera = state.cameraRegion,
                    cameraTarget = state.cameraRegion,
                    cameraTargetVersion = state.cameraRegionVersion,
                    colorSchemePreference = mapChrome.colorScheme,
                    isOffline = isOffline,
                    showLabels = false,
                    showsGrid = mapChrome.showGrid,
                    clusteringEnabled = false,
                    northLocked = mapChrome.northLocked,
                    showsUserLocation = false,
                    showsScale = false,
                    onCameraIdle = { viewModel.acceptUserCameraRegion() },
                    onPointClick = { id ->
                        if (id != "live-map-radio") viewModel.selectRepeater(id)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            LiveMapAnimationOverlay(
                scheduler = viewModel.scheduler,
                projection = projectionHandle,
                projectionRevision = projectionRevision,
                isDark = isDark,
                isRunning = viewModel.scheduler.animations.isNotEmpty() ||
                    state.mode.replayClock?.isPlaying == true,
                nowMs = System::currentTimeMillis,
            )
            LiveMapFloatingControls(
                hiddenPayloadTypes = state.hiddenPayloadTypes,
                hasPackets = state.activeArrivals.isNotEmpty(),
                soundEnabled = soundEnabled,
                outlierNotice = state.outlierNotice,
                mapChrome = mapChrome,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
                onBack = onBack,
                onToggleSound = {
                    val next = !soundEnabled
                    soundEnabled = next
                    soundEngine.setEnabled(next)
                },
                onTogglePayloadType = viewModel::togglePayloadType,
                onFitTraffic = viewModel::frameTraffic,
                onShowAllOutliers = viewModel::showAllFromOutlierNotice,
                onDismissOutliers = viewModel::dismissOutlierNotice,
            )
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= WIDE_LAYOUT_THRESHOLD
        LaunchedEffect(isWide) {
            viewModel.reapplyCameraIfUntouched()
        }
        if (isWide) {
            Row(modifier = Modifier.fillMaxSize()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .width(WIDE_PANEL_WIDTH)
                        .fillMaxHeight(),
                ) {
                    Column(
                        modifier = Modifier
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .fillMaxSize(),
                    ) {
                        panelBody(true, 0.dp)
                    }
                }
                VerticalDivider()
                mapBody(Modifier.weight(1f))
            }
        } else {
            val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val scope = rememberCoroutineScope()
            val sheetState = rememberBottomSheetState(
                initialValue = SheetValue.PartiallyExpanded,
                enabledValues = setOf(SheetValue.PartiallyExpanded, SheetValue.Expanded),
            )
            val scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheetState)
            val expanded = sheetState.currentValue == SheetValue.Expanded ||
                state.selectedPacketHash != null
            val backState = rememberNavigationEventState(NavigationEventInfo.None)
            NavigationBackHandler(
                state = backState,
                isBackEnabled = state.selectedPacketHash != null || sheetState.currentValue == SheetValue.Expanded,
                onBackCompleted = {
                    if (state.selectedPacketHash != null) {
                        viewModel.selectPacket(null)
                    } else {
                        scope.launch { sheetState.partialExpand() }
                    }
                },
            )
            LaunchedEffect(state.selectedPacketHash) {
                if (state.selectedPacketHash != null) {
                    sheetState.expand()
                }
            }
            BottomSheetScaffold(
                scaffoldState = scaffoldState,
                sheetPeekHeight = SHEET_PEEK_HEIGHT + navBarBottom,
                sheetShape = BottomSheetDefaults.ExpandedShape,
                sheetContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                sheetContent = {
                    val sheetBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                    panelBody(expanded, sheetBottomInset)
                },
            ) { innerPadding ->
                mapBody(Modifier.padding(innerPadding))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LiveMapFloatingControls(
    hiddenPayloadTypes: Set<Int>,
    hasPackets: Boolean,
    soundEnabled: Boolean,
    outlierNotice: MapOutlierNotice?,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome,
    styleDisabled: (one.meshcore.map.MapStyleSelection) -> Boolean,
    styleDisabledReason: (one.meshcore.map.MapStyleSelection) -> String?,
    onBack: (() -> Unit)?,
    onToggleSound: () -> Unit,
    onTogglePayloadType: (Int) -> Unit,
    onFitTraffic: () -> Unit,
    onShowAllOutliers: () -> Unit,
    onDismissOutliers: () -> Unit,
) {
    var filterMenuOpen by remember { mutableStateOf(false) }
    val soundLabel = stringResource(R.string.tools_live_map_accessibility_sound)
    val soundStateRes = if (soundEnabled) {
        R.string.tools_live_map_accessibility_sound_on
    } else {
        R.string.tools_live_map_accessibility_sound_off
    }
    val soundState = stringResource(soundStateRes)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .displayCutoutPadding()
            .padding(12.dp),
    ) {
        if (onBack != null) {
            FilledTonalIconButton(
                onClick = onBack,
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Back),
                    contentDescription = stringResource(R.string.tools_live_map_back),
                )
            }
        }

        MapOutlierExclusionPill(
            notice = outlierNotice,
            onShowAll = { onShowAllOutliers() },
            onDismiss = onDismissOutliers,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        Column(
            modifier = Modifier.align(Alignment.TopEnd),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            SmallFloatingActionButton(
                onClick = { if (hasPackets) onFitTraffic() },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = if (hasPackets) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                },
                modifier = Modifier.semantics {
                    if (!hasPackets) disabled()
                },
            ) {
                Icon(
                    painter = painterResource(AppIcons.MyLocation),
                    contentDescription = stringResource(R.string.tools_live_map_accessibility_show_all_nodes),
                )
            }

            VerticalFloatingToolbar(
                expanded = true,
                colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                    toolbarContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                IconButton(
                    onClick = onToggleSound,
                    modifier = Modifier.semantics { stateDescription = soundState },
                ) {
                    Icon(
                        painter = painterResource(
                            if (soundEnabled) AppIcons.Notifications else AppIcons.NotificationsOff,
                        ),
                        contentDescription = soundLabel,
                    )
                }

                Box {
                    IconButton(onClick = { filterMenuOpen = true }) {
                        Icon(
                            painter = painterResource(AppIcons.FilterList),
                            contentDescription = stringResource(R.string.tools_live_map_accessibility_filter),
                        )
                    }
                    DropdownMenu(expanded = filterMenuOpen, onDismissRequest = { filterMenuOpen = false }) {
                        LIVE_MAP_FILTER_ORDER.forEach { type ->
                            McMenuItem(
                                text = stringResource(liveMapTypeTitleRes(type)),
                                leadingIcon = liveMapTypeIcon(type),
                                selected = type !in hiddenPayloadTypes,
                                onClick = { onTogglePayloadType(type) },
                            )
                        }
                    }
                }

                MapOptionsMenu(
                    chrome = mapChrome,
                    styleDisabled = styleDisabled,
                    styleDisabledReason = styleDisabledReason,
                    asToolbarAction = true,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiveMapRepeaterSheet(
    pin: LiveMapNodeIndex.RepeaterPin,
    radioId: Uuid?,
    contactService: ContactService?,
    isRadioConnected: Boolean,
    maxContacts: () -> Int?,
    errorText: (Throwable) -> String,
    onAdded: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var isAdding by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf<AddContactError?>(null) }

    one.meshcore.ui.McModalBottomSheet(onDismiss = onDismiss) { sheetDismiss ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = pin.name,
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = stringResource(R.string.tools_live_map_confidence_repeater),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = pin.publicKeyHex.take(REPEATER_KEY_PREVIEW_CHARS),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val discovered = pin.discoveredNode
            if (discovered != null && !pin.isContact) {
                val writeService = mapAddDiscoveredWriteService(contactService, isRadioConnected)
                Button(
                    onClick = {
                        if (isAdding || writeService == null || radioId == null) return@Button
                        isAdding = true
                        addError = null
                        scope.launch {
                            try {
                                runDiscoveredNodeAdd(
                                    maxContacts = maxContacts,
                                    errorText = errorText,
                                    onError = { addError = it },
                                ) {
                                    writeService.addOrUpdateContact(
                                        radioId,
                                        discovered.toContactFrame(nowEpochSeconds = System.currentTimeMillis() / 1000L),
                                    )
                                    onAdded()
                                }
                            } finally {
                                isAdding = false
                            }
                        }
                    },
                    enabled = !isAdding && writeService != null && radioId != null,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isAdding) {
                        ButtonProgressIndicator()
                    } else {
                        Text(stringResource(R.string.contacts_list_add_contact))
                    }
                }
            }
            addError?.let { error ->
                Text(
                    text = error.message(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private const val REPEATER_KEY_PREVIEW_CHARS = 12

private val LIVE_DOT_SIZE = 8.dp
private val FEED_TILE_SIZE = 36.dp
private val FEED_TILE_RADIUS = 9.dp
private const val STATUS_REFRESH_INTERVAL_MS = 10_000L
private const val REPLAY_TICK_INTERVAL_MS = 250L
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L

@Composable
internal fun LiveMapPanelContent(
    state: LiveMapUiState,
    isExpanded: Boolean,
    isDark: Boolean,
    localPublicKey: ByteArray?,
    nowMs: () -> Long,
    routeFor: (RxLogEntry) -> LiveMapRoute,
    selectedRoutes: () -> List<LiveMapRoute>,
    onTogglePause: () -> Unit,
    onToggleReplayPlayback: () -> Unit,
    onSelectSpeed: (LiveMapReplaySpeed) -> Unit,
    onBeginScrubFromLive: () -> Unit,
    onSuspendForScrub: () -> Unit,
    onResumeAfterScrub: () -> Unit,
    onScrubTo: (Long) -> Unit,
    onReturnToLive: () -> Unit,
    onSelectPacket: (LiveMapPacket) -> Unit,
    onCloseDetail: () -> Unit,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
) {
    val selectedHash = state.selectedPacketHash
    if (selectedHash != null && state.selectedArrivals.isNotEmpty()) {
        val representative = state.selectedArrivals.first()
        LiveMapPacketDetailView(
            packetHash = selectedHash,
            representative = representative,
            arrivals = state.selectedArrivals,
            routes = selectedRoutes(),
            uniqueNodeNames = state.nodeIndex.uniqueNodeNames,
            localPublicKey = localPublicKey,
            isDark = isDark,
            onClose = onCloseDetail,
            modifier = modifier,
            bottomInset = bottomInset,
        )
        return
    }

    var replayWallNowMs by remember { mutableLongStateOf(nowMs()) }
    var statusNowMs by remember { mutableLongStateOf(nowMs()) }
    val replayClock = state.mode.replayClock
    LaunchedEffect(state.mode, replayClock?.isPlaying) {
        while (true) {
            replayWallNowMs = nowMs()
            delay(REPLAY_TICK_INTERVAL_MS)
        }
    }
    LaunchedEffect(state.arrivals.size, state.hiddenPayloadTypes) {
        while (true) {
            statusNowMs = nowMs()
            delay(STATUS_REFRESH_INTERVAL_MS)
        }
    }

    val playheadMs = replayClock?.timeMs(replayWallNowMs)
    val summaryPacket = if (state.mode.isReplay && playheadMs != null) {
        state.timeline.packetAtPlayhead(playheadMs)
    } else {
        state.latestPacket
    }

    val allFeedPackets = if (isExpanded) {
        if (state.mode.isReplay) state.timeline.packets else state.timeline.packets.drop(1)
    } else {
        emptyList()
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(bottom = 24.dp + bottomInset),
    ) {
        item(key = "summary-header") {
            LiveMapSummaryHeader(
                state = state,
                statusNowMs = statusNowMs,
                playheadMs = playheadMs,
                onTogglePause = onTogglePause,
                onToggleReplayPlayback = onToggleReplayPlayback,
                onSelectSpeed = onSelectSpeed,
                onReturnToLive = onReturnToLive,
            )
        }
        item(key = "timeline") {
            LiveMapTimelineBar(
                timeline = state.timeline,
                playheadEpochMs = playheadMs,
                isReplay = state.mode.isReplay,
                isReplayPlaying = replayClock?.isPlaying == true,
                onBeginScrubFromLive = onBeginScrubFromLive,
                onSuspendForScrub = onSuspendForScrub,
                onResumeAfterScrub = onResumeAfterScrub,
                onScrubTo = onScrubTo,
                onReturnToLive = onReturnToLive,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        item(key = "summary-row") {
            LiveMapFeedRow(
                packet = summaryPacket,
                route = summaryPacket?.let { routeFor(it.representative) },
                uniqueNodeNames = state.nodeIndex.uniqueNodeNames,
                localPublicKey = localPublicKey,
                isDark = isDark,
                nowMs = statusNowMs,
                selected = summaryPacket != null && summaryPacket.packetHash == state.selectedPacketHash,
                onClick = { summaryPacket?.let(onSelectPacket) },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        if (isExpanded && allFeedPackets.isNotEmpty()) {
            item(key = "divider") {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            }
            items(items = allFeedPackets, key = { it.packetHash }, contentType = { "feed_packet" }) { packet ->
                LiveMapFeedRow(
                    packet = packet,
                    route = routeFor(packet.representative),
                    uniqueNodeNames = state.nodeIndex.uniqueNodeNames,
                    localPublicKey = localPublicKey,
                    isDark = isDark,
                    nowMs = statusNowMs,
                    selected = packet.packetHash == state.selectedPacketHash,
                    onClick = { onSelectPacket(packet) },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun LiveMapSummaryHeader(
    state: LiveMapUiState,
    statusNowMs: Long,
    playheadMs: Long?,
    onTogglePause: () -> Unit,
    onToggleReplayPlayback: () -> Unit,
    onSelectSpeed: (LiveMapReplaySpeed) -> Unit,
    onReturnToLive: () -> Unit,
) {
    val replay = state.mode as? LiveMapMode.Replay
    if (replay != null) {
        val formatter = LocalTimestampFormatter.current
        val timestampText = playheadMs?.let { chatClockLabel(it / MILLIS_PER_SECOND, formatter) }.orEmpty()
        var speedMenuOpen by remember { mutableStateOf(false) }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.tools_live_map_replay_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (timestampText.isNotEmpty()) {
                    Text(
                        text = timestampText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box {
                TextButton(onClick = { speedMenuOpen = true }) {
                    Text(stringResource(R.string.tools_live_map_replay_speed, state.replaySpeed.labelValue))
                }
                DropdownMenu(expanded = speedMenuOpen, onDismissRequest = { speedMenuOpen = false }) {
                    LiveMapReplaySpeed.entries.forEach { speed ->
                        McMenuItem(
                            text = stringResource(R.string.tools_live_map_replay_speed, speed.labelValue),
                            selected = speed == state.replaySpeed,
                            onClick = {
                                speedMenuOpen = false
                                onSelectSpeed(speed)
                            },
                        )
                    }
                }
            }
            IconButton(onClick = onToggleReplayPlayback) {
                Icon(
                    painter = painterResource(if (replay.clock.isPlaying) AppIcons.Pause else AppIcons.PlayArrow),
                    contentDescription = stringResource(
                        if (replay.clock.isPlaying) R.string.tools_live_map_pause else R.string.tools_live_map_play,
                    ),
                )
            }
            FilledTonalButton(onClick = onReturnToLive) {
                Text(stringResource(R.string.tools_live_map_live))
            }
        }
        return
    }

    val isPaused = state.mode is LiveMapMode.Paused
    val dotColor = when {
        !state.isConnected -> MaterialTheme.colorScheme.onSurfaceVariant
        isPaused -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val statusText = when {
        !state.isConnected -> stringResource(R.string.tools_live_map_status_not_connected)
        isPaused -> stringResource(R.string.tools_live_map_status_paused, state.pendingCount)
        else -> stringResource(
            R.string.tools_live_map_status_listening,
            state.packetCountWithin(LiveMapScreenViewModel.STATUS_WINDOW_MS, statusNowMs),
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(LIVE_DOT_SIZE)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (state.isConnected) {
            IconButton(onClick = onTogglePause) {
                Icon(
                    painter = painterResource(if (isPaused) AppIcons.PlayArrow else AppIcons.Pause),
                    contentDescription = stringResource(
                        if (isPaused) R.string.tools_live_map_resume else R.string.tools_live_map_pause,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun LiveMapFeedRow(
    packet: LiveMapPacket?,
    route: LiveMapRoute?,
    uniqueNodeNames: Map<String, String>,
    localPublicKey: ByteArray?,
    isDark: Boolean,
    nowMs: Long,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (packet == null) {
        Spacer(
            modifier = modifier
                .fillMaxWidth()
                .height(64.dp)
                .alpha(0f),
        )
        return
    }
    val entry = packet.representative
    val youLabel = stringResource(R.string.chats_path_receiver_you)
    val resolvedRoute = route ?: LiveMapRoute.EMPTY
    val subtitle = LiveMapPacketText.subtitle(
        entry = entry,
        route = resolvedRoute,
        uniqueNodeNames = uniqueNodeNames,
        localPublicKey = localPublicKey,
        youLabel = youLabel,
    )
    val detail = buildPacketDetailLine(entry, resolvedRoute, uniqueNodeNames, localPublicKey, youLabel)
    val relativeTime = formatCompactAge(entry.receivedAtEpochMs, nowMs)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.large,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LiveMapTypeTile(
                payloadType = entry.payloadType,
                size = FEED_TILE_SIZE,
                cornerRadius = FEED_TILE_RADIUS,
                isDark = isDark,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(liveMapTypeTitleRes(entry.payloadType)),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (packet.repeatCount > 1) {
                        Text(
                            text = stringResource(R.string.tools_live_map_feed_repeats, packet.repeatCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = relativeTime,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun buildPacketDetailLine(
    entry: RxLogEntry,
    route: LiveMapRoute,
    uniqueNodeNames: Map<String, String>,
    localPublicKey: ByteArray?,
    youLabel: String,
): String {
    val hops = LiveMapPacketText.hopCount(entry)
    val parts = mutableListOf(pluralStringResource(R.plurals.android_tools_rx_log_hops, hops, hops))
    when (val phrase = LiveMapPacketText.hopPhrase(entry, route, uniqueNodeNames, localPublicKey, youLabel)) {
        is LiveMapPacketText.HopPhrase.Via -> parts += stringResource(R.string.tools_live_map_feed_via, phrase.hopName)
        is LiveMapPacketText.HopPhrase.Next ->
            parts +=
                stringResource(R.string.tools_live_map_feed_next, phrase.hopName)
        null -> Unit
    }
    entry.snr?.let { snr ->
        parts += "${formatSnrDb(snr)} ${stringResource(R.string.remotenodes_remote_nodes_status_snr_badge_unit)}"
    }
    return parts.joinToString(" · ")
}

@Composable
private fun formatCompactAge(timestampMs: Long, nowMs: Long): String {
    val elapsedSec = ((nowMs - timestampMs) / MILLIS_PER_SECOND).coerceAtLeast(0L)
    return when {
        elapsedSec < SECONDS_PER_MINUTE -> stringResource(R.string.android_relative_age_seconds, elapsedSec.toInt())
        elapsedSec < SECONDS_PER_HOUR -> stringResource(
            R.string.android_relative_age_minutes,
            (elapsedSec / SECONDS_PER_MINUTE).toInt(),
        )
        else -> stringResource(R.string.android_relative_age_hours, (elapsedSec / SECONDS_PER_HOUR).toInt())
    }
}

private const val WCAG_GLYPH_CONTRAST_THRESHOLD = 0.179f
private const val TILE_GLYPH_RATIO = 0.45f
private const val HEX_RADIX = 16

internal fun liveMapColorHex(payloadType: Int, isDark: Boolean): String {
    val pair = liveMapTypeColorHex(payloadType)
    return if (isDark) pair.dark else pair.light
}

internal fun liveMapComposeColor(payloadType: Int, isDark: Boolean): Color {
    val hex = liveMapColorHex(payloadType, isDark).removePrefix("#")
    val rgb = hex.toLong(HEX_RADIX)
    val r = ((rgb shr 16) and 0xFF).toInt()
    val g = ((rgb shr 8) and 0xFF).toInt()
    val b = (rgb and 0xFF).toInt()
    return Color(red = r, green = g, blue = b)
}

internal fun liveMapContrastForeground(background: Color): Color =
    if (background.luminance() > WCAG_GLYPH_CONTRAST_THRESHOLD) Color.Black else Color.White

@DrawableRes
internal fun liveMapTypeIcon(payloadType: Int): Int = when (payloadType) {
    RxLogPayloadType.ADVERT -> AppIcons.Sensors
    RxLogPayloadType.GROUP_TEXT -> AppIcons.Forum
    RxLogPayloadType.TEXT_MESSAGE -> AppIcons.Chat
    RxLogPayloadType.TRACE -> AppIcons.Timeline
    RxLogPayloadType.ACK -> AppIcons.CheckCircle
    RxLogPayloadType.REQUEST -> AppIcons.KeyboardArrowUp
    RxLogPayloadType.RESPONSE -> AppIcons.KeyboardArrowDown
    RxLogPayloadType.GROUP_DATA -> AppIcons.Layers
    RxLogPayloadType.ANON_REQUEST -> AppIcons.Person
    RxLogPayloadType.PATH -> AppIcons.Route
    RxLogPayloadType.MULTIPART -> AppIcons.GridOn
    RxLogPayloadType.CONTROL -> AppIcons.Public
    RxLogPayloadType.RAW_CUSTOM -> AppIcons.Code
    else -> AppIcons.Info
}

@StringRes
internal fun liveMapTypeTitleRes(payloadType: Int): Int = when (payloadType) {
    RxLogPayloadType.ADVERT -> R.string.tools_live_map_packet_type_advert
    RxLogPayloadType.GROUP_TEXT -> R.string.tools_live_map_packet_type_group_text
    RxLogPayloadType.TEXT_MESSAGE -> R.string.tools_live_map_packet_type_direct_message
    RxLogPayloadType.TRACE -> R.string.tools_live_map_packet_type_trace
    RxLogPayloadType.ACK -> R.string.tools_live_map_packet_type_ack
    RxLogPayloadType.REQUEST -> R.string.tools_live_map_packet_type_request
    RxLogPayloadType.RESPONSE -> R.string.tools_live_map_packet_type_response
    RxLogPayloadType.GROUP_DATA -> R.string.tools_live_map_packet_type_group_data
    RxLogPayloadType.ANON_REQUEST -> R.string.tools_live_map_packet_type_anon_request
    RxLogPayloadType.PATH -> R.string.tools_live_map_packet_type_path
    RxLogPayloadType.MULTIPART -> R.string.tools_live_map_packet_type_multipart
    RxLogPayloadType.CONTROL -> R.string.tools_live_map_packet_type_control
    RxLogPayloadType.RAW_CUSTOM -> R.string.tools_live_map_packet_type_raw_custom
    else -> R.string.tools_live_map_packet_type_unknown
}

@Composable
internal fun liveMapConfidenceLabel(confidence: LiveMapConfidence, candidateCount: Int, isAhead: Boolean): String =
    when {
        isAhead -> androidx.compose.ui.res.stringResource(R.string.tools_live_map_confidence_not_reached)
        confidence == LiveMapConfidence.EXACT ->
            androidx.compose.ui.res.stringResource(R.string.tools_live_map_confidence_repeater)
        confidence == LiveMapConfidence.FALLBACK ->
            androidx.compose.ui.res.stringResource(R.string.tools_live_map_confidence_fallback, candidateCount)
        confidence == LiveMapConfidence.IMPLAUSIBLE ->
            androidx.compose.ui.res.stringResource(R.string.tools_live_map_confidence_implausible)
        else -> androidx.compose.ui.res.stringResource(R.string.tools_live_map_confidence_unresolved)
    }

@Composable
internal fun LiveMapTypeTile(
    payloadType: Int,
    size: Dp,
    cornerRadius: Dp,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    val background = liveMapComposeColor(payloadType, isDark)
    val foreground = liveMapContrastForeground(background)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius))
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(liveMapTypeIcon(payloadType)),
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(size * TILE_GLYPH_RATIO),
        )
    }
}
