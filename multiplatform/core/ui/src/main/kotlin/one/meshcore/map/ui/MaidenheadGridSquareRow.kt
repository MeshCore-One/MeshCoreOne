package one.meshcore.map.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.core.resources.R
import one.meshcore.map.MaidenheadLocator
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics

@Composable
fun MaidenheadGridSquareRow(square: String, modifier: Modifier = Modifier, @DrawableRes leadingIcon: Int? = null) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val title = stringResource(R.string.map_detail_grid_square)
    val copyLabel = stringResource(R.string.contacts_qr_copy)
    val spoken = "$title, ${MaidenheadLocator.spelledOutForAccessibility(square)}"
    val onCopy: () -> Unit = {
        scope.launch {
            clipboard.setClipEntry(plainTextClipEntry(square))
            haptics.success()
        }
    }

    ListItem(
        leadingContent = leadingIcon?.let { icon ->
            {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(COPY_ICON_GAP),
            ) {
                SelectionContainer {
                    Text(
                        text = square,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    painter = painterResource(AppIcons.ContentCopy),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(COPY_ICON_SIZE),
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClickLabel = copyLabel, onClick = onCopy)
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
            },
    ) {
        Text(text = title)
    }
}

private val COPY_ICON_GAP = 8.dp
private val COPY_ICON_SIZE = 18.dp
