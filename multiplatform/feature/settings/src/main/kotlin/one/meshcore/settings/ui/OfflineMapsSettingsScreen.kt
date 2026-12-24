package one.meshcore.settings.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.di.AppClock
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.di.OfflineMapsPort
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapCameraStore
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.OFFLINE_SELECTION_PADDING_DP
import one.meshcore.map.OfflineDownloadSummary
import one.meshcore.map.OfflineMapDownloadEstimate
import one.meshcore.map.OfflineMapDownloadOptions
import one.meshcore.map.OfflineMapLayer
import one.meshcore.map.OfflineMapPack
import one.meshcore.map.OfflineMapPackRegistry
import one.meshcore.map.OfflineMapStorageGate
import one.meshcore.map.OfflineMapTileDownloader
import one.meshcore.map.OfflineRegionDownload
import one.meshcore.map.beginOfflineMapPackDeletion
import one.meshcore.map.confirmOfflineRegionDownload
import one.meshcore.map.displayNameOrUnknown
import one.meshcore.map.displayedOfflineDownloadSpeed
import one.meshcore.map.mapsAppearancePreference
import one.meshcore.map.offlineDownloadSummary
import one.meshcore.map.offlineMapDownloadErrorResource
import one.meshcore.map.offlineMapStorageUsedBytes
import one.meshcore.map.offlinePackAfterForegroundResume
import one.meshcore.map.offlinePackShowsPaused
import one.meshcore.map.resumeOfflinePackIfAllowed
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.LocalOfflineMapSelectionReporter
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.map.validatedBounds
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.LocalPreferenceHubContentPadding
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubEdgePadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubFormScroll

