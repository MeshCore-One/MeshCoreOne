package one.meshcore.map.ui

import androidx.compose.runtime.Immutable
import one.meshcore.map.MapCameraFit
import one.meshcore.map.MapCameraRegion
import java.util.UUID

@Immutable
data class MapOutlierNotice(
    val id: String = UUID.randomUUID().toString(),
    val excludedCount: Int,
    val fullRegion: MapCameraRegion,
) {
    companion object {
        fun fromFit(fit: MapCameraFit.Result?): MapOutlierNotice? {
            if (fit == null || !fit.hasExcludedOutliers) return null
            return MapOutlierNotice(
                excludedCount = fit.excludedCount,
                fullRegion = fit.fullRegion,
            )
        }
    }
}
