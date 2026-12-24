package one.meshcore.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import one.meshcore.connection.BleSignalTier
import one.meshcore.core.resources.R
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.icons.AppIcons

internal val DEVICE_TRANSPORT_GLYPH_SIZE = 24.dp

@Composable
fun DeviceTransportGlyph(viaWifi: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val tint = if (viaWifi) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    Icon(
        painter = painterResource(if (viaWifi) AppIcons.Wifi else AppIcons.CellTower),
        contentDescription = null,
        tint = gatedContentColor(enabled, tint),
        modifier = modifier.size(DEVICE_TRANSPORT_GLYPH_SIZE),
    )
}

@Composable
fun BleSignalTier.barTint(): Color = when (this) {
    BleSignalTier.STRONG -> MaterialTheme.colorScheme.primary
    BleSignalTier.MEDIUM -> MaterialTheme.colorScheme.tertiary
    BleSignalTier.WEAK -> MaterialTheme.colorScheme.error
}

@Composable
fun SignalBars(tier: BleSignalTier, modifier: Modifier = Modifier, enabled: Boolean = true) {
    SignalBarMeter(
        filledBars = tier.filledBarCount,
        tint = gatedContentColor(enabled, tier.barTint()),
        modifier = modifier.clearAndSetSemantics { },
    )
}

fun durationMsVisibleText(ms: Int, template: String): String = formatTemplate(template, listOf(ms))

@Composable
fun durationMsLabel(ms: Int): String = durationMsVisibleText(ms, stringResource(R.string.android_duration_ms))

fun filterBarVisible(isSearching: Boolean): Boolean = !isSearching