@Composable
fun OfflineMapsSettingsScreen(
    registry: OfflineMapPackRegistry = OfflineMapPackRegistry(),
    onStartDownload: (OfflineMapPack, CoordinateBounds) -> Unit = { _, _ -> },
    onDeletePack: (String) -> Unit = {},
    onPausePack: (String) -> Unit = {},
    onResumePack: (String) -> Unit = {},
    onRegistryChanged: () -> Unit = {},
    nowEpochSeconds: () -> Long = { 0L },
    loadMapCameraRegion: suspend () -> MapCameraRegion? = { null },
    availableBytes: () -> Long? = { null },
    databaseSizeBytes: () -> Long = { 0L },
    isNetworkAvailable: () -> Boolean = { true },
    downloadError: String? = null,
    onDownloadErrorShown: () -> Unit = {},
    mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    modifier: Modifier = Modifier,
) {
    val mapsAppearance =
        mapsAppearancePreference(mapDisplayPreferences?.mapColorScheme?.collectAsStateWithLifecycle()?.value)
    val packs by registry.sortedPacks.collectAsStateWithLifecycle()
    val overlayNavigator = LocalShellOverlayNavigator.current
    var showPicker by remember { mutableStateOf(false) }
    var providerLimitError by remember { mutableStateOf<String?>(null) }
    val initialCamera by produceState(
        initialValue = OfflineMapDownloadEstimate.DEFAULT_PICKER_CAMERA,
        loadMapCameraRegion,
    ) {
        value = loadMapCameraRegion() ?: OfflineMapDownloadEstimate.DEFAULT_PICKER_CAMERA
    }
    val storageDatabaseBytes by produceState(initialValue = 0L, packs, databaseSizeBytes) {
        value = withContext(Dispatchers.IO) { databaseSizeBytes() }
    }
    val pickerAvailableBytes by produceState<Long?>(initialValue = null, showPicker, availableBytes) {
        if (showPicker) {
            value = withContext(Dispatchers.IO) { availableBytes() }
        }
    }

    val visibleError = downloadError ?: providerLimitError
    if (visibleError != null) {
        val resource = offlineMapDownloadErrorResource(visibleError)
        val message = if (resource != null) stringResource(resource) else visibleError
        ThreadErrorDialog(
            message = message,
            onDismiss = {
                if (downloadError != null) onDownloadErrorShown() else providerLimitError = null
            },
        )
    }

    Column(
        modifier
            .fillMaxSize()
            .padding(LocalPreferenceHubContentPadding.current)
            .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubEdgePadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (packs.isEmpty()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Map),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
                )
                Text(
                    text = stringResource(R.string.settings_offline_maps_empty_title),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.settings_offline_maps_empty_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            Column(
                preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PreferenceHubSegmentedGroup {
                    packs.forEach { pack ->
                        row {
                            OfflinePackRow(
                                pack = pack,
                                onDelete = {
                                    beginOfflineMapPackDeletion(registry, pack.id)
                                    onRegistryChanged()
                                    onDeletePack(pack.id)
                                },
                                onPause = {
                                    onPausePack(pack.id)
                                    val current = registry.get(pack.id) ?: pack
                                    if (!current.paused) {
                                        registry.upsert(current.copy(paused = true))
                                    }
                                    onRegistryChanged()
                                },
                                onResume = {
                                    val current = registry.get(pack.id) ?: pack
                                    resumeOfflinePackIfAllowed(
                                        pack = current,
                                        onError = { providerLimitError = it },
                                        onResume = {
                                            onResumePack(current.id)
                                            registry.upsert(offlinePackAfterForegroundResume(current))
                                            onRegistryChanged()
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
                StorageSection(totalBytes = offlineMapStorageUsedBytes(storageDatabaseBytes))
            }
        }
        Button(
            onClick = {
                if (overlayNavigator != null) {
                    overlayNavigator.push(
                        ShellOverlayRoute.OfflineRegionPicker(
                            centerLat = initialCamera.center.latitude,
                            centerLon = initialCamera.center.longitude,
                            spanLatDeg = initialCamera.spanLatDeg,
                            spanLonDeg = initialCamera.spanLonDeg,
                        ),
                    )
                } else {
                    showPicker = true
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubHorizontalPadding),
        ) {
            Text(stringResource(R.string.settings_offline_maps_download_region))
        }
    }

    if (showPicker && overlayNavigator == null) {
        OfflineRegionPickerSheet(
            initialCamera = initialCamera,
            nowEpochSeconds = nowEpochSeconds,
            availableBytes = pickerAvailableBytes,
            isNetworkAvailable = isNetworkAvailable(),
            colorSchemePreference = mapsAppearance,
            onDismiss = { showPicker = false },
            onConfirm = { name, layers, bounds, createdAtEpochSeconds, options ->
                val started = confirmOfflineRegionDownload(
                    download = OfflineRegionDownload(
                        name = name,
                        layers = layers,
                        bounds = bounds,
                        createdAtEpochSeconds = createdAtEpochSeconds,
                        availableBytes = pickerAvailableBytes,
                    ),
                    registry = registry,
                    onError = { providerLimitError = it },
                    onStartDownload = onStartDownload,
                    options = options,
                )
                if (started) onRegistryChanged()
                showPicker = false
            },
        )
    }
}

@Composable
private fun StorageSection(totalBytes: Long) {
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_offline_maps_storage),
    ) {
        row {
            ListItem(
                trailingContent = {
                    Text(
                        text = OfflineMapDownloadEstimate.formatApproximateSize(totalBytes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_offline_maps_storage_used))
            }
        }
    }
    PreferenceHubFooter(
        text = stringResource(R.string.settings_offline_maps_storage_footer),
    )
}

@Composable
private fun OfflinePackRow(pack: OfflineMapPack, onDelete: () -> Unit, onPause: () -> Unit, onResume: () -> Unit) {
    val showPaused = offlinePackShowsPaused(pack)
    val statusLabel = when {
        pack.completed -> stringResource(R.string.settings_offline_maps_complete)
        showPaused -> stringResource(R.string.settings_offline_maps_paused)
        else -> stringResource(R.string.settings_offline_maps_downloading)
    }
    val progressFraction = pack.progress.coerceIn(0.0, 1.0).toFloat()
    val sizeLabel = OfflineMapDownloadEstimate.formatApproximateSize(pack.sizeBytes)
    val speedBytes = displayedOfflineDownloadSpeed(
        completed = pack.completed,
        paused = showPaused,
        speedBytesPerSec = pack.downloadSpeedBytesPerSec,
    )
    val speedLabel = speedBytes?.let { "${OfflineMapDownloadEstimate.formatApproximateSize(it)}/s" }
    val displayName = pack.displayNameOrUnknown(
        stringResource(R.string.settings_offline_maps_unknown_region),
    )
    val layerLabel = when (pack.layer) {
        OfflineMapLayer.BASE -> stringResource(R.string.settings_offline_maps_layer_base)
        OfflineMapLayer.TOPO -> stringResource(R.string.settings_offline_maps_layer_topo)
    }
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            supportingContent = {
                Text(
                    text = if (speedLabel != null) {
                        "$statusLabel, $sizeLabel, $speedLabel"
                    } else {
                        "$statusLabel, $sizeLabel"
                    },
                )
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!pack.completed && pack.layer != OfflineMapLayer.TOPO) {
                        AppIconButton(
                            icon = if (showPaused) AppIcons.PlayArrow else AppIcons.Pause,
                            contentDescription = stringResource(
                                if (showPaused) {
                                    R.string.settings_offline_maps_resume
                                } else {
                                    R.string.settings_offline_maps_pause
                                },
                            ),
                            onClick = { if (showPaused) onResume() else onPause() },
                        )
                    }
                    AppIconButton(
                        icon = AppIcons.Delete,
                        contentDescription = stringResource(R.string.android_settings_offline_maps_delete),
                        onClick = onDelete,
                    )
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = displayName, maxLines = 1)
                Text(
                    text = ", $layerLabel",
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!pack.completed) {
            LinearProgressIndicator(
                progress = { progressFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            )
        }
    }
}

private const val KEY_SHOW_PICKER = "offlineMapsShowPicker"

@Suppress("TooManyFunctions", "LongParameterList")
class OfflineMapsScreenViewModel internal constructor(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val registry: OfflineMapPackRegistry = OfflineMapPackRegistry(),
    val mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    val downloadError: StateFlow<String?> = MutableStateFlow(null),
    val isOffline: StateFlow<Boolean> = MutableStateFlow(false),
    private val startDownloadFn: (OfflineMapPack, CoordinateBounds) -> Unit = { _, _ -> },
    private val deletePackFn: (String) -> Unit = {},
    private val pausePackFn: (String) -> Unit = {},
    private val resumePackFn: (String) -> Unit = {},
    private val onRegistryChangedFn: () -> Unit = {},
    private val nowEpochSecondsFn: () -> Long = { 0L },
    private val loadMapCameraRegionFn: suspend () -> MapCameraRegion? = { null },
    private val availableBytesFn: () -> Long? = { null },
    private val databaseSizeBytesFn: () -> Long = { 0L },
    private val onDownloadErrorShownFn: () -> Unit = {},
) : ViewModel() {
    @Suppress("LongParameterList")
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        registry: OfflineMapPackRegistry,
        offlineMapsPort: OfflineMapsPort,
        mapDisplayPreferences: MapDisplayPreferencesStore,
        preferences: PreferencesStore,
        platformPorts: HostTransportCapabilities,
        clock: AppClock,
    ) : this(
        savedStateHandle = savedStateHandle,
        registry = registry,
        mapDisplayPreferences = mapDisplayPreferences,
        downloadError = offlineMapsPort.offlineMapDownloadError,
        isOffline = platformPorts.isOfflineFlow,
        startDownloadFn = offlineMapsPort::startOfflineMapDownload,
        deletePackFn = offlineMapsPort::deleteOfflineMapPack,
        pausePackFn = offlineMapsPort::pauseOfflineMapPack,
        resumePackFn = offlineMapsPort::resumeOfflineMapPack,
        onRegistryChangedFn = offlineMapsPort::persistOfflineMapPacks,
        nowEpochSecondsFn = { clock.nowEpochSeconds().toLong() },
        loadMapCameraRegionFn = {
            preferences.getString(PersistenceKeys.MAP_CAMERA_REGION)
                ?.let(MapCameraStore::decode)
                ?.takeIf { it.validatedBounds() != null }
        },
        availableBytesFn = offlineMapsPort::offlineMapAvailableBytes,
        databaseSizeBytesFn = offlineMapsPort::offlineMapDatabaseSizeBytes,
        onDownloadErrorShownFn = offlineMapsPort::clearOfflineMapDownloadError,
    )

    val showPicker: Boolean get() = savedStateHandle.get<Boolean>(KEY_SHOW_PICKER) ?: false

    fun setShowPicker(show: Boolean) {
        savedStateHandle[KEY_SHOW_PICKER] = show
    }

    fun startDownload(pack: OfflineMapPack, bounds: CoordinateBounds) = startDownloadFn(pack, bounds)

    fun deletePack(packId: String) = deletePackFn(packId)

    fun pausePack(packId: String) = pausePackFn(packId)

    fun resumePack(packId: String) = resumePackFn(packId)

    fun onRegistryChanged() = onRegistryChangedFn()

    fun nowEpochSeconds(): Long = nowEpochSecondsFn()

    suspend fun loadMapCameraRegion(): MapCameraRegion? = loadMapCameraRegionFn()

    fun availableBytes(): Long? = availableBytesFn()

    fun databaseSizeBytes(): Long = databaseSizeBytesFn()

    fun isNetworkAvailable(): Boolean = !isOffline.value

    fun onDownloadErrorShown() = onDownloadErrorShownFn()

    @AssistedFactory
    @ViewModelAssistedFactoryKey(OfflineMapsScreenViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): OfflineMapsScreenViewModel =
            create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): OfflineMapsScreenViewModel
    }
}

private const val SELECTION_OUTLINE_CORNER_DP = 8
private const val SELECTION_OUTLINE_STROKE_DP = 2
private const val ESTIMATE_LINE_LIMIT = 1

@Composable
fun OfflineRegionPickerSheet(
    initialCamera: MapCameraRegion,
    onConfirm: (
        name: String,
        layers: Set<OfflineMapLayer>,
        bounds: CoordinateBounds,
        createdAtEpochSeconds: Long,
        options: OfflineMapDownloadOptions,
    ) -> Unit,
    onDismiss: () -> Unit,
    nowEpochSeconds: () -> Long,
    availableBytes: Long? = null,
    isNetworkAvailable: Boolean = !LocalMapOffline.current,
    colorSchemePreference: AppColorSchemePreference = LocalMapColorSchemePreference.current,
    modifier: Modifier = Modifier,
) {
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.settings_offline_maps_pick_region),
        modifier = modifier,
    ) { padding ->
        OfflineRegionPickerBody(
            padding = padding,
            initialCamera = initialCamera,
            availableBytes = availableBytes,
            isNetworkAvailable = isNetworkAvailable,
            colorSchemePreference = colorSchemePreference,
            onDownload = { name, layers, bounds, options ->
                onConfirm(name, layers, bounds, nowEpochSeconds(), options)
            },
        )
    }
}

