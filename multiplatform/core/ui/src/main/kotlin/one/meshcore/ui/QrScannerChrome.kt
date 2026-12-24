package one.meshcore.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val SCAN_EMPTY_PADDING = 24.dp
private val SCAN_PERMISSION_SPACING = 20.dp
private val SCAN_UNAVAILABLE_SPACING = 8.dp

@Composable
fun ScanPermissionDenied(
    @DrawableRes icon: Int,
    glyphSize: Dp,
    title: String,
    message: String,
    settingsLabel: String,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ScanEmptyColumn(
        icon = icon,
        glyphSize = glyphSize,
        title = title,
        message = message,
        spacing = SCAN_PERMISSION_SPACING,
        titleStyle = MaterialTheme.typography.titleLarge,
        modifier = modifier,
    ) {
        Button(
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(settingsLabel)
        }
    }
}

@Composable
fun ScanUnavailable(
    @DrawableRes icon: Int,
    glyphSize: Dp,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    trailing: @Composable ColumnScope.() -> Unit = {},
) {
    ScanEmptyColumn(
        icon = icon,
        glyphSize = glyphSize,
        title = title,
        message = message,
        spacing = SCAN_UNAVAILABLE_SPACING,
        titleStyle = MaterialTheme.typography.titleMedium,
        modifier = modifier,
        trailing = trailing,
    )
}

@Composable
private fun ScanEmptyColumn(
    @DrawableRes icon: Int,
    glyphSize: Dp,
    title: String,
    message: String,
    spacing: Dp,
    titleStyle: TextStyle,
    modifier: Modifier = Modifier,
    trailing: @Composable ColumnScope.() -> Unit = {},
) {
    Column(
        modifier
            .fillMaxSize()
            .padding(SCAN_EMPTY_PADDING),
        verticalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(glyphSize),
        )
        Text(
            title,
            style = titleStyle,
            textAlign = TextAlign.Center,
        )
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        trailing()
    }
}

internal const val SCAN_QR_ERROR_FILL_ALPHA = 0.8f

internal const val SCAN_QR_INSTRUCTION_FILL_ALPHA = 0.6f

private val SCAN_QR_CAPTION_PADDING = 16.dp
private val SCAN_QR_CAPTION_LEADING_GAP = 12.dp
private val SCAN_QR_FRAME_SIZE = 250.dp
private val SCAN_QR_FRAME_OUTER_STROKE = 6.dp
private val SCAN_QR_FRAME_INNER_STROKE = 3.dp
private val SCAN_QR_FRAME_INSET = 6.dp
private val SCAN_QR_FRAME_CORNER = 20.dp
private val SCAN_QR_FRAME_INNER_CORNER = 14.dp
private val SCAN_QR_FRAME_LIGHT_EDGE = Color.White

internal fun scanQrInstructionFill(inverseSurface: Color): Color =
    inverseSurface.copy(alpha = SCAN_QR_INSTRUCTION_FILL_ALPHA)

internal fun scanQrErrorFill(error: Color): Color = error.copy(alpha = SCAN_QR_ERROR_FILL_ALPHA)

@Composable
fun ScanQrViewfinderFrame(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier.size(SCAN_QR_FRAME_SIZE),
    ) {
        Box(
            Modifier
                .matchParentSize()
                .border(
                    SCAN_QR_FRAME_OUTER_STROKE,
                    scheme.scrim,
                    RoundedCornerShape(SCAN_QR_FRAME_CORNER),
                ),
        )
        Box(
            Modifier
                .matchParentSize()
                .padding(SCAN_QR_FRAME_INSET)
                .border(
                    SCAN_QR_FRAME_INNER_STROKE,
                    SCAN_QR_FRAME_LIGHT_EDGE,
                    RoundedCornerShape(SCAN_QR_FRAME_INNER_CORNER),
                ),
        )
    }
}

@Composable
fun ScanQrOverlayCaption(
    text: String,
    modifier: Modifier = Modifier,
    error: Boolean = false,
    onClick: (() -> Unit)? = null,
    leading: @Composable (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val fill = if (error) scanQrErrorFill(scheme.error) else scanQrInstructionFill(scheme.inverseSurface)
    val content = if (error) scheme.onError else scheme.inverseOnSurface
    Row(
        modifier = modifier
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .background(fill, RoundedCornerShape(percent = 50))
            .padding(SCAN_QR_CAPTION_PADDING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SCAN_QR_CAPTION_LEADING_GAP),
    ) {
        leading?.invoke()
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = content,
            textAlign = TextAlign.Center,
        )
    }
}
