package one.meshcore.map.ui

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import one.meshcore.core.resources.R
import one.meshcore.map.MapCameraRegion
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberAccessibilityAnnouncer
import one.meshcore.ui.rememberReduceMotion

@Composable
fun MapOutlierExclusionPill(
    notice: MapOutlierNotice?,
    onShowAll: (MapCameraRegion) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val context = LocalContext.current
    val announcer = rememberAccessibilityAnnouncer()
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val excludedSpoken = notice?.let {
        pluralStringResource(R.plurals.map_outlier_excluded, it.excludedCount, it.excludedCount)
    }

    LaunchedEffect(notice?.id) {
        if (notice == null) return@LaunchedEffect
        val touchExploration = isTouchExplorationActive(context)
        if (touchExploration) {
            if (excludedSpoken != null) announcer.announce(excludedSpoken)
            return@LaunchedEffect
        }
        delay(AUTO_DISMISS_DELAY_MS)
        latestOnDismiss()
    }

    val enter = if (reduceMotion) fadeIn() else slideInVertically { -it } + fadeIn()
    val exit = if (reduceMotion) fadeOut() else slideOutVertically { -it } + fadeOut()

    AnimatedVisibility(
        visible = notice != null,
        enter = enter,
        exit = exit,
        modifier = modifier,
    ) {
        val current = notice ?: return@AnimatedVisibility
        val excludedText = pluralStringResource(
            R.plurals.map_outlier_excluded,
            current.excludedCount,
            current.excludedCount,
        )
        val showAllText = stringResource(R.string.map_outlier_show_all)
        val showAllHint = stringResource(R.string.map_outlier_show_all_hint)
        val dismissLabel = stringResource(R.string.map_outlier_dismiss)

        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = PILL_TONAL_ELEVATION,
            shadowElevation = PILL_SHADOW_ELEVATION,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(end = PILL_TRAILING_PADDING),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CONTENT_SPACING),
                    modifier = Modifier
                        .defaultMinSize(minHeight = MIN_HIT_TARGET)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = showAllText,
                            onClick = { onShowAll(current.fullRegion) },
                        )
                        .semantics(mergeDescendants = true) {
                            onClick(label = showAllHint, action = null)
                        }
                        .padding(
                            start = PILL_START_PADDING,
                            top = PILL_VERTICAL_PADDING,
                            bottom = PILL_VERTICAL_PADDING,
                        ),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.MyLocation),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(PILL_ICON_SIZE),
                    )
                    Text(
                        text = excludedText,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = SEPARATOR_DOT,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = showAllText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.defaultMinSize(minWidth = MIN_HIT_TARGET, minHeight = MIN_HIT_TARGET),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Close),
                        contentDescription = dismissLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(DISMISS_ICON_SIZE),
                    )
                }
            }
        }
    }
}

private fun isTouchExplorationActive(context: Context): Boolean {
    val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    return manager?.isEnabled == true && manager.isTouchExplorationEnabled
}

private const val AUTO_DISMISS_DELAY_MS = 5_000L
private const val SEPARATOR_DOT = "·"
private val PILL_TONAL_ELEVATION = 2.dp
private val PILL_SHADOW_ELEVATION = 4.dp
private val PILL_START_PADDING = 14.dp
private val PILL_TRAILING_PADDING = 4.dp
private val PILL_VERTICAL_PADDING = 6.dp
private val MIN_HIT_TARGET = 44.dp
private val CONTENT_SPACING = 6.dp
private val PILL_ICON_SIZE = 16.dp
private val DISMISS_ICON_SIZE = 18.dp
