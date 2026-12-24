package one.meshcore.map.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.formatFixed6
import one.meshcore.map.isAuthorized
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.settings.ui.rememberSettingsErrorText
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.radioConnectionHint

@Immutable
sealed class LocationPickerSaveResult {
    data object Dismiss : LocationPickerSaveResult()

    @Immutable
    data class Stay(val error: Throwable) : LocationPickerSaveResult()
}

@Suppress("TooGenericExceptionCaught")
suspend fun locationPickerSaveResult(save: suspend () -> Unit): LocationPickerSaveResult = try {
    save()
    LocationPickerSaveResult.Dismiss
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    LocationPickerSaveResult.Stay(error)
}

fun locationPickerInitialSelection(initial: LatLng?): LatLng? =
    initial?.takeIf { NodeLocationFix.isValidFix(it.latitude, it.longitude) }

fun locationPickerInitialFromText(latitudeText: String, longitudeText: String): LatLng? {
    val latitude = latitudeText.toDoubleOrNull() ?: return null
    val longitude = longitudeText.toDoubleOrNull() ?: return null
    return locationPickerInitialSelection(LatLng(latitude, longitude))
}

enum class LocationPickerDeviceFraming {
    NONE,

    REQUEST_FIX,

    FRAME_ON_FIX,
}

fun locationPickerDeviceFraming(
    known: LatLng?,
    phoneFix: LatLng?,
    isAuthorized: Boolean,
    hasCamera: Boolean,
    isRequestingFix: Boolean,
): LocationPickerDeviceFraming = when {
    known != null || !isAuthorized -> LocationPickerDeviceFraming.NONE
    phoneFix == null -> if (isRequestingFix) {
        LocationPickerDeviceFraming.NONE
    } else {
        LocationPickerDeviceFraming.REQUEST_FIX
    }
    hasCamera -> LocationPickerDeviceFraming.NONE
    else -> LocationPickerDeviceFraming.FRAME_ON_FIX
}

