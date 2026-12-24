package one.meshcore.map

import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import kotlin.math.roundToInt

fun decodeMapSnapshotImage(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    return bitmap.asImageBitmap()
}

@StringRes fun offlineMapDownloadErrorResource(raw: String): Int? = when (classifyOfflineMapDownloadError(raw)) {
    OfflineMapDownloadErrorKind.TILE_LIMIT_REACHED -> R.string.settings_offline_maps_error_tile_limit_reached
    OfflineMapDownloadErrorKind.STORAGE_REMEDIATION -> R.string.settings_offline_maps_storage_remediation
    OfflineMapDownloadErrorKind.INVALID_DETAIL -> R.string.settings_offline_maps_error_invalid_detail
    OfflineMapDownloadErrorKind.GENERIC -> R.string.contacts_common_error_occurred
    null -> null
}

data class PathPreviewSnapshotKey(
    val arrivalId: String,
    val isDark: Boolean,
    val isOffline: Boolean,
    val widthBucket: Int,
)

@Immutable
data class PathPreviewSnapshotRequest(
    val points: List<MapPoint>,
    val lines: List<MapLine>,
    val region: MapCameraRegion?,
    val widthPx: Int,
    val heightPx: Int,
    val isDark: Boolean,
    val isOffline: Boolean,
)

fun interface PathPreviewSnapshotRendering {
    suspend fun render(request: PathPreviewSnapshotRequest): ByteArray?
}

object PathPreviewSnapshot {
    const val WIDTH_BUCKET_DP = 8
    const val PREVIEW_HEIGHT_DP = 160

    fun bucketedWidthDp(widthDp: Float): Int {
        if (!widthDp.isFinite() || widthDp <= 0f) return 0
        return (widthDp / WIDTH_BUCKET_DP).roundToInt() * WIDTH_BUCKET_DP
    }

    fun key(arrivalId: Uuid, isDark: Boolean, isOffline: Boolean, widthDp: Float): PathPreviewSnapshotKey =
        PathPreviewSnapshotKey(
            arrivalId = arrivalId.value,
            isDark = isDark,
            isOffline = isOffline,
            widthBucket = bucketedWidthDp(widthDp),
        )
}

val LocalPathPreviewSnapshotRenderer = staticCompositionLocalOf<PathPreviewSnapshotRendering?> { null }

@Composable
fun rememberPathPreviewSnapshotRenderer(): PathPreviewSnapshotRendering? = LocalPathPreviewSnapshotRenderer.current
