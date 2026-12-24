@file:Suppress("MatchingDeclarationName")

package one.meshcore.map.ui

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapPoint
import one.meshcore.map.shouldApplyCameraTarget
import one.meshcore.map.validatedBounds
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

object MapLibreChrome {
    const val COMPASS_MARGIN_DP = 8
    const val ATTRIBUTION_MARGIN_BOTTOM_DP = 30

    val PRIMARY = PinRgb(103, 80, 164)

    val SECONDARY = PinRgb(98, 91, 113)

    val TERTIARY = PinRgb(125, 82, 96)

    val ERROR = PinRgb(179, 38, 30)

    val MUTED = PinRgb(121, 116, 126)

    data class PinRgb(val r: Int, val g: Int, val b: Int)
}

internal fun MapLibreHostState.applyCameraTarget(map: MapLibreMap, target: MapCameraRegion?, version: Int) {
    if (!shouldApplyCameraTarget(target, version, lastCameraTarget, lastCameraTargetVersion)) return
    lastCameraTarget = target
    lastCameraTargetVersion = version
    target?.let { moveToRegion(map, it) }
    hasFramed = true
}

internal fun MapLibreHostState.frameInitial(map: MapLibreMap, points: List<MapPoint>, initialCamera: MapCameraRegion?) {
    if (initialCamera != null) {
        moveToRegion(map, initialCamera)
    } else {
        frameCamera(map, points)
    }
}

private fun MapLibreHostState.moveToRegion(map: MapLibreMap, region: MapCameraRegion) {
    val bounds = region.validatedBounds() ?: return
    programmaticMove = true
    val latLngBounds = LatLngBounds.Builder()
        .include(LatLng(bounds.sw.latitude, bounds.sw.longitude))
        .include(LatLng(bounds.ne.latitude, bounds.ne.longitude))
        .build()
    map.moveCamera(CameraUpdateFactory.newLatLngBounds(latLngBounds, BOUNDS_PADDING_PX))
}

private fun MapLibreHostState.frameCamera(map: MapLibreMap, points: List<MapPoint>) {
    programmaticMove = true
    when {
        points.isEmpty() -> {
            programmaticMove = false
        }
        points.size == 1 -> {
            val only = points.first().coordinate
            map.moveCamera(
                CameraUpdateFactory.newLatLngZoom(
                    LatLng(only.latitude, only.longitude),
                    SINGLE_POINT_ZOOM,
                ),
            )
        }
        else -> {
            val builder = LatLngBounds.Builder()
            points.forEach { p ->
                builder.include(LatLng(p.coordinate.latitude, p.coordinate.longitude))
            }
            map.moveCamera(CameraUpdateFactory.newLatLngBounds(builder.build(), BOUNDS_PADDING_PX))
        }
    }
}

internal fun effectiveMapLifecycleState(lifecycleState: Lifecycle.State, visible: Boolean): Lifecycle.State =
    if (visible) lifecycleState else minOf(lifecycleState, Lifecycle.State.CREATED)

@Composable
internal fun BindMapViewLifecycle(mapView: MapView, hostState: MapLibreHostState) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val tabVisible = LocalMapTabVisibility.current.visible
    val currentTabVisible by rememberUpdatedState(tabVisible)
    val appContext = LocalContext.current.applicationContext
    DisposableEffect(mapView, hostState) {
        onDispose { hostState.moveMapViewToState(mapView, Lifecycle.State.DESTROYED) }
    }
    DisposableEffect(mapView, hostState, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            hostState.moveMapViewToState(
                mapView,
                effectiveMapLifecycleState(event.targetState, currentTabVisible),
            )
        }
        lifecycle.addObserver(observer)
        hostState.moveMapViewToState(
            mapView,
            effectiveMapLifecycleState(lifecycle.currentState, currentTabVisible),
        )
        onDispose {
            lifecycle.removeObserver(observer)
            hostState.moveMapViewToState(mapView, Lifecycle.State.CREATED)
        }
    }
    DisposableEffect(mapView, hostState, lifecycle, tabVisible) {
        hostState.moveMapViewToState(mapView, effectiveMapLifecycleState(lifecycle.currentState, tabVisible))
        onDispose {}
    }
    DisposableEffect(mapView, hostState, appContext) {
        val callbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onLowMemory() {
                if (!hostState.isMapDestroyed) mapView.onLowMemory()
            }

            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && !hostState.isMapDestroyed) {
                    mapView.onLowMemory()
                }
            }
        }
        appContext.registerComponentCallbacks(callbacks)
        onDispose { appContext.unregisterComponentCallbacks(callbacks) }
    }
}

private fun MapLibreHostState.moveMapViewToState(mapView: MapView, state: Lifecycle.State) {
    if (isMapDestroyed) return
    val wasStarted = isMapStarted
    val wasResumed = mapLifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val started = state.isAtLeast(Lifecycle.State.STARTED)
    val resumed = state.isAtLeast(Lifecycle.State.RESUMED)
    mapLifecycleState = state
    if (wasResumed && !resumed) mapView.onPause()
    if (wasStarted && !started) mapView.onStop()
    if (!wasStarted && started) mapView.onStart()
    if (!wasResumed && resumed) mapView.onResume()
    if (state == Lifecycle.State.DESTROYED) {
        boundMap = null
        pendingUpdate = null
        mapView.onDestroy()
    }
}

@SuppressLint("MissingPermission")
internal fun MapLibreHostState.applyShowsUserLocation(map: MapLibreMap, context: Context, enabled: Boolean) {
    val component = map.locationComponent
    val style = map.style
    if (!enabled || style == null || !hasLocationPermission(context)) {
        if (component.isLocationComponentActivated) {
            component.isLocationComponentEnabled = false
        }
        locationComponentStyle = null
        return
    }
    // A reloaded style drops the indicator's layers, so it must be re-activated against the new one.
    if (locationComponentStyle === style) return
    runCatching {
        component.activateLocationComponent(
            LocationComponentActivationOptions.builder(context, style).build(),
        )
        component.isLocationComponentEnabled = true
        component.renderMode = RenderMode.COMPASS
        component.cameraMode = CameraMode.NONE
        // A style can finish loading after the host stops; leave its location engine stopped.
        if (!isMapStarted) component.onStop()
    }.onSuccess { locationComponentStyle = style }
}

internal fun MapLibreHostState.updateLabelVisibility(map: MapLibreMap, showLabels: Boolean) {
    map.style?.let { updateLabelVisibility(it, showLabels) }
}

internal fun MapLibreHostState.updateLabelVisibility(style: Style, showLabels: Boolean) {
    if (lastAppliedLabelsStyle === style && lastAppliedShowLabels == showLabels) return
    lastAppliedLabelsStyle = style
    lastAppliedShowLabels = showLabels
    for (layerId in listOf(LABEL_LAYER_ID, FIXED_LABEL_LAYER_ID)) {
        style.getLayer(layerId)?.setProperties(MapPinLayers.visibility(showLabels))
    }
}
