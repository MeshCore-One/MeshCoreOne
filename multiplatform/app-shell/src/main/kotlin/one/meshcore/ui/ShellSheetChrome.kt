package one.meshcore.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.bestAvailableLocation
import one.meshcore.settings.LocationSettingsSnapshot
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.formatTemplate

@Composable
internal fun resolvedMapColorScheme(mapDisplayPreferences: MapDisplayPreferencesStore?): AppColorSchemePreference =
    mapDisplayPreferences?.mapColorScheme?.collectAsStateWithLifecycle()?.value ?: AppColorSchemePreference.SYSTEM

internal fun bestAvailableUserLocation(
    locationService: LocationService?,
    nodeLocationSnapshot: LocationSettingsSnapshot?,
): UserLocation? = bestAvailableLocation(
    phoneLocation = locationService?.currentLocation?.value,
    nodeLocation = nodeLocationSnapshot
        ?.takeIf { it.hasLocation }
        ?.let { LatLng(it.latitude, it.longitude) },
)?.let { UserLocation(it.latitude, it.longitude) }

@Composable
internal fun LoadingCenter(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
internal fun NotConnectedPlaceholder(onConnect: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(NOT_CONNECTED_SPACING),
        ) {
            Text(stringResource(R.string.tools_cli_not_connected))
            Text(
                text = stringResource(R.string.tools_cli_not_connected_description),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onConnect,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.remotenodes_remote_nodes_auth_connect))
            }
        }
    }
}

internal val NOT_CONNECTED_SPACING = 8.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectedSessionSheet(
    title: String,
    session: ConnectedSessionLoad,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
    missing: (@Composable (PaddingValues) -> Unit)? = null,
    content: @Composable (RemoteNodeSessionDto, PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            AppNestedTopBar(
                title = title,
                onBack = onDismiss,
            )
        },
    ) { innerPadding ->
        when (val resolved = session) {
            ConnectedSessionLoad.Loading -> LoadingCenter(Modifier.padding(innerPadding))
            ConnectedSessionLoad.Missing -> {
                val missingContent = missing
                if (missingContent == null) {
                    NotConnectedPlaceholder(
                        onConnect = onConnect,
                        modifier = Modifier.padding(innerPadding),
                    )
                } else {
                    missingContent(innerPadding)
                }
            }
            is ConnectedSessionLoad.Ready -> content(resolved.session, innerPadding)
        }
    }
}
