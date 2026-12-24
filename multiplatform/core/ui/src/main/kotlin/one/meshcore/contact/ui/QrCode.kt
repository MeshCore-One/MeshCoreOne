package one.meshcore.contact.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import one.meshcore.core.resources.R
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.ScanUnavailable
import one.meshcore.ui.icons.AppIcons
import kotlin.math.min

@Immutable
class QrMatrix(val size: Int, private val modules: BooleanArray) {
    init {
        require(modules.size == size * size) { "modules must be size*size" }
    }

    fun isDark(x: Int, y: Int): Boolean = modules[y * size + x]
}

typealias QrEncoder = (payload: String, correctionLevel: QrCorrectionLevel) -> QrMatrix?

enum class QrCorrectionLevel { L, M, Q, H }

@Composable
fun QrImage(
    payload: String,
    encode: QrEncoder,
    modifier: Modifier = Modifier,
    size: Dp = QR_RENDER_SIZE,
    foreground: Color = Color.Black,
    correctionLevel: QrCorrectionLevel = QrCorrectionLevel.M,
) {
    val matrix = encode(payload, correctionLevel)
    if (matrix == null) {
        QrUnavailable(modifier = modifier.size(size))
        return
    }
    Surface(
        modifier = modifier.size(size),
        color = Color.White,
    ) {
        Canvas(Modifier.fillMaxSize().padding(QR_QUIET_ZONE)) {
            val modulePx = min(this.size.width, this.size.height) / matrix.size
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix.isDark(x, y)) {
                        drawRect(
                            color = foreground,
                            topLeft = Offset(x * modulePx, y * modulePx),
                            size = Size(modulePx, modulePx),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QrUnavailable(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Text(QR_PLACEHOLDER_GLYPH, style = MaterialTheme.typography.displayMedium)
    }
}

val QR_RENDER_SIZE: Dp = 200.dp

private val QR_QUIET_ZONE = 12.dp

private const val QR_PLACEHOLDER_GLYPH = "▢"

@Composable
fun ScannerUnavailable(modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    ScanUnavailable(
        icon = AppIcons.QrCodeScanner,
        glyphSize = EMPTY_STATE_ICON_SIZE,
        title = stringResource(R.string.contacts_scan_unavailable_title),
        message = stringResource(R.string.contacts_scan_unavailable_description),
        modifier = modifier,
    ) {
        if (onRetry != null) {
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.contacts_scan_scan_again))
            }
        }
    }
}
