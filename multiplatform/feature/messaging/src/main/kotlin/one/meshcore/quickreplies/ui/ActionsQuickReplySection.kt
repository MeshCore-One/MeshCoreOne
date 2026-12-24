package one.meshcore.quickreplies.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import one.meshcore.core.resources.R
import one.meshcore.ui.icons.AppIcons

@Composable
fun ActionsQuickReplySection(
    items: List<QuickReplyStripItem>,
    selectedArrivalIndex: Int?,
    onSelect: (String) -> Unit,
    onCustomize: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = STRIP_VERTICAL_PADDING),
        verticalArrangement = Arrangement.spacedBy(ARRIVAL_NOTE_SPACING),
    ) {
        if (selectedArrivalIndex != null && selectedArrivalIndex > 0) {
            Text(
                text = stringResource(R.string.chats_quick_reply_using_arrival, selectedArrivalIndex + 1),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = HORIZONTAL_MARGIN),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = HORIZONTAL_MARGIN),
            horizontalArrangement = Arrangement.spacedBy(RAIL_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (item in items) {
                val label = stringResource(R.string.chats_quick_reply_pill_accessibility_label, item.text)
                val hint = stringResource(R.string.chats_quick_reply_pill_accessibility_hint)
                Surface(
                    onClick = { onSelect(item.text) },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.semantics {
                        contentDescription = label
                        stateDescription = hint
                    },
                ) {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = PILL_MAX_WIDTH)
                            .padding(horizontal = PILL_H_PADDING, vertical = PILL_V_PADDING),
                    )
                }
            }
            val customizeLabel = stringResource(R.string.chats_quick_reply_customize_accessibility_label)
            val customizeHint = stringResource(R.string.chats_quick_reply_customize_accessibility_hint)
            FilledTonalIconButton(
                onClick = onCustomize,
                modifier = Modifier
                    .size(CUSTOMIZE_BUTTON_SIZE)
                    .semantics {
                        contentDescription = customizeLabel
                        stateDescription = customizeHint
                    },
            ) {
                Icon(
                    painter = painterResource(AppIcons.Edit),
                    contentDescription = null,
                    modifier = Modifier.size(CUSTOMIZE_ICON_SIZE),
                )
            }
        }
    }
}

private val PILL_MAX_WIDTH = 260.dp
private val PILL_H_PADDING = 14.dp
private val PILL_V_PADDING = 8.dp
private val RAIL_SPACING = 8.dp
private val HORIZONTAL_MARGIN = 16.dp
private val STRIP_VERTICAL_PADDING = 8.dp
private val ARRIVAL_NOTE_SPACING = 6.dp
private val CUSTOMIZE_BUTTON_SIZE = 34.dp
private val CUSTOMIZE_ICON_SIZE = 18.dp