private fun resolveOfflineRegionBounds(
    liveSelection: CoordinateBounds?,
    selection: CoordinateBounds?,
): CoordinateBounds? {
    if (liveSelection != null) return liveSelection
    val bounds = selection ?: return null
    return OfflineMapDownloadEstimate.expandBoundsForDownload(bounds) ?: bounds
}

@Composable
fun OfflineRegionPickerOverlayHost(
    centerLat: Double,
    centerLon: Double,
    spanLatDeg: Double,
    spanLonDeg: Double,
    onDismiss: () -> Unit,
) {
    val offlineMapsVm: OfflineMapsScreenViewModel = assistedMetroViewModel()
    val offline by offlineMapsVm.isOffline.collectAsStateWithLifecycle()
    val mapsAppearance = mapsAppearancePreference(
        offlineMapsVm.mapDisplayPreferences?.mapColorScheme?.collectAsStateWithLifecycle()?.value,
    )
    val availableBytes by produceState<Long?>(initialValue = null, offlineMapsVm) {
        value = withContext(Dispatchers.IO) { offlineMapsVm.availableBytes() }
    }
    var providerLimitError by remember { mutableStateOf<String?>(null) }
    val initialCamera = remember(centerLat, centerLon, spanLatDeg, spanLonDeg) {
        MapCameraRegion(
            center = LatLng(centerLat, centerLon),
            spanLatDeg = spanLatDeg,
            spanLonDeg = spanLonDeg,
        )
    }
    providerLimitError?.let { error ->
        val resource = offlineMapDownloadErrorResource(error)
        ThreadErrorDialog(
            message = if (resource != null) stringResource(resource) else error,
            onDismiss = { providerLimitError = null },
        )
    }

    ShellCoverScaffold(
        onDismiss = onDismiss,
        title = stringResource(R.string.settings_offline_maps_pick_region),
    ) { padding ->
        OfflineRegionPickerBody(
            padding = padding,
            initialCamera = initialCamera,
            availableBytes = availableBytes,
            isNetworkAvailable = !offline,
            colorSchemePreference = mapsAppearance,
            onDownload = { name, layers, bounds, options ->
                val started = confirmOfflineRegionDownload(
                    download = OfflineRegionDownload(
                        name = name.trim(),
                        layers = layers,
                        bounds = bounds,
                        createdAtEpochSeconds = offlineMapsVm.nowEpochSeconds(),
                        availableBytes = availableBytes,
                    ),
                    registry = offlineMapsVm.registry,
                    onError = { providerLimitError = it },
                    onStartDownload = offlineMapsVm::startDownload,
                    options = options,
                )
                if (started) {
                    offlineMapsVm.onRegistryChanged()
                    onDismiss()
                }
            },
        )
    }
}