@Composable
fun LocationPickerScreen(
    initial: LatLng?,
    locationService: LocationService?,
    onSave: suspend (LatLng) -> Unit,
    onCancel: () -> Unit,
    isRadioReady: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val known = locationPickerInitialSelection(initial)
    var selected by remember(initial) { mutableStateOf(known) }
    var camera by remember(initial) { mutableStateOf(locationPickerInitialCamera(known)) }
    val noFix = remember { MutableStateFlow<LatLng?>(null) }
    val phoneFix by locationPickerPhoneFixFlow(locationService?.currentLocation, noFix).collectAsStateWithLifecycle()
    LaunchedEffect(locationService, known, phoneFix, camera) {
        val service = locationService ?: return@LaunchedEffect
        applyLocationPickerFraming(
            framing = locationPickerDeviceFraming(
                known = known,
                phoneFix = phoneFix,
                isAuthorized = service.isAuthorized,
                hasCamera = camera != null,
                isRequestingFix = service.isRequestingLocation.value,
            ),
            phoneFix = phoneFix,
            requestFix = { service.requestLocation() },
            frameOn = { camera = it },
        )
    }
    val points = locationPickerPoints(selected)
    val commitScope = rememberCoroutineScope()
    val settingsErrorText = rememberSettingsErrorText()
    var isSaving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val mapAppearance = LocalMapColorSchemePreference.current
    val persistPickedLocation = {
        if (!isSaving) {
            commitScope.launch {
                isSaving = true
                try {
                    val result = locationPickerSaveResult {
                        onSave(locationPickerSaveCoordinate(selected))
                    }
                    locationPickerAfterSave(
                        result,
                        onDismiss = onCancel,
                        onStay = { errorMessage = settingsErrorText(it) },
                    )
                } finally {
                    isSaving = false
                }
            }
        }
    }

    ShellCoverDialog(
        onDismiss = onCancel,
        title = stringResource(R.string.settings_location_picker_title),
    ) { padding ->
        Column(modifier.fillMaxSize().padding(padding)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                MapLibreHost(
                    points = points,
                    modifier = Modifier.fillMaxSize(),
                    style = MapStyleSelection.STANDARD,
                    colorSchemePreference = mapAppearance,
                    initialCamera = camera,
                    showsUserLocation = true,
                    onCameraIdle = { camera = it },
                    onMapClick = { selected = it },
                )
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val coord = selected
                if (coord != null) {
                    PreferenceHubSegmentedGroup {
                        row {
                            val latLabel = stringResource(R.string.settings_location_picker_latitude)
                            ListItem(
                                trailingContent = {
                                    Text(
                                        text = formatFixed6(coord.latitude),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(latLabel) }
                        }
                        row {
                            val lonLabel = stringResource(R.string.settings_location_picker_longitude)
                            ListItem(
                                trailingContent = {
                                    Text(
                                        text = formatFixed6(coord.longitude),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(lonLabel) }
                        }
                    }
                }
                FilledTonalButton(
                    onClick = { camera?.let { selected = it.center } },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
                ) {
                    Text(stringResource(R.string.settings_location_picker_drop_pin))
                }
                if (coord != null) {
                    OutlinedButton(
                        onClick = { selected = null },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text(stringResource(R.string.settings_location_picker_clear_location))
                    }
                }
                Button(
                    onClick = { persistPickedLocation() },
                    enabled = isRadioReady && !isSaving,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubHorizontalPadding)
                        .radioConnectionHint(isRadioReady),
                ) {
                    if (isSaving) {
                        FilledButtonProgress()
                    }
                    Text(stringResource(R.string.settings_node_set_location))
                }
            }
        }
    }
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

const val DEFAULT_SPAN_DEG = 0.01

const val PICKER_MARKER_ID = "location-picker-pin"

val CLEARED_LOCATION = LatLng(0.0, 0.0)

fun locationPickerInitialCamera(position: LatLng?): MapCameraRegion? = position?.let {
    MapCameraRegion(center = it, spanLatDeg = DEFAULT_SPAN_DEG, spanLonDeg = DEFAULT_SPAN_DEG)
}

fun locationPickerPhoneFixFlow(
    serviceFlow: kotlinx.coroutines.flow.StateFlow<LatLng?>?,
    fallback: kotlinx.coroutines.flow.StateFlow<LatLng?>,
): kotlinx.coroutines.flow.StateFlow<LatLng?> = serviceFlow ?: fallback

fun applyLocationPickerFraming(
    framing: LocationPickerDeviceFraming,
    phoneFix: LatLng?,
    requestFix: () -> Unit,
    frameOn: (MapCameraRegion) -> Unit,
) {
    when (framing) {
        LocationPickerDeviceFraming.NONE -> Unit
        LocationPickerDeviceFraming.REQUEST_FIX -> requestFix()
        LocationPickerDeviceFraming.FRAME_ON_FIX -> locationPickerInitialCamera(phoneFix)?.let(frameOn)
    }
}

fun locationPickerPoints(selected: LatLng?): List<one.meshcore.map.MapPoint> = selected?.let { coord ->
    listOf(
        one.meshcore.map.MapPoint(
            id = PICKER_MARKER_ID,
            coordinate = coord,
            pinStyle = one.meshcore.map.PinStyle.CROSSHAIR,
            label = null,
            isClusterable = false,
        ),
    )
}.orEmpty()

fun locationPickerSaveCoordinate(selected: LatLng?): LatLng = selected ?: CLEARED_LOCATION

fun locationPickerAfterSave(result: LocationPickerSaveResult, onDismiss: () -> Unit, onStay: (Throwable) -> Unit) {
    when (result) {
        LocationPickerSaveResult.Dismiss -> onDismiss()
        is LocationPickerSaveResult.Stay -> onStay(result.error)
    }
}

@Composable
fun LocationPickerCover(
    visible: Boolean,
    latitudeText: String,
    longitudeText: String,
    locationService: LocationService?,
    isRadioReady: Boolean,
    onSave: (latitude: Double, longitude: Double) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
): Boolean {
    if (!visible) return false
    LocationPickerScreen(
        initial = locationPickerInitialFromText(latitudeText, longitudeText),
        locationService = locationService,
        onSave = { picked -> onSave(picked.latitude, picked.longitude) },
        onCancel = onCancel,
        isRadioReady = isRadioReady,
        modifier = modifier.fillMaxSize(),
    )
    return true
}
