package one.meshcore.remotenode.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.preferenceHubInsetScroll

private val SECTION_GAP = 12.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NodeTelemetryScreen(
    viewModel: NodeTelemetryViewModel,
    contactName: String,
    modifier: Modifier = Modifier,
    onOpenHistory: (() -> Unit)? = null,
    isRadioReady: Boolean = true,
    mapColorSchemePreference: AppColorSchemePreference = LocalMapColorSchemePreference.current,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    userLocation: UserLocation? = null,
    mapDisplayPreferences: MapDisplayPreferencesStore? = null,
    preferences: PreferencesStore? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showLocationFix by remember { mutableStateOf(false) }
    val overlayNavigator = LocalShellOverlayNavigator.current
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences, preferences)
    Box(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.preferenceHubInsetScroll(PaddingValues(0.dp)),
            verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
        ) {
            StatusSection(
                title = stringResource(R.string.remotenodes_remote_nodes_status_telemetry),
                expanded = state.expanded,
                onExpandedChange = viewModel::setExpanded,
                isLoading = state.isLoading,
                onReload = viewModel::requestTelemetry,
                isRadioReady = isRadioReady,
                footer = stringResource(R.string.remotenodes_remote_nodes_status_telemetry_footer),
            ) {
                TelemetrySectionBody(
                    state = state,
                    onOpenHistory = onOpenHistory,
                    onOpenLocationMap = {
                        val currentFix = state.currentLocationFix
                        if (overlayNavigator != null && currentFix != null) {
                            overlayNavigator.push(
                                ShellOverlayRoute.NodeLocationFix(
                                    currentFix.latitude,
                                    currentFix.longitude,
                                    contactName,
                                ),
                            )
                        } else {
                            showLocationFix = true
                        }
                    },
                )
            }
        }
        val fix = state.currentLocationFix
        if (showLocationFix && fix != null) {
            NodeLocationFixSheet(
                fix = fix,
                label = contactName,
                colorSchemePreference = mapColorSchemePreference,
                isOffline = isOffline,
                locationService = locationService,
                userLocation = userLocation,
                onDismiss = { showLocationFix = false },
                mapChrome = mapChrome,
            )
        }
    }
}

@Composable
private fun TelemetrySectionBody(
    state: NodeTelemetryState,
    onOpenHistory: (() -> Unit)?,
    onOpenLocationMap: () -> Unit,
) {
    val listColors = ListItemDefaults.colors(containerColor = Color.Transparent)
    val sectionError = state.sectionError
    when {
        state.isLoading && !state.loaded -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(32.dp))
            }
        }
        sectionError != null && !state.loaded -> {
            Text(
                text = telemetrySectionErrorMessage(sectionError),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        state.loaded && state.dataPoints.isEmpty() -> {
            Text(
                text = stringResource(R.string.remotenodes_remote_nodes_status_no_sensor_data),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            LiveTelemetryDestinations(
                fix = state.currentLocationFix,
                onOpenLocationMap = onOpenLocationMap,
                onOpenHistory = onOpenHistory,
                listColors = listColors,
            )
        }
        state.loaded -> {
            TelemetrySensorRows(points = state.dataPoints, ocvValues = state.ocvValues)
            LiveTelemetryDestinations(
                fix = state.currentLocationFix,
                onOpenLocationMap = onOpenLocationMap,
                onOpenHistory = onOpenHistory,
                listColors = listColors,
            )
        }
        else -> {
            Text(
                text = stringResource(R.string.remotenodes_remote_nodes_status_no_telemetry_data),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun LiveTelemetryDestinations(
    fix: NodeLocationFix?,
    onOpenLocationMap: () -> Unit,
    onOpenHistory: (() -> Unit)?,
    listColors: androidx.compose.material3.ListItemColors,
) {
    if (fix != null) {
        ViewLocationOnMapButton(onClick = onOpenLocationMap)
    }
    HistoryLink(onOpenHistory, listColors)
}

@Composable
private fun HistoryLink(onOpenHistory: (() -> Unit)?, listColors: androidx.compose.material3.ListItemColors) {
    if (onOpenHistory == null) return
    ListItem(
        colors = listColors,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenHistory),
    ) {
        Text(stringResource(R.string.remotenodes_remote_nodes_history_title))
    }
}