@Composable
private fun OfflineRegionPickerBody(
    padding: PaddingValues,
    initialCamera: MapCameraRegion,
    availableBytes: Long?,
    isNetworkAvailable: Boolean,
    colorSchemePreference: AppColorSchemePreference,
    onDownload: (
        name: String,
        layers: Set<OfflineMapLayer>,
        bounds: CoordinateBounds,
        options: OfflineMapDownloadOptions,
    ) -> Unit,
) {
    var regionName by rememberSaveable { mutableStateOf("") }
    var camera by remember(initialCamera) { mutableStateOf(initialCamera) }
    var liveSelection by remember { mutableStateOf<CoordinateBounds?>(null) }
    val fallback = remember(camera) {
        OfflineMapDownloadEstimate.selectionBounds(
            OfflineMapDownloadEstimate.expandForDownload(camera),
        )
    }
    val selection = liveSelection ?: fallback
    val layers = setOf(OfflineMapLayer.BASE)
    var baseMaximumZoom by rememberSaveable { mutableIntStateOf(OfflineMapTileDownloader.DEFAULT_BASE_MAXIMUM_ZOOM) }
    val options = OfflineMapDownloadOptions(baseMaximumZoom = baseMaximumZoom)
    val summary = remember(selection, options) { selection?.let { offlineDownloadSummary(it, options) } }
    val estimatedBytes = summary?.estimatedBytes
    val exceedsSpace = OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes, availableBytes)
    val overProviderAllowance =
        OfflineMapStorageGate.exceedsProviderAllowance(estimatedBytes, summary?.tileCount ?: 0L) ||
            summary?.permitsDownload == false
    val canDownload = OfflineMapStorageGate.canDownload(
        hasRegionName = regionName.trim().isNotEmpty(),
        hasSelection = selection != null,
        exceedsAvailableSpace = exceedsSpace,
        isNetworkAvailable = isNetworkAvailable,
    ) &&
        !overProviderAllowance

    Column(
        Modifier
            .padding(padding)
            .fillMaxSize()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            shape = MaterialTheme.shapes.small,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Box(Modifier.fillMaxSize()) {
                CompositionLocalProvider(
                    LocalOfflineMapSelectionReporter provides { liveSelection = it },
                ) {
                    MapLibreHost(
                        isOffline = !isNetworkAvailable,
                        points = emptyList(),
                        modifier = Modifier.fillMaxSize(),
                        style = MapStyleSelection.STANDARD,
                        initialCamera = initialCamera,
                        colorSchemePreference = colorSchemePreference,
                        showLabels = false,
                        northLocked = true,
                        showsUserLocation = true,
                        onCameraIdle = { camera = it },
                    )
                }
                SelectionOutline()
            }
        }
        AppOutlinedTextField(
            value = regionName,
            onValueChange = { regionName = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(stringResource(R.string.settings_offline_maps_region_name)) },
        )
        BaseDetailPicker(baseMaximumZoom = baseMaximumZoom, onSelect = { baseMaximumZoom = it })
        EstimateFooter(
            summary = summary,
            exceedsAvailableSpace = exceedsSpace,
            overProviderAllowance = overProviderAllowance,
            isNetworkAvailable = isNetworkAvailable,
        )
        Button(
            onClick = {
                val downloadBounds = resolveOfflineRegionBounds(liveSelection, selection) ?: return@Button
                onDownload(regionName, layers, downloadBounds, options)
            },
            enabled = canDownload,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.settings_offline_maps_download))
        }
    }
}

@Composable
private fun SelectionOutline() {
    Box(
        Modifier
            .fillMaxSize()
            .padding(OFFLINE_SELECTION_PADDING_DP.dp)
            .border(
                width = SELECTION_OUTLINE_STROKE_DP.dp,
                color = MaterialTheme.colorScheme.primary,
                shape = RoundedCornerShape(SELECTION_OUTLINE_CORNER_DP.dp),
            ),
    )
}

@Composable
private fun BaseDetailPicker(baseMaximumZoom: Int, onSelect: (Int) -> Unit) {
    val tiers = mapOf(
        DetailTier.OVERVIEW to stringResource(R.string.settings_offline_maps_detail_overview),
        DetailTier.REGIONAL to stringResource(R.string.settings_offline_maps_detail_regional),
        DetailTier.LOCAL to stringResource(R.string.settings_offline_maps_detail_local),
        DetailTier.DETAILED to stringResource(R.string.settings_offline_maps_detail_detailed),
    )
    val template = stringResource(R.string.settings_offline_maps_detail_value)
    val explanation = stringResource(R.string.settings_offline_maps_detail_explanation)
    val label: (Int) -> String = { zoom -> formatTemplate(template, listOf(tiers.getValue(detailTier(zoom)), zoom)) }
    Column {
        RadioOptionPicker(
            label = stringResource(R.string.settings_offline_maps_base_detail),
            selected = baseMaximumZoom,
            selectedLabel = label(baseMaximumZoom),
            selectedAccessibilityLabel = label(baseMaximumZoom),
            accessibilityHint = explanation,
            options = BASE_DETAIL_ZOOMS,
            optionLabel = label,
            optionAccessibilityLabel = label,
            enabled = true,
            onSelect = onSelect,
        )
        Text(
            text = explanation,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private enum class DetailTier { OVERVIEW, REGIONAL, LOCAL, DETAILED }

private fun detailTier(zoom: Int): DetailTier = when {
    zoom <= OVERVIEW_MAXIMUM_ZOOM -> DetailTier.OVERVIEW
    zoom <= REGIONAL_MAXIMUM_ZOOM -> DetailTier.REGIONAL
    zoom <= LOCAL_MAXIMUM_ZOOM -> DetailTier.LOCAL
    else -> DetailTier.DETAILED
}

private val BASE_DETAIL_ZOOMS =
    (OfflineMapTileDownloader.SELECTABLE_MINIMUM_ZOOM..OfflineMapTileDownloader.SELECTABLE_BASE_MAXIMUM_ZOOM).toList()
private const val OVERVIEW_MAXIMUM_ZOOM = 4
private const val REGIONAL_MAXIMUM_ZOOM = 8
private const val LOCAL_MAXIMUM_ZOOM = 11

@Composable
private fun EstimateFooter(
    summary: OfflineDownloadSummary?,
    exceedsAvailableSpace: Boolean,
    overProviderAllowance: Boolean,
    isNetworkAvailable: Boolean,
) {
    if (!isNetworkAvailable) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
            Text(
                text = stringResource(R.string.settings_offline_maps_no_network),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        return
    }
    if (summary == null) {
        Text(
            text = stringResource(R.string.settings_offline_maps_download_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val estimatedBytes = summary.estimatedBytes
    val sizeLabel = OfflineMapDownloadEstimate.formatApproximateSize(estimatedBytes)
    val isLarge = estimatedBytes > OfflineMapDownloadEstimate.LARGE_DOWNLOAD_THRESHOLD_BYTES
    val estimateColor = when {
        exceedsAvailableSpace || overProviderAllowance -> MaterialTheme.colorScheme.error
        isLarge -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = stringResource(R.string.android_settings_offline_maps_approximate_saved_size, sizeLabel),
        style = MaterialTheme.typography.bodySmall,
        color = estimateColor,
        maxLines = ESTIMATE_LINE_LIMIT,
    )
    LayerEstimateLine(layer = OfflineMapLayer.BASE, bytes = estimatedBytes)
    Text(
        text = stringResource(R.string.settings_offline_maps_estimate_uncertainty),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    when {
        exceedsAvailableSpace -> {
            Text(
                text = stringResource(R.string.settings_offline_maps_storage_remediation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        overProviderAllowance -> {
            Text(
                text = stringResource(R.string.settings_offline_maps_error_provider_limit_exceeded),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        isLarge -> {
            Text(
                text = stringResource(R.string.settings_offline_maps_large_tile_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        else -> {
            Text(
                text = stringResource(R.string.settings_offline_maps_download_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LayerEstimateLine(layer: OfflineMapLayer, bytes: Long) {
    val name = stringResource(
        when (layer) {
            OfflineMapLayer.BASE -> R.string.settings_offline_maps_layer_base
            OfflineMapLayer.TOPO -> R.string.settings_offline_maps_layer_topo
        },
    )
    val sizeLabel = OfflineMapDownloadEstimate.formatApproximateSize(bytes)
    Text(
        text = stringResource(R.string.settings_offline_maps_layer_estimate, name, sizeLabel),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = ESTIMATE_LINE_LIMIT,
    )
}
